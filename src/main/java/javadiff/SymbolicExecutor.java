package javadiff;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.util.Printer;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;

import static org.objectweb.asm.Opcodes.*;

/** Forward symbolic execution. The worklist is ordered by (back edges taken, instruction index). */
final class SymbolicExecutor {
    record ReturnPath(BoolExpr condition, BitVecExpr value, Trace trace) {}

    private static final class Frame {
        final BitVecExpr[] locals;
        final List<BitVecExpr> stack;
        BoolExpr condition;
        Trace trace;

        Frame(BitVecExpr[] locals, List<BitVecExpr> stack, BoolExpr condition, Trace trace) {
            this.locals = locals;
            this.stack = stack;
            this.condition = condition;
            this.trace = trace;
        }

        BitVecExpr pop() { return stack.remove(stack.size() - 1); }
        void push(BitVecExpr value) { stack.add(Objects.requireNonNull(value)); }
    }

    private final Context ctx;
    private final Predicate<BoolExpr> feasible;
    private final Runnable checkTime;
    private final Result.Stats stats;
    private final int maxPaths, maxUnroll;
    private final Set<String> truncated = new LinkedHashSet<>();
    private record MethodKey(Path classes, String owner, String name, String desc) {}
    private final Map<MethodKey, Target> helpers = new HashMap<>();
    private int steps;

    SymbolicExecutor(Context ctx, Predicate<BoolExpr> feasible, Runnable checkTime,
                     Result.Stats stats, int maxPaths, int maxUnroll) {
        this.ctx = ctx;
        this.feasible = feasible;
        this.checkTime = checkTime;
        this.stats = stats;
        this.maxPaths = maxPaths;
        this.maxUnroll = maxUnroll;
    }

    String limitReason() {
        return truncated.isEmpty() ? null : "back edge limit " + maxUnroll + " at " + String.join(", ", truncated);
    }

    private BitVecExpr select(BoolExpr guard, BitVecExpr yes, BitVecExpr no) {
        if (yes == null || no == null) return null; // a slot uninitialized on either incoming edge is not readable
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
        return ctx.mkBVAdd(base, ctx.mkITE(guard, delta, ctx.mkBV(0, 32)));
    }

