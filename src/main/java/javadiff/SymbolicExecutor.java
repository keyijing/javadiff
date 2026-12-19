package javadiff;

import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BitVecExpr;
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
 * 1D primitive arrays via QF_ABV symbolic heap, topological state merging,
 * constant-condition pruning, counting loop summaries, and path-level degradation.
 */
final class SymbolicExecutor {
    sealed interface Val {
        record Bits(BitVecExpr expr) implements Val {
            @Override public boolean isWide() { return expr.getSortSize() == 64; }
        }
        record Ref(int id) implements Val {}
        record RefChoice(BoolExpr guard, Val yes, Val no) implements Val {}
        enum Null implements Val { INSTANCE }

        default boolean isWide() { return false; }
    }

    record Arr(ValueType type, ArrayExpr<BitVecSort, BitVecSort> elems, BitVecExpr len) {}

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
    private final Set<String> incomplete = new LinkedHashSet<>();
    private record MethodKey(String classpath, String owner, String name, String desc) {}
    private final Map<MethodKey, Target> helpers = new HashMap<>();
    private final Map<String, Integer> allocSiteIds = new HashMap<>();
    private int nextAllocId;
    private int steps;

    SymbolicExecutor(Context ctx, Predicate<BoolExpr> solverCheck, Runnable checkTime,
                     Result.Stats stats, int maxPaths, int maxUnroll, int initialAllocId) {
        this.ctx = ctx;
        this.solverCheck = solverCheck;
        this.checkTime = checkTime;
        this.stats = stats;
        this.maxPaths = maxPaths;
        this.maxUnroll = maxUnroll;
        this.nextAllocId = initialAllocId;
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
        if (yes.equals(no)) return yes;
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
        return new Val.RefChoice(guard, yes, no);
    }

