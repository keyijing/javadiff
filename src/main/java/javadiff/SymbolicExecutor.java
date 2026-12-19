package javadiff;

import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BitVecNum;
import com.microsoft.z3.BitVecSort;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.util.Printer;

import java.util.*;
import java.util.function.Predicate;

import static org.objectweb.asm.Opcodes.*;

/**
 * Forward symbolic execution over JVM bytecode supporting 32/64-bit bit-vectors,
 * flat path-sensitive points-to maps for 1D primitive arrays (both pure QF_ABV array theory
 * and fixed-length QF_BV array blasting), topological state merging, constant-condition pruning,
 * counting loop summaries, and path-level degradation.
 */
final class SymbolicExecutor {
    static final int NULL_ID = -1;
    private static final int MAX_BLAST_ALLOC = 64;

    sealed interface Val {
        record Bits(BitVecExpr expr) implements Val {
            @Override public boolean isWide() { return expr.getSortSize() == 64; }
        }
        record Ptr(Map<Integer, BoolExpr> targets) implements Val {
            static Ptr of(Context ctx, int id) { return new Ptr(Map.of(id, ctx.mkTrue())); }
            static Ptr nullPtr(Context ctx) { return new Ptr(Map.of(NULL_ID, ctx.mkTrue())); }

            int singleId() {
                if (targets.size() == 1) {
                    var e = targets.entrySet().iterator().next();
                    if (e.getKey() != NULL_ID && e.getValue().isTrue()) return e.getKey();
                }
                throw new IllegalStateException("expected definite array reference: " + targets);
            }
        }

        default boolean isWide() { return false; }
    }

    sealed interface Arr {
        ValueType type();
        BitVecExpr len(Context ctx);

        /** Pure SMT array theory (QF_ABV) representation. */
        record Symbolic(ValueType type, ArrayExpr<BitVecSort, BitVecSort> elems, BitVecExpr len) implements Arr {
            @Override public BitVecExpr len(Context ctx) { return len; }
        }

        /** Scalarized fixed-length array (QF_BV array blasting) representation. */
        record Fixed(ValueType type, List<BitVecExpr> elems) implements Arr {
            @Override public BitVecExpr len(Context ctx) { return ctx.mkBV(elems.size(), 32); }
        }
    }

    record ReturnPath(BoolExpr condition, Val value, Map<Integer, Arr> heap, Trace trace) {}

    private static final class Frame {
        final Val[] locals;
        final List<Val> stack;
        final Map<Integer, Arr> heap;
        BoolExpr condition;
        Trace trace;

        Frame(Val[] locals, List<Val> stack, Map<Integer, Arr> heap, BoolExpr condition, Trace trace) {
            this.locals = locals;
            this.stack = stack;
            this.heap = heap;
            this.condition = condition;
            this.trace = trace;
        }

        Val pop() { return stack.remove(stack.size() - 1); }
        BitVecExpr popBits() {
            Val v = pop();
            if (v instanceof Val.Bits b) return b.expr();
            throw new Incomplete("expected primitive value on operand stack");
        }
        void push(Val value) { stack.add(Objects.requireNonNull(value)); }
        void pushBits(BitVecExpr expr) { push(new Val.Bits(Objects.requireNonNull(expr))); }

        Frame fork(BoolExpr cond, Trace nextTrace) {
            return new Frame(locals.clone(), new ArrayList<>(stack), new LinkedHashMap<>(heap), cond, nextTrace);
        }
    }

    private final Context ctx;
    private final Predicate<BoolExpr> solverCheck;
    private final Runnable checkTime;
    private final Result.Stats stats;
    private final int maxPaths, maxUnroll;
    private final boolean blastFixedArrays;
    private final Set<String> incomplete = new LinkedHashSet<>();
    private record MethodKey(String classpath, String owner, String name, String desc) {}
    private final Map<MethodKey, Target> helpers = new HashMap<>();
    private final Map<String, Integer> allocSiteIds = new HashMap<>();
    private int nextAllocId;
    private int steps;
    private boolean usedSymbolicArray;

    SymbolicExecutor(Context ctx, Predicate<BoolExpr> solverCheck, Runnable checkTime,
                     Result.Stats stats, int maxPaths, int maxUnroll, int initialAllocId, boolean blastFixedArrays) {
        this.ctx = ctx;
        this.solverCheck = solverCheck;
        this.checkTime = checkTime;
        this.stats = stats;
        this.maxPaths = maxPaths;
        this.maxUnroll = maxUnroll;
        this.nextAllocId = initialAllocId;
        this.blastFixedArrays = blastFixedArrays;
    }

    boolean usedSymbolicArray() {
        return usedSymbolicArray;
    }