    private Frame merge(Frame a, Frame b) {
        if (a.stack.size() != b.stack.size()) throw new Incomplete("inconsistent stack height at CFG join");
        for (int i = 0; i < a.locals.length; i++) {
            a.locals[i] = select(a.condition, a.locals[i], b.locals[i]);
        }
        for (int i = 0; i < a.stack.size(); i++) {
            a.stack.set(i, select(a.condition, a.stack.get(i), b.stack.get(i)));
        }
        a.trace = new Trace.Choice(a.condition, a.trace, b.trace);
        a.condition = (BoolExpr) ctx.mkOr(a.condition, b.condition).simplify();
        stats.merges++;
        return a;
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
                truncated.add(target.signature() + " @" + dest);
                return;
            }
            pending.merge(nextRound * size + dest, state, SymbolicExecutor.this::merge);
        }

        void branch(Frame f, int dest, BoolExpr edge, String step) {
            BoolExpr condition = (BoolExpr) ctx.mkAnd(f.condition, edge).simplify();
            if (feasible.test(condition)) {
                send(dest, new Frame(f.locals.clone(), new ArrayList<>(f.stack), condition, new Trace.Step(f.trace, step)));
            }
        }
    }

    ReturnPath explore(Target target, BitVecExpr[] inputs, List<ReturnPath> paths) {
        return execute(target, inputs, ctx.mkTrue(), null, 0, paths);
    }

    private ReturnPath execute(Target target, BitVecExpr[] args, BoolExpr entry, Trace prefix,
                               int depth, List<ReturnPath> paths) {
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

        var work = new Worklist(target, new Frame(Arrays.copyOf(args, method.maxLocals), new ArrayList<>(), entry, prefix));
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
                case ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5 ->
                        f.push(ctx.mkBV(op - ICONST_0, 32));
                case BIPUSH, SIPUSH -> f.push(ctx.mkBV(((IntInsnNode) insn).operand, 32));
                case LDC -> {
                    if (!(((LdcInsnNode) insn).cst instanceof Integer n)) {
                        throw new Incomplete(target.signature() + ": non-int LDC at @" + pc);
                    }
                    f.push(ctx.mkBV(n, 32));
                }
                case ILOAD -> f.push(f.locals[((VarInsnNode) insn).var]);
                case ISTORE -> f.locals[((VarInsnNode) insn).var] = f.pop();
                case IINC -> {
                    var inc = (IincInsnNode) insn;
                    f.locals[inc.var] = ctx.mkBVAdd(f.locals[inc.var], ctx.mkBV(inc.incr, 32));
                }
                case DUP -> f.push(f.stack.get(f.stack.size() - 1));
                case POP -> f.pop();
                case INEG -> f.push(ctx.mkBVNeg(f.pop()));
                case IADD, ISUB, IMUL, IDIV, IREM, IAND, IOR, IXOR, ISHL, ISHR, IUSHR -> {
                    var right = f.pop();
                    if ((op == IDIV || op == IREM) && feasible.test(ctx.mkAnd(f.condition, ctx.mkEq(right, ctx.mkBV(0, 32))))) {
                        throw new Incomplete(target.signature() + ": possible division by zero at @" + pc);
                    }
                    f.push(IntOps.binary(ctx, op, f.pop(), right));
                }
                case GOTO -> next = code.indexOf(((JumpInsnNode) insn).label);
                case TABLESWITCH, LOOKUPSWITCH -> {
                    var key = f.pop();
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
                case INVOKESTATIC -> invoke(target, (MethodInsnNode) insn, f, depth, location(target, lines[pc], pc, op));
                case IRETURN -> {
                    if (paths.size() >= maxPaths) throw new Incomplete(target.signature() + ": path limit " + maxPaths);
                    paths.add(new ReturnPath(f.condition, f.pop(), new Trace.Step(f.trace, location(target, lines[pc], pc, op))));
                    continue;
                }
                default -> {
                    String site = location(target, lines[pc], pc, op);
                    if (op < IFEQ || op > IF_ICMPLE) throw new Incomplete(target.signature() + ": unsupported " + site);
                    var right = op >= IF_ICMPEQ ? f.pop() : ctx.mkBV(0, 32);
                    var left = f.pop();
                    BoolExpr jump = IntOps.compare(ctx, op, left, right);
                    var test = (JumpInsnNode) insn;
                    int dest = code.indexOf(test.label);
                    var iterations = CounterLoop.apply(ctx, test, jump, left, right, f.locals, f.condition, feasible);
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
            throw new Incomplete(truncated.isEmpty() ? target.signature() + ": no normal return" : limitReason());
        }
        // Equivalent to a disjunction of all (path condition, return value) cases.
        ReturnPath result = paths.get(0);
        for (int i = 1; i < paths.size(); i++) {
            var p = paths.get(i);
            result = new ReturnPath(ctx.mkOr(p.condition, result.condition), select(p.condition, p.value, result.value),
                    new Trace.Choice(p.condition, p.trace, result.trace));
        }
        return result;
    }

    private void invoke(Target caller, MethodInsnNode call, Frame f, int depth, String site) {
        stats.calls++;
        f.trace = new Trace.Step(f.trace, site + " " + call.owner.replace('/', '.') + "#" + call.name);
        if (call.owner.equals("java/lang/Math") && call.desc.equals("(II)I")
                && (call.name.equals("min") || call.name.equals("max"))) {
            var b = f.pop();
            var a = f.pop();
            f.push(select(call.name.equals("min") ? ctx.mkBVSLT(a, b) : ctx.mkBVSGT(a, b), a, b));
            return;
        }
        var key = new MethodKey(caller.classes(), call.owner, call.name, call.desc);
        var callee = helpers.computeIfAbsent(key, k -> caller.helper(call));
        var args = new BitVecExpr[call.desc.length() - 3]; // (I...I)I
        for (int i = args.length - 1; i >= 0; i--) args[i] = f.pop();
        var summary = execute(callee, args, f.condition, f.trace, depth + 1, new ArrayList<>());
        f.condition = summary.condition;
        f.trace = summary.trace;
        f.push(summary.value);
    }

    private static String location(Target target, int line, int pc, int op) {
        return (line > 0 ? "line " + line : target.signature()) + " @" + pc + " " + Printer.OPCODES[op];
    }
}