    @SuppressWarnings("unchecked")
    private Map<Integer, Arr> mergeHeaps(BoolExpr guard, Map<Integer, Arr> a, Map<Integer, Arr> b) {
        if (a.isEmpty() && b.isEmpty()) return a;
        var merged = new LinkedHashMap<Integer, Arr>();
        for (var e : a.entrySet()) {
            int id = e.getKey();
            Arr aa = e.getValue();
            Arr bb = b.get(id);
            if (bb == null || aa.equals(bb)) {
                merged.put(id, aa);
            } else {
                var elems = aa.elems.equals(bb.elems) ? aa.elems
                        : (ArrayExpr<BitVecSort, BitVecSort>) ctx.mkITE(guard, aa.elems, bb.elems);
                var len = selectBits(guard, aa.len, bb.len);
                merged.put(id, new Arr(aa.type, elems, len));
            }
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

    private BoolExpr isNullExpr(Val ref) {
        if (ref == Val.Null.INSTANCE) return ctx.mkTrue();
        if (ref instanceof Val.Ref) return ctx.mkFalse();
        if (ref instanceof Val.RefChoice c) {
            return (BoolExpr) ctx.mkITE(c.guard, isNullExpr(c.yes), isNullExpr(c.no)).simplify();
        }
        throw new Incomplete("expected array reference");
    }

    private BoolExpr refEq(Val a, Val b) {
        if (a.equals(b)) return ctx.mkTrue();
        if (a instanceof Val.RefChoice c) {
            return (BoolExpr) ctx.mkITE(c.guard, refEq(c.yes, b), refEq(c.no, b)).simplify();
        }
        if (b instanceof Val.RefChoice c) {
            return (BoolExpr) ctx.mkITE(c.guard, refEq(a, c.yes), refEq(a, c.no)).simplify();
        }
        return ctx.mkFalse();
    }

    @SuppressWarnings("unchecked")
    Arr resolveArr(Val ref, Map<Integer, Arr> heap) {
        if (ref instanceof Val.Ref r) {
            return Objects.requireNonNull(heap.get(r.id), "missing heap array " + r.id);
        }
        if (ref instanceof Val.RefChoice c) {
            if (c.yes == Val.Null.INSTANCE) return resolveArr(c.no, heap);
            if (c.no == Val.Null.INSTANCE) return resolveArr(c.yes, heap);
            Arr y = resolveArr(c.yes, heap);
            Arr n = resolveArr(c.no, heap);
            var elems = y.elems.equals(n.elems) ? y.elems
                    : (ArrayExpr<BitVecSort, BitVecSort>) ctx.mkITE(c.guard, y.elems, n.elems);
            return new Arr(y.type, elems, selectBits(c.guard, y.len, n.len));
        }
        throw new Incomplete("null or non-array dereference");
    }

    @SuppressWarnings("unchecked")
    private void storeArr(Val ref, Map<Integer, Arr> heap, BitVecExpr idx, BitVecExpr elem, BoolExpr guard) {
        if (ref instanceof Val.Ref r) {
            Arr cur = heap.get(r.id);
            BitVecExpr narrowed = narrowForStore(cur.type, elem);
            ArrayExpr<BitVecSort, BitVecSort> updated = ctx.mkStore(cur.elems, idx, narrowed);
            ArrayExpr<BitVecSort, BitVecSort> next = guard.isTrue() ? updated
                    : (ArrayExpr<BitVecSort, BitVecSort>) ctx.mkITE(guard, updated, cur.elems);
            heap.put(r.id, new Arr(cur.type, next, cur.len));
        } else if (ref instanceof Val.RefChoice c) {
            storeArr(c.yes, heap, idx, elem, (BoolExpr) ctx.mkAnd(guard, c.guard).simplify());
            storeArr(c.no, heap, idx, elem, (BoolExpr) ctx.mkAnd(guard, ctx.mkNot(c.guard)).simplify());
        } else if (ref != Val.Null.INSTANCE) {
            throw new Incomplete("expected array reference for store");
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
                case ACONST_NULL -> f.push(Val.Null.INSTANCE);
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
                    ArrayExpr<BitVecSort, BitVecSort> empty = (ArrayExpr<BitVecSort, BitVecSort>)
                            ctx.mkConstArray(ctx.mkBitVecSort(32), ctx.mkBV(0, arrType.bits));
                    f.heap.put(id, new Arr(arrType, empty, len));
                    f.push(new Val.Ref(id));
                }
                case ARRAYLENGTH -> {
                    Val ref = f.pop();
                    if (!checkSafe(f, ctx.mkNot(isNullExpr(ref)),
                            target.signature() + ": possible null dereference at @" + pc)) {
                        continue;
                    }
                    f.pushBits(resolveArr(ref, f.heap).len);
                }
                case IALOAD, LALOAD, BALOAD, SALOAD, CALOAD -> {
                    BitVecExpr idx = f.popBits();
                    Val ref = f.pop();
                    if (!checkSafe(f, ctx.mkNot(isNullExpr(ref)),
                            target.signature() + ": possible null dereference at @" + pc)) {
                        continue;
                    }
                    Arr arr = resolveArr(ref, f.heap);
                    BoolExpr inBounds = ctx.mkAnd(ctx.mkBVSGE(idx, ctx.mkBV(0, 32)), ctx.mkBVSLT(idx, arr.len));
                    if (!checkSafe(f, inBounds, target.signature() + ": possible array index out of bounds at @" + pc)) {
                        continue;
                    }
                    BitVecExpr raw = (BitVecExpr) ctx.mkSelect(arr.elems, idx);
                    f.pushBits(widenAfterLoad(arr.type, raw));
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
                    BoolExpr inBounds = ctx.mkAnd(ctx.mkBVSGE(idx, ctx.mkBV(0, 32)), ctx.mkBVSLT(idx, arr.len));
                    if (!checkSafe(f, inBounds, target.signature() + ": possible array index out of bounds at @" + pc)) {
                        continue;
                    }
                    storeArr(ref, f.heap, idx, val, ctx.mkTrue());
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
