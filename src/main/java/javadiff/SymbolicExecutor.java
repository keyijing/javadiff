package javadiff;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.util.Printer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import static org.objectweb.asm.Opcodes.*;

/** Depth-first traversal of the bytecode CFG. A frame owns its stack and local slots. */
final class SymbolicExecutor {
    record ReturnPath(BoolExpr condition, BitVecExpr value, List<String> trace) {}

    private record Frame(int pc, BitVecExpr[] locals, ArrayDeque<BitVecExpr> stack,
                         BoolExpr condition, List<String> trace) {}

    private final Context ctx;
    private final Predicate<BoolExpr> feasible;
    private final int maxPaths;

    SymbolicExecutor(Context ctx, Predicate<BoolExpr> feasible, int maxPaths) {
        this.ctx = ctx;
        this.feasible = feasible;
        this.maxPaths = maxPaths;
    }

    void explore(Target target, BitVecExpr[] inputs, List<ReturnPath> paths) {
        MethodNode method = target.code();
        if ((method.access & (ACC_NATIVE | ACC_SYNCHRONIZED)) != 0 || !method.tryCatchBlocks.isEmpty()) {
            throw new Incomplete(target.signature() + ": native, synchronized or exception handling");
        }
        InsnList code = method.instructions;
        int[] lines = new int[code.size()];
        int line = 0;
        for (int i = 0; i < code.size(); i++) {
            if (code.get(i) instanceof LineNumberNode mark) line = mark.line;
            lines[i] = line;
            if (code.get(i) instanceof JumpInsnNode jump && code.indexOf(jump.label) <= i) {
                throw new Incomplete(target.signature() + ": loop/back edge at @" + i);
            }
        }

        var work = new ArrayDeque<Frame>();
        work.push(new Frame(0, Arrays.copyOf(inputs, method.maxLocals), new ArrayDeque<>(),
                ctx.mkTrue(), new ArrayList<>()));
        while (!work.isEmpty()) {
            Frame f = work.pop();
            var stack = f.stack;
            var locals = f.locals;
            execution:
            for (int pc = f.pc; pc < code.size(); pc++) {
                AbstractInsnNode insn = code.get(pc);
                int op = insn.getOpcode();
                if (op < 0 || op == NOP) continue; // labels and line numbers
                switch (op) {
                    case ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5 ->
                            stack.push(ctx.mkBV(op - ICONST_0, 32));
                    case BIPUSH, SIPUSH -> stack.push(ctx.mkBV(((IntInsnNode) insn).operand, 32));
                    case LDC -> {
                        if (!(((LdcInsnNode) insn).cst instanceof Integer n)) {
                            throw new Incomplete(target.signature() + ": non-int LDC at @" + pc);
                        }
                        stack.push(ctx.mkBV(n, 32));
                    }
                    case ILOAD -> stack.push(locals[((VarInsnNode) insn).var]);
                    case ISTORE -> locals[((VarInsnNode) insn).var] = stack.pop();
                    case IINC -> {
                        var inc = (IincInsnNode) insn;
                        locals[inc.var] = ctx.mkBVAdd(locals[inc.var], ctx.mkBV(inc.incr, 32));
                    }
                    case DUP -> stack.push(stack.element());
                    case POP -> stack.pop();
                    case INEG -> stack.push(ctx.mkBVNeg(stack.pop()));
                    case IADD, ISUB -> {
                        var right = stack.pop();
                        var left = stack.pop();
                        stack.push(op == IADD ? ctx.mkBVAdd(left, right) : ctx.mkBVSub(left, right));
                    }
                    case GOTO -> pc = code.indexOf(((JumpInsnNode) insn).label) - 1;
                    case IRETURN -> {
                        if (paths.size() >= maxPaths) {
                            throw new Incomplete(target.signature() + ": path limit " + maxPaths);
                        }
                        f.trace.add(location(target, lines[pc], pc, op));
                        paths.add(new ReturnPath(f.condition, stack.pop(), f.trace));
                        break execution;
                    }
                    default -> {
                        String site = location(target, lines[pc], pc, op);
                        if (op < IFEQ || op > IF_ICMPLE) {
                            throw new Incomplete(target.signature() + ": unsupported " + site);
                        }
                        if (f.trace.size() >= 512) throw new Incomplete("branch depth limit 512 at " + site);
                        var right = op >= IF_ICMPEQ ? stack.pop() : ctx.mkBV(0, 32);
                        BoolExpr jump = compare(op, stack.pop(), right);
                        branch(work, f, pc + 1, ctx.mkNot(jump), site + " fall-through");
                        branch(work, f, code.indexOf(((JumpInsnNode) insn).label), jump, site + " jump");
                        break execution;
                    }
                }
            }
        }
        if (paths.isEmpty()) throw new Incomplete(target.signature() + ": no normal return");
    }

    private void branch(ArrayDeque<Frame> work, Frame f, int pc, BoolExpr edge, String step) {
        BoolExpr condition = ctx.mkAnd(f.condition, edge);
        if (!feasible.test(condition)) return;
        var trace = new ArrayList<>(f.trace);
        trace.add(step);
        work.push(new Frame(pc, f.locals.clone(), new ArrayDeque<>(f.stack), condition, trace));
    }

    private BoolExpr compare(int op, BitVecExpr a, BitVecExpr b) {
        return switch (op) {
            case IFEQ, IF_ICMPEQ -> ctx.mkEq(a, b);
            case IFNE, IF_ICMPNE -> ctx.mkNot(ctx.mkEq(a, b));
            case IFLT, IF_ICMPLT -> ctx.mkBVSLT(a, b);
            case IFLE, IF_ICMPLE -> ctx.mkBVSLE(a, b);
            case IFGT, IF_ICMPGT -> ctx.mkBVSGT(a, b);
            case IFGE, IF_ICMPGE -> ctx.mkBVSGE(a, b);
            default -> throw new AssertionError(op);
        };
    }

    private static String location(Target target, int line, int pc, int op) {
        return (line > 0 ? "line " + line : target.signature()) + " @" + pc + " " + Printer.OPCODES[op];
    }
}
