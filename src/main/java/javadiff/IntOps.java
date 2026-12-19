package javadiff;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;

import static org.objectweb.asm.Opcodes.*;

/** JVM 32-bit int, 64-bit long, narrowing casts, and built-in pure JDK bit-vector operations. */
final class IntOps {
    static BitVecExpr binary(Context ctx, int op, BitVecExpr a, BitVecExpr b) {
        return switch (op) {
            case IADD, LADD -> ctx.mkBVAdd(a, b);
            case ISUB, LSUB -> ctx.mkBVSub(a, b);
            case IMUL, LMUL -> ctx.mkBVMul(a, b);
            case IDIV, LDIV -> ctx.mkBVSDiv(a, b);
            case IREM, LREM -> ctx.mkBVSRem(a, b);
            case IAND, LAND -> ctx.mkBVAND(a, b);
            case IOR, LOR -> ctx.mkBVOR(a, b);
            case IXOR, LXOR -> ctx.mkBVXOR(a, b);
            case ISHL -> ctx.mkBVSHL(a, ctx.mkBVAND(b, ctx.mkBV(31, 32)));
            case ISHR -> ctx.mkBVASHR(a, ctx.mkBVAND(b, ctx.mkBV(31, 32)));
            case IUSHR -> ctx.mkBVLSHR(a, ctx.mkBVAND(b, ctx.mkBV(31, 32)));
            case LSHL -> ctx.mkBVSHL(a, ctx.mkZeroExt(32, ctx.mkBVAND(b, ctx.mkBV(63, 32))));
            case LSHR -> ctx.mkBVASHR(a, ctx.mkZeroExt(32, ctx.mkBVAND(b, ctx.mkBV(63, 32))));
            case LUSHR -> ctx.mkBVLSHR(a, ctx.mkZeroExt(32, ctx.mkBVAND(b, ctx.mkBV(63, 32))));
            default -> throw new AssertionError(op);
        };
    }

    static BitVecExpr unary(Context ctx, int op, BitVecExpr v) {
        return switch (op) {
            case INEG, LNEG -> ctx.mkBVNeg(v);
            case I2L -> ctx.mkSignExt(32, v);
            case L2I -> ctx.mkExtract(31, 0, v);
            case I2B -> ctx.mkSignExt(24, ctx.mkExtract(7, 0, v));
            case I2S -> ctx.mkSignExt(16, ctx.mkExtract(15, 0, v));
            case I2C -> ctx.mkZeroExt(16, ctx.mkExtract(15, 0, v));
            default -> throw new AssertionError(op);
        };
    }