    String limitReason() {
        return incomplete.isEmpty() ? null : String.join("; ", incomplete);
    }

    /** Short-circuits literal true/false conditions after simplification before invoking Z3. */
    private boolean isFeasible(BoolExpr condition) {
        BoolExpr simplified = (BoolExpr) condition.simplify();
        if (simplified.isFalse()) {
            stats.skippedSolverCalls++;
            return false;
        }
        if (simplified.isTrue()) {
            stats.skippedSolverCalls++;
            return true;
        }
        return solverCheck.test(simplified);
    }

    private BitVecExpr selectBits(BoolExpr guard, BitVecExpr yes, BitVecExpr no) {
        if (guard.isTrue() || yes.equals(no)) return yes;
        if (guard.isFalse()) return no;
        // Keep a common accumulator outside the ITE: if (c) x += d becomes x + ite(c, d, 0).
        if (yes.isBVAdd() && yes.getNumArgs() == 2 && yes.getArgs()[0].equals(no)) {
            return conditionalAdd(no, (BitVecExpr) yes.getArgs()[1], guard);
        }
        if (no.isBVAdd() && no.getNumArgs() == 2 && no.getArgs()[0].equals(yes)) {
            return conditionalAdd(yes, (BitVecExpr) no.getArgs()[1], ctx.mkNot(guard));
        }
        return (BitVecExpr) ctx.mkITE(guard, yes, no);
    }

    private BitVecExpr conditionalAdd(BitVecExpr base, BitVecExpr delta, BoolExpr guard) {
        return ctx.mkBVAdd(base, ctx.mkITE(guard, delta, ctx.mkBV(0, base.getSortSize())));
    }

    private Val selectVal(BoolExpr guard, Val yes, Val no) {
        if (yes == null || no == null) return null;
        if (yes.equals(no)) return yes;
        if (yes instanceof Val.Bits a && no instanceof Val.Bits b) {
            if (a.expr().getSortSize() != b.expr().getSortSize()) {
                throw new Incomplete("inconsistent bit-width at CFG join");
            }
            return new Val.Bits(selectBits(guard, a.expr(), b.expr()));
        }
        if (yes instanceof Val.Ptr a && no instanceof Val.Ptr b) {
            return mergePtr(guard, a, b);
        }
        return null;
    }

    /** Merges two flat path-sensitive points-to maps without nested choice trees. */
    private Val.Ptr mergePtr(BoolExpr guard, Val.Ptr a, Val.Ptr b) {
        if (a.equals(b)) return a;
        var merged = new LinkedHashMap<Integer, BoolExpr>();
        BoolExpr notGuard = ctx.mkNot(guard);
        for (var e : a.targets.entrySet()) {
            int id = e.getKey();
            BoolExpr ga = e.getValue();
            BoolExpr gb = b.targets.get(id);
            BoolExpr g = gb == null ? ctx.mkAnd(guard, ga) : (BoolExpr) ctx.mkITE(guard, ga, gb);
            BoolExpr s = (BoolExpr) g.simplify();
            if (!s.isFalse()) merged.put(id, s);
        }
        for (var e : b.targets.entrySet()) {
            int id = e.getKey();
            if (a.targets.containsKey(id)) continue;
            BoolExpr s = (BoolExpr) ctx.mkAnd(notGuard, e.getValue()).simplify();
            if (!s.isFalse()) merged.put(id, s);
        }
        return new Val.Ptr(Collections.unmodifiableMap(merged));
    }

    @SuppressWarnings("unchecked")
    Arr.Symbolic toSymbolic(Arr arr) {
        usedSymbolicArray = true;
        if (arr instanceof Arr.Symbolic s) return s;
        var f = (Arr.Fixed) arr;
        ArrayExpr<BitVecSort, BitVecSort> a = (ArrayExpr<BitVecSort, BitVecSort>)
                ctx.mkConstArray(ctx.mkBitVecSort(32), ctx.mkBV(0, f.type.bits));
        for (int i = 0; i < f.elems.size(); i++) {
            a = ctx.mkStore(a, ctx.mkBV(i, 32), f.elems.get(i));
        }
        return new Arr.Symbolic(f.type, a, ctx.mkBV(f.elems.size(), 32));
    }

