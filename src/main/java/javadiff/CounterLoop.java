package javadiff;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.function.Predicate;

import static org.objectweb.asm.Opcodes.*;

/**
 * Exact closed-form summary for monotone counting loops (strict or inclusive bounds)
 * whose body consists of IINC or loop-invariant linear local updates (v = v +/- delta).
 */
final class CounterLoop {
    private record Update(int var, BitVecExpr delta, int constStep, int readVar) {}

    // A null result means the loop shape or wrap-around safety was not proved; use normal unrolling.
    static BitVecExpr apply(Context ctx, JumpInsnNode test, BoolExpr exit, BitVecExpr left,
                            BitVecExpr right, SymbolicExecutor.Val[] locals, BoolExpr pc,
                            Predicate<BoolExpr> feasible) {
        int op = test.getOpcode();
        int direction;
        boolean inclusive;
        switch (op) {
            case IFGE, IF_ICMPGE -> { direction = 1; inclusive = false; }  // while (c < b)
            case IFGT, IF_ICMPGT -> { direction = 1; inclusive = true; }   // while (c <= b)
            case IFLE, IF_ICMPLE -> { direction = -1; inclusive = false; } // while (c > b)
            case IFLT, IF_ICMPLT -> { direction = -1; inclusive = true; }  // while (c >= b)
            default -> { return null; }
        }

        AbstractInsnNode bound = op >= IF_ICMPEQ ? previous(test) : null;
        AbstractInsnNode head = previous(bound == null ? test : bound);
        if (!(head instanceof VarInsnNode load) || head.getOpcode() != ILOAD) return null;
        if (!matchesBits(locals[load.var], left)) return null;

        int boundSlot = -1;
        if (bound instanceof VarInsnNode v && bound.getOpcode() == ILOAD) {
            if (!matchesBits(locals[v.var], right)) return null;
            boundSlot = v.var;
        } else if (bound != null && intConst(bound) == null) {
            return null;
        }

        var updates = new ArrayList<Update>();
        var modified = new HashSet<Integer>();
        var usedVars = new HashSet<Integer>();
        int step = 0;
        AbstractInsnNode body = next(test);
        while (body != null && body.getOpcode() != GOTO) {
            Update u;
            if (body instanceof IincInsnNode inc) {
                u = new Update(inc.var, ctx.mkBV(inc.incr, 32), inc.incr, -1);
                body = next(body);
            } else {
                // Match: ILOAD v; (CONST | ILOAD k); (IADD | ISUB); ISTORE v
                AbstractInsnNode n1 = body;
                AbstractInsnNode n2 = next(n1);
                AbstractInsnNode n3 = n2 == null ? null : next(n2);
                AbstractInsnNode n4 = n3 == null ? null : next(n3);
                if (!(n1 instanceof VarInsnNode ld) || ld.getOpcode() != ILOAD
                        || n2 == null || n3 == null
                        || (n3.getOpcode() != IADD && n3.getOpcode() != ISUB)
                        || !(n4 instanceof VarInsnNode st) || st.getOpcode() != ISTORE
                        || st.var != ld.var) {
                    return null;
                }
                boolean sub = n3.getOpcode() == ISUB;
                Integer c = intConst(n2);
                if (c != null) {
                    int k = sub ? -c : c;
                    if (sub && c == Integer.MIN_VALUE) return null;
                    u = new Update(ld.var, ctx.mkBV(k, 32), k, -1);
                } else if (n2 instanceof VarInsnNode dv && n2.getOpcode() == ILOAD
                        && locals[dv.var] instanceof SymbolicExecutor.Val.Bits b
                        && b.expr().getSortSize() == 32) {
                    BitVecExpr delta = sub ? ctx.mkBVNeg(b.expr()) : b.expr();
                    u = new Update(ld.var, delta, 0, dv.var);
                } else {
                    return null;
                }
                body = next(n4);
            }
            if (u.var == boundSlot || !(locals[u.var] instanceof SymbolicExecutor.Val.Bits lb)
                    || lb.expr().getSortSize() != 32) {
                return null;
            }
            if (u.var == load.var) {
                if (step != 0 || u.readVar >= 0 || Integer.signum(u.constStep) != direction) return null;
                step = u.constStep;
            }
            modified.add(u.var);
            if (u.readVar >= 0) usedVars.add(u.readVar);
            updates.add(u);
        }

        if (step == 0 || !(body instanceof JumpInsnNode back) || body.getOpcode() != GOTO
                || next(back.label) != head || next(back) != next(test.label)) {
            return null;
        }
        // Reject if any accumulator's delta depends on a variable modified inside the loop.
        for (int v : usedVars) {
            if (modified.contains(v)) return null;
        }

        // Last addition can reach at most bound + (|step| - 1) for strict, or bound + |step| for inclusive.
        int absStep = Math.abs(step);
        int extra = inclusive ? absStep : absStep - 1;
        if (extra > 0) {
            BoolExpr risk = step > 0
                    ? ctx.mkBVSGT(right, ctx.mkBV(Integer.MAX_VALUE - extra, 32))
                    : ctx.mkBVSLT(right, ctx.mkBV(Integer.MIN_VALUE + extra, 32));
            if (feasible.test(ctx.mkAnd(pc, ctx.mkNot(exit), risk))) return null;
        }

        BitVecExpr dist = step > 0 ? ctx.mkBVSub(right, left) : ctx.mkBVSub(left, right);
        BitVecExpr one = ctx.mkBV(1, 32);
        BitVecExpr count;
        if (inclusive) {
            count = absStep == 1 ? ctx.mkBVAdd(dist, one)
                    : ctx.mkBVAdd(ctx.mkBVUDiv(dist, ctx.mkBV(absStep, 32)), one);
        } else {
            count = absStep == 1 ? dist
                    : ctx.mkBVAdd(ctx.mkBVUDiv(ctx.mkBVSub(dist, one), ctx.mkBV(absStep, 32)), one);
        }
        var norm = ctx.mkParams();
        norm.add("som", true);
        norm.add("flat", true);
        BitVecExpr c = (BitVecExpr) count.simplify(norm);
        BitVecExpr zero = ctx.mkBV(0, 32);
        BitVecExpr n = (BitVecExpr) ctx.mkITE(exit, zero, c).simplify(norm);
        for (Update u : updates) {
            BitVecExpr cur = ((SymbolicExecutor.Val.Bits) locals[u.var]).expr();
            BitVecExpr delta = (BitVecExpr) ctx.mkBVMul(c, u.delta).simplify(norm);
            BitVecExpr nextVal = (BitVecExpr) ctx.mkBVAdd(cur, ctx.mkITE(exit, zero, delta)).simplify(norm);
            locals[u.var] = new SymbolicExecutor.Val.Bits(nextVal);
        }
        return n;
    }

    private static boolean matchesBits(SymbolicExecutor.Val val, BitVecExpr expected) {
        return val instanceof SymbolicExecutor.Val.Bits b && b.expr().equals(expected);
    }

    private static Integer intConst(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op >= ICONST_M1 && op <= ICONST_5) return op - ICONST_0;
        if (op == BIPUSH || op == SIPUSH) return ((IntInsnNode) insn).operand;
        if (op == LDC && ((LdcInsnNode) insn).cst instanceof Integer n) return n;
        return null;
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