    static BitVecExpr lcmp(Context ctx, BitVecExpr a, BitVecExpr b) {
        return (BitVecExpr) ctx.mkITE(ctx.mkBVSLT(a, b), ctx.mkBV(-1, 32),
                ctx.mkITE(ctx.mkBVSGT(a, b), ctx.mkBV(1, 32), ctx.mkBV(0, 32)));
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

    /** Built-in exact bit-vector models for pure JDK static integer/long methods. */
    static BitVecExpr builtin(Context ctx, String owner, String name, String desc, BitVecExpr[] args) {
        if (owner.equals("java/lang/Math")) {
            return switch (name + desc) {
                case "min(II)I", "min(JJ)J" ->
                        (BitVecExpr) ctx.mkITE(ctx.mkBVSLT(args[0], args[1]), args[0], args[1]);
                case "max(II)I", "max(JJ)J" ->
                        (BitVecExpr) ctx.mkITE(ctx.mkBVSGT(args[0], args[1]), args[0], args[1]);
                case "abs(I)I" ->
                        (BitVecExpr) ctx.mkITE(ctx.mkBVSLT(args[0], ctx.mkBV(0, 32)), ctx.mkBVNeg(args[0]), args[0]);
                case "abs(J)J" ->
                        (BitVecExpr) ctx.mkITE(ctx.mkBVSLT(args[0], ctx.mkBV(0L, 64)), ctx.mkBVNeg(args[0]), args[0]);
                default -> null;
            };
        }
        if (owner.equals("java/lang/Integer")) {
            return switch (name + desc) {
                case "compare(II)I" -> signedCompare(ctx, args[0], args[1]);
                case "compareUnsigned(II)I" -> unsignedCompare(ctx, args[0], args[1]);
                case "signum(I)I" -> signedCompare(ctx, args[0], ctx.mkBV(0, 32));
                case "bitCount(I)I" -> bitCount32(ctx, args[0]);
                case "numberOfLeadingZeros(I)I" -> clz32(ctx, args[0]);
                case "numberOfTrailingZeros(I)I" -> ctz32(ctx, args[0]);
                default -> null;
            };
        }
        if (owner.equals("java/lang/Long")) {
            return switch (name + desc) {
                case "compare(JJ)I" -> signedCompare(ctx, args[0], args[1]);
                case "compareUnsigned(JJ)I" -> unsignedCompare(ctx, args[0], args[1]);
                case "signum(J)I" -> signedCompare(ctx, args[0], ctx.mkBV(0L, 64));
                default -> null;
            };
        }
        return null;
    }

    private static BitVecExpr signedCompare(Context ctx, BitVecExpr a, BitVecExpr b) {
        return (BitVecExpr) ctx.mkITE(ctx.mkBVSLT(a, b), ctx.mkBV(-1, 32),
                ctx.mkITE(ctx.mkBVSGT(a, b), ctx.mkBV(1, 32), ctx.mkBV(0, 32)));
    }

    private static BitVecExpr unsignedCompare(Context ctx, BitVecExpr a, BitVecExpr b) {
        return (BitVecExpr) ctx.mkITE(ctx.mkBVULT(a, b), ctx.mkBV(-1, 32),
                ctx.mkITE(ctx.mkBVUGT(a, b), ctx.mkBV(1, 32), ctx.mkBV(0, 32)));
    }

    private static BitVecExpr bitCount32(Context ctx, BitVecExpr i) {
        i = ctx.mkBVSub(i, ctx.mkBVAND(ctx.mkBVLSHR(i, ctx.mkBV(1, 32)), ctx.mkBV(0x55555555, 32)));
        i = ctx.mkBVAdd(ctx.mkBVAND(i, ctx.mkBV(0x33333333, 32)),
                ctx.mkBVAND(ctx.mkBVLSHR(i, ctx.mkBV(2, 32)), ctx.mkBV(0x33333333, 32)));
        i = ctx.mkBVAND(ctx.mkBVAdd(i, ctx.mkBVLSHR(i, ctx.mkBV(4, 32))), ctx.mkBV(0x0f0f0f0f, 32));
        i = ctx.mkBVAdd(i, ctx.mkBVLSHR(i, ctx.mkBV(8, 32)));
        i = ctx.mkBVAdd(i, ctx.mkBVLSHR(i, ctx.mkBV(16, 32)));
        return ctx.mkBVAND(i, ctx.mkBV(0x3f, 32));
    }

    private static BitVecExpr clz32(Context ctx, BitVecExpr x) {
        BitVecExpr zero = ctx.mkBV(0, 32);
        BitVecExpr n = ctx.mkBV(31, 32);
        BitVecExpr v = x;
        for (int shift : new int[]{16, 8, 4, 2}) {
            BitVecExpr hi = ctx.mkBVLSHR(v, ctx.mkBV(shift, 32));
            BoolExpr nz = ctx.mkNot(ctx.mkEq(hi, zero));
            n = (BitVecExpr) ctx.mkITE(nz, ctx.mkBVSub(n, ctx.mkBV(shift, 32)), n);
            v = (BitVecExpr) ctx.mkITE(nz, hi, v);
        }
        n = ctx.mkBVSub(n, ctx.mkBVLSHR(v, ctx.mkBV(1, 32)));
        return (BitVecExpr) ctx.mkITE(ctx.mkEq(x, zero), ctx.mkBV(32, 32), n);
    }

    private static BitVecExpr ctz32(Context ctx, BitVecExpr x) {
        BitVecExpr zero = ctx.mkBV(0, 32);
        BitVecExpr lowest = ctx.mkBVAND(x, ctx.mkBVNeg(x));
        return (BitVecExpr) ctx.mkITE(ctx.mkEq(x, zero), ctx.mkBV(32, 32),
                ctx.mkBVSub(ctx.mkBV(31, 32), clz32(ctx, lowest)));
    }
}