    @SuppressWarnings("unchecked")
    private Arr mergeArr(BoolExpr guard, Arr a, Arr b) {
        if (guard.isTrue() || a.equals(b)) return a;
        if (guard.isFalse()) return b;
        if (a instanceof Arr.Fixed fa && b instanceof Arr.Fixed fb && fa.elems.size() == fb.elems.size()) {
            int n = fa.elems.size();
            var merged = new ArrayList<BitVecExpr>(n);
            for (int i = 0; i < n; i++) {
                merged.add(selectBits(guard, fa.elems.get(i), fb.elems.get(i)));
            }
            return new Arr.Fixed(fa.type, List.copyOf(merged));
        }
        Arr.Symbolic sa = toSymbolic(a);
        Arr.Symbolic sb = toSymbolic(b);
        var elems = sa.elems.equals(sb.elems) ? sa.elems
                : (ArrayExpr<BitVecSort, BitVecSort>) ctx.mkITE(guard, sa.elems, sb.elems);
        return new Arr.Symbolic(sa.type, elems, selectBits(guard, sa.len, sb.len));
    }

    private Map<Integer, Arr> mergeHeaps(BoolExpr guard, Map<Integer, Arr> a, Map<Integer, Arr> b) {
        if (a.isEmpty() && b.isEmpty()) return a;
        var merged = new LinkedHashMap<Integer, Arr>();
        for (var e : a.entrySet()) {
            int id = e.getKey();
            Arr aa = e.getValue();
            Arr bb = b.get(id);
            merged.put(id, bb == null || aa.equals(bb) ? aa : mergeArr(guard, aa, bb));
        }
        for (var e : b.entrySet()) {
            merged.putIfAbsent(e.getKey(), e.getValue());
        }
        return merged;
    }

    private Frame merge(Frame a, Frame b) {
        if (a.stack.size() != b.stack.size()) throw new Incomplete("inconsistent stack height at CFG join");
        for (int i = 0; i < a.locals.length; i++) {
            a.locals[i] = selectVal(a.condition, a.locals[i], b.locals[i]);
        }
        for (int i = 0; i < a.stack.size(); i++) {
            a.stack.set(i, selectVal(a.condition, a.stack.get(i), b.stack.get(i)));
        }
        Map<Integer, Arr> mergedHeap = mergeHeaps(a.condition, a.heap, b.heap);
        a.heap.clear();
        a.heap.putAll(mergedHeap);
        a.trace = new Trace.Choice(a.condition, a.trace, b.trace);
        a.condition = (BoolExpr) ctx.mkOr(a.condition, b.condition).simplify();
        stats.merges++;
        return a;
    }

    /** Path-level guard: records an issue if unsafe inputs are feasible, and continues on the safe subset. */
    private boolean checkSafe(Frame f, BoolExpr safe, String issue) {
        BoolExpr unsafe = (BoolExpr) ctx.mkAnd(f.condition, ctx.mkNot(safe)).simplify();
        if (isFeasible(unsafe)) {
            incomplete.add(issue);
            f.condition = (BoolExpr) ctx.mkAnd(f.condition, safe).simplify();
            return isFeasible(f.condition);
        }
        return true;
    }

    BoolExpr isNullExpr(Val ref) {
        if (ref instanceof Val.Ptr p) {
            return p.targets.getOrDefault(NULL_ID, ctx.mkFalse());
        }
        throw new Incomplete("expected array reference");
    }

    private BoolExpr refEq(Val a, Val b) {
        if (!(a instanceof Val.Ptr pa) || !(b instanceof Val.Ptr pb)) {
            throw new Incomplete("expected array reference");
        }
        if (pa.targets.size() == 1 && pb.targets.size() == 1) {
            var ea = pa.targets.entrySet().iterator().next();
            var eb = pb.targets.entrySet().iterator().next();
            if (ea.getValue().isTrue() && eb.getValue().isTrue()) {
                return ea.getKey().equals(eb.getKey()) ? ctx.mkTrue() : ctx.mkFalse();
            }
        }
        var disjuncts = new ArrayList<BoolExpr>();
        for (var e : pa.targets.entrySet()) {
            BoolExpr gb = pb.targets.get(e.getKey());
            if (gb != null) {
                BoolExpr both = (BoolExpr) ctx.mkAnd(e.getValue(), gb).simplify();
                if (!both.isFalse()) disjuncts.add(both);
            }
        }
        if (disjuncts.isEmpty()) return ctx.mkFalse();
        if (disjuncts.size() == 1) return disjuncts.get(0);
        return (BoolExpr) ctx.mkOr(disjuncts.toArray(BoolExpr[]::new)).simplify();
    }

    Arr resolveArr(Val ref, Map<Integer, Arr> heap) {
        if (!(ref instanceof Val.Ptr ptr)) throw new Incomplete("null or non-array dereference");
        var nonNull = new ArrayList<Map.Entry<Integer, BoolExpr>>(ptr.targets.size());
        for (var e : ptr.targets.entrySet()) {
            if (e.getKey() != NULL_ID) nonNull.add(e);
        }
        if (nonNull.isEmpty()) throw new Incomplete("null or non-array dereference");
        int last = nonNull.size() - 1;
        Arr acc = Objects.requireNonNull(heap.get(nonNull.get(last).getKey()), "missing heap array");
        for (int i = last - 1; i >= 0; i--) {
            var e = nonNull.get(i);
            Arr cur = Objects.requireNonNull(heap.get(e.getKey()), "missing heap array " + e.getKey());
            acc = mergeArr(e.getValue(), cur, acc);
        }
        return acc;
    }

