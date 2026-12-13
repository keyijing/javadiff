package javadiff;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.function.Predicate;

import static org.objectweb.asm.Opcodes.*;

/** Exact summary of monotone counting loops whose body consists solely of IINC instructions. */
final class CounterLoop {
    // A null result means the shape was not proved safe; use ordinary execution.
    static BitVecExpr apply(Context ctx, JumpInsnNode test, BoolExpr exit, BitVecExpr left,
                            BitVecExpr right, BitVecExpr[] locals, BoolExpr pc, Predicate<BoolExpr> feasible) {
        int op = test.getOpcode();
        int direction = switch (op) {
            case IFGE, IF_ICMPGE -> 1;  // while (counter < bound)
            case IFLE, IF_ICMPLE -> -1; // while (counter > bound)
            default -> 0;
        };
        if (direction == 0) return null;
        AbstractInsnNode bound = op >= IF_ICMPEQ ? previous(test) : null;
        AbstractInsnNode head = previous(bound == null ? test : bound);
        if (!(head instanceof VarInsnNode load) || head.getOpcode() != ILOAD
                || !left.equals(locals[load.var])) return null;
        int boundSlot = -1;
        if (bound instanceof VarInsnNode v && bound.getOpcode() == ILOAD) {
            if (!right.equals(locals[v.var])) return null;
            boundSlot = v.var;
        } else if (bound != null && (bound.getOpcode() < ICONST_M1 || bound.getOpcode() > LDC)) {
            return null;
        }

        var increments = new ArrayList<IincInsnNode>();
        int step = 0;
        AbstractInsnNode body = next(test);
        while (body instanceof IincInsnNode inc) {
            if (inc.var == boundSlot) return null;
            if (inc.var == load.var) {
                if (step != 0 || Integer.signum(inc.incr) != direction) return null;
                step = inc.incr;
            }
            increments.add(inc);
            body = next(body);
        }
        if (step == 0 || !(body instanceof JumpInsnNode back) || body.getOpcode() != GOTO
                || next(back.label) != head || next(back) != next(test.label)) return null;

        // Before crossing the bound the counter can overshoot by at most |step|-1.
        // Refuse the summary unless that last addition is safe for every entering input.
        int extra = Math.abs(step) - 1;
        BitVecExpr count = step > 0 ? ctx.mkBVSub(right, left) : ctx.mkBVSub(left, right);
        if (extra > 0) {
            BoolExpr risk = step > 0 ? ctx.mkBVSGT(right, ctx.mkBV(Integer.MAX_VALUE - extra, 32))
                    : ctx.mkBVSLT(right, ctx.mkBV(Integer.MIN_VALUE + extra, 32));
            if (feasible.test(ctx.mkAnd(pc, ctx.mkNot(exit), risk))) return null;
            // Unsigned ceil(distance / |step|) without overflowing distance + extra.
            var one = ctx.mkBV(1, 32);
            count = ctx.mkBVAdd(ctx.mkBVUDiv(ctx.mkBVSub(count, one), ctx.mkBV(Math.abs(step), 32)), one);
        }
        BitVecExpr n = (BitVecExpr) ctx.mkITE(exit, ctx.mkBV(0, 32), count);
        for (IincInsnNode inc : increments) {
            var change = ctx.mkBVMul(n, ctx.mkBV(inc.incr, 32));
            locals[inc.var] = ctx.mkBVAdd(locals[inc.var], change);
        }
        return n;
    }

    private static AbstractInsnNode previous(AbstractInsnNode n) {
        do { n = n.getPrevious(); } while (n != null && n.getOpcode() < 0);
        return n;
    }

    private static AbstractInsnNode next(AbstractInsnNode n) {
        do { n = n.getNext(); } while (n != null && n.getOpcode() < 0);
        return n;
    }
}
