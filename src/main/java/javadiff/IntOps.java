package javadiff;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;

import static org.objectweb.asm.Opcodes.*;

/** JVM int operations. Shift distances use only the low five bits. */
final class IntOps {
    static BitVecExpr binary(Context ctx, int op, BitVecExpr a, BitVecExpr b) {
        if (op == ISHL || op == ISHR || op == IUSHR) b = ctx.mkBVAND(b, ctx.mkBV(31, 32));
        return switch (op) {
            case IADD -> ctx.mkBVAdd(a, b);
            case ISUB -> ctx.mkBVSub(a, b);
            case IMUL -> ctx.mkBVMul(a, b);
            case IDIV -> ctx.mkBVSDiv(a, b);
            case IREM -> ctx.mkBVSRem(a, b);
            case IAND -> ctx.mkBVAND(a, b);
            case IOR -> ctx.mkBVOR(a, b);
            case IXOR -> ctx.mkBVXOR(a, b);
            case ISHL -> ctx.mkBVSHL(a, b);
            case ISHR -> ctx.mkBVASHR(a, b);
            case IUSHR -> ctx.mkBVLSHR(a, b);
            default -> throw new AssertionError(op);
        };
    }

    static BoolExpr compare(Context ctx, int op, BitVecExpr a, BitVecExpr b) {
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
}