    private BitVecExpr selectElem(Arr arr, BitVecExpr idx) {
        if (arr instanceof Arr.Fixed f) {
            int n = f.elems.size();
            if (n == 0) return ctx.mkBV(0, f.type.bits);
            BitVecExpr sIdx = (BitVecExpr) idx.simplify();
            if (sIdx instanceof BitVecNum num) {
                long pos = num.getBigInteger().longValue();
                if (pos >= 0 && pos < n) return f.elems.get((int) pos);
            }
            BitVecExpr res = f.elems.get(n - 1);
            for (int i = n - 2; i >= 0; i--) {
                BoolExpr eq = (BoolExpr) ctx.mkEq(sIdx, ctx.mkBV(i, 32)).simplify();
                res = selectBits(eq, f.elems.get(i), res);
            }
            return res;
        }
        return (BitVecExpr) ctx.mkSelect(((Arr.Symbolic) arr).elems, idx);
    }

    @SuppressWarnings("unchecked")
    private Arr updateArr(Arr cur, BitVecExpr idx, BitVecExpr elem, BoolExpr guard) {
        BitVecExpr narrowed = narrowForStore(cur.type(), elem);
        if (cur instanceof Arr.Fixed f) {
            int n = f.elems.size();
            if (n == 0) return f;
            BitVecExpr sIdx = (BitVecExpr) idx.simplify();
            if (sIdx instanceof BitVecNum num) {
                long pos = num.getBigInteger().longValue();
                if (pos < 0 || pos >= n) return f;
                var next = new ArrayList<BitVecExpr>(f.elems);
                int slot = (int) pos;
                next.set(slot, guard.isTrue() ? narrowed : selectBits(guard, narrowed, f.elems.get(slot)));
                return new Arr.Fixed(f.type, List.copyOf(next));
            }
            var next = new ArrayList<BitVecExpr>(n);
            for (int i = 0; i < n; i++) {
                BoolExpr eq = (BoolExpr) ctx.mkEq(sIdx, ctx.mkBV(i, 32)).simplify();
                BoolExpr hit = guard.isTrue() ? eq : (BoolExpr) ctx.mkAnd(guard, eq).simplify();
                next.add(selectBits(hit, narrowed, f.elems.get(i)));
            }
            return new Arr.Fixed(f.type, List.copyOf(next));
        }
        Arr.Symbolic s = (Arr.Symbolic) cur;
        ArrayExpr<BitVecSort, BitVecSort> updated = ctx.mkStore(s.elems, idx, narrowed);
        ArrayExpr<BitVecSort, BitVecSort> next = guard.isTrue() ? updated
                : (ArrayExpr<BitVecSort, BitVecSort>) ctx.mkITE(guard, updated, s.elems);
        return new Arr.Symbolic(s.type, next, s.len);
    }

    private void storeArr(Val ref, Map<Integer, Arr> heap, BitVecExpr idx, BitVecExpr elem) {
        if (!(ref instanceof Val.Ptr ptr)) throw new Incomplete("expected array reference for store");
        var nonNull = new ArrayList<Map.Entry<Integer, BoolExpr>>(ptr.targets.size());
        for (var e : ptr.targets.entrySet()) {
            if (e.getKey() != NULL_ID) nonNull.add(e);
        }
        if (nonNull.isEmpty()) throw new Incomplete("null dereference for store");
        if (nonNull.size() == 1) {
            int id = nonNull.get(0).getKey();
            heap.put(id, updateArr(heap.get(id), idx, elem, ctx.mkTrue()));
            return;
        }
        for (var e : nonNull) {
            int id = e.getKey();
            heap.put(id, updateArr(heap.get(id), idx, elem, e.getValue()));
        }
    }

    private BitVecExpr widenAfterLoad(ValueType arrType, BitVecExpr raw) {
        return switch (arrType) {
            case INT_ARRAY, LONG_ARRAY -> raw;
            case BYTE_ARRAY -> ctx.mkSignExt(24, raw);
            case BOOLEAN_ARRAY -> ctx.mkZeroExt(24, raw);
            case SHORT_ARRAY -> ctx.mkSignExt(16, raw);
            case CHAR_ARRAY -> ctx.mkZeroExt(16, raw);
            default -> throw new AssertionError(arrType);
        };
    }

    private BitVecExpr narrowForStore(ValueType arrType, BitVecExpr val) {
        return switch (arrType) {
            case INT_ARRAY, LONG_ARRAY -> val;
            case BYTE_ARRAY -> ctx.mkExtract(7, 0, val);
            case BOOLEAN_ARRAY -> ctx.mkExtract(7, 0, ctx.mkBVAND(val, ctx.mkBV(1, 32)));
            case SHORT_ARRAY, CHAR_ARRAY -> ctx.mkExtract(15, 0, val);
            default -> throw new AssertionError(arrType);
        };
    }

    // All incoming edges precede their destination in the unfolded CFG. Merge before executing it.
    private final class Worklist {
        final TreeMap<Long, Frame> pending = new TreeMap<>();
        final Target target;
        final int size;
        long round;
        int pc;

        Worklist(Target target, Frame initial) {
            this.target = target;
            size = target.code().instructions.size();
            pending.put(0L, initial);
        }

        Frame take() {
            var first = pending.pollFirstEntry();
            round = first.getKey() / size;
            pc = (int) (first.getKey() % size);
            return first.getValue();
        }

        void send(int dest, Frame state) {
            if (dest >= size || dest < 0) throw new Incomplete(target.signature() + ": invalid edge at @" + pc);
            long nextRound = round + (dest <= pc ? 1 : 0);
            if (nextRound > maxUnroll) {
                incomplete.add("back edge limit " + maxUnroll + " at " + target.signature() + " @" + dest);
                return;
            }
            pending.merge(nextRound * size + dest, state, SymbolicExecutor.this::merge);
        }

        void branch(Frame f, int dest, BoolExpr edge, String step) {
            BoolExpr condition = (BoolExpr) ctx.mkAnd(f.condition, edge).simplify();
            if (isFeasible(condition)) {
                send(dest, f.fork(condition, new Trace.Step(f.trace, step)));
            }
        }
    }

    ReturnPath explore(Target target, Val[] inputs, Map<Integer, Arr> initialHeap, List<ReturnPath> paths) {
        return execute(target, inputs, initialHeap, ctx.mkTrue(), null, 0, paths);
    }

    @SuppressWarnings("unchecked")
    private ReturnPath execute(Target target, Val[] args, Map<Integer, Arr> initialHeap,
                               BoolExpr entry, Trace prefix, int depth, List<ReturnPath> paths) {
        MethodNode method = target.code();
        if ((method.access & (ACC_NATIVE | ACC_SYNCHRONIZED)) != 0 || !method.tryCatchBlocks.isEmpty()) {
            throw new Incomplete(target.signature() + ": native, synchronized or exception handling");
        }
        if (depth > 8) throw new Incomplete("call depth limit 8 at " + target.signature());
        InsnList code = method.instructions;
        int[] lines = new int[code.size()];
        int line = 0;
        for (int i = 0; i < code.size(); i++) {
            if (code.get(i) instanceof LineNumberNode mark) line = mark.line;
            lines[i] = line;
        }

        Val[] locals = new Val[method.maxLocals];
        List<ValueType> paramTypes = target.types().params();
        int slot = 0;
        for (int i = 0; i < args.length; i++) {
            locals[slot] = args[i];
            slot += paramTypes.get(i).slots;
        }

        var work = new Worklist(target, new Frame(locals, new ArrayList<>(),
                new LinkedHashMap<>(initialHeap), entry, prefix));
        while (!work.pending.isEmpty()) {
            Frame f = work.take();
            int pc = work.pc;
            if ((++steps & 255) == 0) checkTime.run();
            if (steps > 200_000) throw new Incomplete("instruction limit 200000 at " + target.signature() + " @" + pc);
            AbstractInsnNode insn = code.get(pc);
            int op = insn.getOpcode();
            int next = pc + 1;
            switch (op) {
                case -1, NOP -> {} // labels and line numbers
                case ACONST_NULL -> f.push(Val.Ptr.nullPtr(ctx));
                case ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5 ->
                        f.pushBits(ctx.mkBV(op - ICONST_0, 32));
                case LCONST_0, LCONST_1 -> f.pushBits(ctx.mkBV(op == LCONST_0 ? 0L : 1L, 64));
                case BIPUSH, SIPUSH -> f.pushBits(ctx.mkBV(((IntInsnNode) insn).operand, 32));
                case LDC -> {
                    Object cst = ((LdcInsnNode) insn).cst;
                    if (cst instanceof Integer n) f.pushBits(ctx.mkBV(n, 32));
                    else if (cst instanceof Long l) f.pushBits(ctx.mkBV(l, 64));
                    else {
                        incomplete.add(target.signature() + ": non-int/long LDC at @" + pc);
                        continue;
                    }
                }
                case ILOAD, LLOAD, ALOAD -> f.push(f.locals[((VarInsnNode) insn).var]);
                case ISTORE, LSTORE, ASTORE -> f.locals[((VarInsnNode) insn).var] = f.pop();
                case IINC -> {
                    var inc = (IincInsnNode) insn;
                    BitVecExpr cur = ((Val.Bits) f.locals[inc.var]).expr();
                    f.locals[inc.var] = new Val.Bits(ctx.mkBVAdd(cur, ctx.mkBV(inc.incr, 32)));
                }
                case POP -> f.pop();
                case POP2 -> { if (!f.pop().isWide()) f.pop(); }
                case DUP -> f.push(f.stack.get(f.stack.size() - 1));
                case DUP_X1 -> {
                    Val v1 = f.pop(), v2 = f.pop();
                    f.push(v1); f.push(v2); f.push(v1);
                }
                case DUP_X2 -> {
                    Val v1 = f.pop(), v2 = f.pop();
                    if (v2.isWide()) { f.push(v1); f.push(v2); f.push(v1); }
                    else { Val v3 = f.pop(); f.push(v1); f.push(v3); f.push(v2); f.push(v1); }
                }
                case DUP2 -> {
                    Val v1 = f.pop();
                    if (v1.isWide()) { f.push(v1); f.push(v1); }
                    else { Val v2 = f.pop(); f.push(v2); f.push(v1); f.push(v2); f.push(v1); }
                }
                case DUP2_X1 -> {
                    Val v1 = f.pop();
                    if (v1.isWide()) { Val v2 = f.pop(); f.push(v1); f.push(v2); f.push(v1); }
                    else { Val v2 = f.pop(), v3 = f.pop(); f.push(v2); f.push(v1); f.push(v3); f.push(v2); f.push(v1); }
                }
                case DUP2_X2 -> {
                    Val v1 = f.pop();
                    if (v1.isWide()) {
                        Val v2 = f.pop();
                        if (v2.isWide()) { f.push(v1); f.push(v2); f.push(v1); }
                        else { Val v3 = f.pop(); f.push(v1); f.push(v3); f.push(v2); f.push(v1); }
                    } else {
                        Val v2 = f.pop(), v3 = f.pop();
                        if (v3.isWide()) { f.push(v2); f.push(v1); f.push(v3); f.push(v2); f.push(v1); }
                        else { Val v4 = f.pop(); f.push(v2); f.push(v1); f.push(v4); f.push(v3); f.push(v2); f.push(v1); }
                    }
                }
                case SWAP -> { Val v1 = f.pop(), v2 = f.pop(); f.push(v1); f.push(v2); }
                case INEG, LNEG, I2L, L2I, I2B, I2S, I2C -> f.pushBits(IntOps.unary(ctx, op, f.popBits()));
                case LCMP -> {
                    BitVecExpr right = f.popBits();
                    f.pushBits(IntOps.lcmp(ctx, f.popBits(), right));
                }
                case IADD, ISUB, IMUL, IDIV, IREM, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
                     LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR, LSHL, LSHR, LUSHR -> {
                    BitVecExpr right = f.popBits();
                    BitVecExpr left = f.popBits();
                    if (op == IDIV || op == IREM || op == LDIV || op == LREM) {
                        BitVecExpr zero = ctx.mkBV(0, right.getSortSize());
                        if (!checkSafe(f, ctx.mkNot(ctx.mkEq(right, zero)),
                                target.signature() + ": possible division by zero at @" + pc)) {
                            continue;
                        }
                    }
                    f.pushBits(IntOps.binary(ctx, op, left, right));
                }
                case NEWARRAY -> {
                    BitVecExpr len = f.popBits();
                    ValueType arrType = ValueType.fromNewArrayOperand(((IntInsnNode) insn).operand);
                    if (arrType == null) {
                        incomplete.add(target.signature() + ": unsupported NEWARRAY type at @" + pc);
                        continue;
                    }
                    if (!checkSafe(f, ctx.mkBVSGE(len, ctx.mkBV(0, 32)),
                            target.signature() + ": possible negative array size at @" + pc)) {
                        continue;
                    }
                    String allocKey = depth + ":" + target.signature() + ":" + work.round + ":" + pc;
                    int id = allocSiteIds.computeIfAbsent(allocKey, k -> nextAllocId++);
                    BitVecExpr sLen = blastFixedArrays ? (BitVecExpr) len.simplify() : len;
                    Arr allocated;
                    if (blastFixedArrays && sLen instanceof BitVecNum num) {
                        long n = num.getBigInteger().longValue();
                        if (n >= 0 && n <= MAX_BLAST_ALLOC) {
                            allocated = new Arr.Fixed(arrType, Collections.nCopies((int) n, ctx.mkBV(0, arrType.bits)));
                        } else {
                            usedSymbolicArray = true;
                            ArrayExpr<BitVecSort, BitVecSort> empty = (ArrayExpr<BitVecSort, BitVecSort>)
                                    ctx.mkConstArray(ctx.mkBitVecSort(32), ctx.mkBV(0, arrType.bits));
                            allocated = new Arr.Symbolic(arrType, empty, len);
                        }
                    } else {
                        usedSymbolicArray = true;
                        ArrayExpr<BitVecSort, BitVecSort> empty = (ArrayExpr<BitVecSort, BitVecSort>)
                                ctx.mkConstArray(ctx.mkBitVecSort(32), ctx.mkBV(0, arrType.bits));
                        allocated = new Arr.Symbolic(arrType, empty, len);
                    }
                    f.heap.put(id, allocated);
                    f.push(Val.Ptr.of(ctx, id));
                }
                case ARRAYLENGTH -> {
                    Val ref = f.pop();
                    if (!checkSafe(f, ctx.mkNot(isNullExpr(ref)),
                            target.signature() + ": possible null dereference at @" + pc)) {
                        continue;
                    }
                    f.pushBits(resolveArr(ref, f.heap).len(ctx));
                }
                case IALOAD, LALOAD, BALOAD, SALOAD, CALOAD -> {
                    BitVecExpr idx = f.popBits();
                    Val ref = f.pop();
                    if (!checkSafe(f, ctx.mkNot(isNullExpr(ref)),
                            target.signature() + ": possible null dereference at @" + pc)) {
                        continue;
                    }
                    Arr arr = resolveArr(ref, f.heap);
                    BoolExpr inBounds = ctx.mkAnd(ctx.mkBVSGE(idx, ctx.mkBV(0, 32)), ctx.mkBVSLT(idx, arr.len(ctx)));
                    if (!checkSafe(f, inBounds, target.signature() + ": possible array index out of bounds at @" + pc)) {
                        continue;
                    }
                    BitVecExpr raw = selectElem(arr, idx);
                    f.pushBits(widenAfterLoad(arr.type(), raw));
                }
                case IASTORE, LASTORE, BASTORE, SASTORE, CASTORE -> {
                    BitVecExpr val = f.popBits();
                    BitVecExpr idx = f.popBits();
                    Val ref = f.pop();
                    if (!checkSafe(f, ctx.mkNot(isNullExpr(ref)),
                            target.signature() + ": possible null dereference at @" + pc)) {
                        continue;
                    }
                    Arr arr = resolveArr(ref, f.heap);
                    BoolExpr inBounds = ctx.mkAnd(ctx.mkBVSGE(idx, ctx.mkBV(0, 32)), ctx.mkBVSLT(idx, arr.len(ctx)));
                    if (!checkSafe(f, inBounds, target.signature() + ": possible array index out of bounds at @" + pc)) {
                        continue;
                    }
                    storeArr(ref, f.heap, idx, val);
                }
                case GOTO -> next = code.indexOf(((JumpInsnNode) insn).label);
                case IFNULL, IFNONNULL -> {
                    Val ref = f.pop();
                    String site = location(target, lines[pc], pc, op);
                    BoolExpr isNull = isNullExpr(ref);
                    BoolExpr jump = op == IFNULL ? isNull : ctx.mkNot(isNull);
                    int dest = code.indexOf(((JumpInsnNode) insn).label);
                    work.branch(f, next, ctx.mkNot(jump), site + " fall-through");
                    work.branch(f, dest, jump, site + " jump");
                    continue;
                }
                case IF_ACMPEQ, IF_ACMPNE -> {
                    Val right = f.pop(), left = f.pop();
                    String site = location(target, lines[pc], pc, op);
                    BoolExpr eq = refEq(left, right);
                    BoolExpr jump = op == IF_ACMPEQ ? eq : ctx.mkNot(eq);
                    int dest = code.indexOf(((JumpInsnNode) insn).label);
                    work.branch(f, next, ctx.mkNot(jump), site + " fall-through");
                    work.branch(f, dest, jump, site + " jump");
                    continue;
                }
                case TABLESWITCH, LOOKUPSWITCH -> {
                    BitVecExpr key = f.popBits();
                    var table = insn instanceof TableSwitchInsnNode t ? t : null;
                    var lookup = insn instanceof LookupSwitchInsnNode l ? l : null;
                    var labels = table != null ? table.labels : lookup.labels;
                    var fallback = table != null ? table.dflt : lookup.dflt;
                    String site = location(target, lines[pc], pc, op);
                    var guards = new BoolExpr[labels.size()];
                    for (int i = 0; i < labels.size(); i++) {
                        int k = table != null ? table.min + i : lookup.keys.get(i);
                        guards[i] = ctx.mkEq(key, ctx.mkBV(k, 32));
                        work.branch(f, code.indexOf(labels.get(i)), guards[i], site + " case " + k);
                    }
                    work.branch(f, code.indexOf(fallback), ctx.mkNot(ctx.mkOr(guards)), site + " default");
                    continue;
                }
                case INVOKESTATIC -> {
                    if (!invoke(target, (MethodInsnNode) insn, f, depth, location(target, lines[pc], pc, op))) {
                        continue;
                    }
                }
                case IRETURN, LRETURN, ARETURN, RETURN -> {
                    if (paths.size() >= maxPaths) throw new Incomplete(target.signature() + ": path limit " + maxPaths);
                    Val retVal = op == RETURN ? null : f.pop();
                    paths.add(new ReturnPath(f.condition, retVal, new LinkedHashMap<>(f.heap),
                            new Trace.Step(f.trace, location(target, lines[pc], pc, op))));
                    continue;
                }
                default -> {
                    String site = location(target, lines[pc], pc, op);
                    if (op < IFEQ || op > IF_ICMPLE) {
                        incomplete.add(target.signature() + ": unsupported " + site);
                        continue;
                    }
                    BitVecExpr right = op >= IF_ICMPEQ ? f.popBits() : ctx.mkBV(0, 32);
                    BitVecExpr left = f.popBits();
                    BoolExpr jump = IntOps.compare(ctx, op, left, right);
                    var test = (JumpInsnNode) insn;
                    int dest = code.indexOf(test.label);
                    BitVecExpr iterations = CounterLoop.apply(ctx, test, jump, left, right,
                            f.locals, f.condition, this::isFeasible);
                    if (iterations == null) {
                        work.branch(f, next, ctx.mkNot(jump), site + " fall-through");
                        work.branch(f, dest, jump, site + " jump");
                        continue;
                    }
                    stats.loopSummaries++;
                    f.trace = new Trace.Step(f.trace, site, iterations);
                    next = dest;
                }
            }
            work.send(next, f);
        }
        if (paths.isEmpty()) {
            throw new Incomplete(incomplete.isEmpty() ? target.signature() + ": no normal return" : limitReason());
        }
        ReturnPath result = paths.get(0);
        for (int i = 1; i < paths.size(); i++) {
            var p = paths.get(i);
            Val mergedVal = (p.value == null && result.value == null) ? null
                    : selectVal(p.condition, p.value, result.value);
            result = new ReturnPath((BoolExpr) ctx.mkOr(p.condition, result.condition).simplify(),
                    mergedVal, mergeHeaps(p.condition, p.heap, result.heap),
                    new Trace.Choice(p.condition, p.trace, result.trace));
        }
        return result;
    }

    private boolean invoke(Target caller, MethodInsnNode call, Frame f, int depth, String site) {
        stats.calls++;
        f.trace = new Trace.Step(f.trace, site + " " + call.owner.replace('/', '.') + "#" + call.name);
        ValueType.Signature sig = ValueType.parseDescriptor(call.desc, true);
        if (sig == null) {
            incomplete.add("unsupported static call " + call.owner.replace('/', '.') + "#" + call.name + call.desc);
            return false;
        }
        int n = sig.params().size();
        var rawArgs = new Val[n];
        for (int i = n - 1; i >= 0; i--) rawArgs[i] = f.pop();

        // Check pure JDK built-in methods first.
        if (sig.ret() != null && !sig.ret().isArray()
                && sig.params().stream().noneMatch(ValueType::isArray)) {
            var bitArgs = new BitVecExpr[n];
            for (int i = 0; i < n; i++) bitArgs[i] = ((Val.Bits) rawArgs[i]).expr();
            BitVecExpr builtin = IntOps.builtin(ctx, call.owner, call.name, call.desc, bitArgs);
            if (builtin != null) {
                f.pushBits(builtin);
                return true;
            }
        }

        var key = new MethodKey(caller.classpath(), call.owner, call.name, call.desc);
        Target callee;
        try {
            callee = helpers.computeIfAbsent(key, k -> caller.helper(call));
        } catch (Incomplete e) {
            incomplete.add(e.getMessage());
            return false;
        }
        var summary = execute(callee, rawArgs, f.heap, f.condition, f.trace, depth + 1, new ArrayList<>());
        f.condition = summary.condition;
        f.heap.clear();
        f.heap.putAll(summary.heap);
        f.trace = summary.trace;
        if (callee.types().ret() != null) f.push(summary.value);
        return true;
    }

    private static String location(Target target, int line, int pc, int op) {
        return (line > 0 ? "line " + line : target.signature()) + " @" + pc + " " + Printer.OPCODES[op];
    }
}
