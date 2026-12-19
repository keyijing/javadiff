package javadiff;

import com.microsoft.z3.*;
import javadiff.Result.Stats;
import javadiff.Result.Witness;
import javadiff.SymbolicExecutor.Arr;
import javadiff.SymbolicExecutor.ReturnPath;
import javadiff.SymbolicExecutor.Val;

import java.lang.reflect.Array;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static javadiff.Result.Status.*;

final class Analysis {
    @FunctionalInterface
    interface Check {
        Status solve(Solver solver, BoolExpr query);
    }

    @FunctionalInterface
    interface Replayer {
        Object[] run(Spec spec, ValueType.Signature sig, Object[] input, int timeoutMs) throws Exception;
    }

    private static volatile boolean z3Loaded;

    private final Spec spec;
    private final Stats stats = new Stats();
    private final long start = System.nanoTime();
    private final int maxPaths;
    private final Check check;
    private final Replayer replayer;

    Analysis(Spec spec) {
        this(spec, 4096, Solver::check, Replay::run);
    }

    Analysis(Spec spec, int maxPaths, Check check, Replayer replayer) {
        this.spec = spec;
        this.maxPaths = maxPaths;
        this.check = check;
        this.replayer = replayer;
    }

    @SuppressWarnings("unchecked")
    Result run() {
        var oldPaths = new ArrayList<ReturnPath>();
        var newPaths = new ArrayList<ReturnPath>();
        Spec reportedSpec = spec;
        try {
            List<Path> oldEntries = Target.parseClasspath(spec.oldClasses());
            List<Path> newEntries = Target.parseClasspath(spec.newClasses());
            Target oldTarget = Target.load(spec.oldClasses(), spec.oldMethod(), spec.signature(), spec.arity());
            Target newTarget = Target.load(spec.newClasses(), spec.newMethod(), spec.signature(), spec.arity());
            if (!oldTarget.types().equals(newTarget.types())) {
                throw new IllegalArgumentException("method signatures differ: "
                        + oldTarget.types().descriptor() + " vs " + newTarget.types().descriptor());
            }
            if (oldTarget.signature().equals(newTarget.signature()) && Target.sameClasspath(oldEntries, newEntries)) {
                throw new IllegalArgumentException("choose two different methods or class directories");
            }

            ValueType.Signature sig = oldTarget.types();
            List<Domain> doms = resolveDomains(sig);
            reportedSpec = spec.resolved(sig, doms);
            remainingMs();

            try (Context ctx = context()) {
                Solver solver = ctx.mkSolver();
                List<ValueType> paramTypes = sig.params();
                var inputs = new Val[paramTypes.size()];
                var initialHeap = new LinkedHashMap<Integer, Arr>();
                int allocId = 0;

                for (int i = 0; i < paramTypes.size(); i++) {
                    ValueType pt = paramTypes.get(i);
                    Domain dom = doms.get(i);
                    if (!pt.isArray()) {
                        BitVecExpr x = ctx.mkBVConst("x" + i, pt.bits);
                        inputs[i] = new Val.Bits(x);
                        if (!dom.isFull(pt) || (pt != ValueType.INT && pt != ValueType.LONG)) {
                            solver.add(bvInRange(ctx, x, dom, pt.bits, false));
                        }
                    } else {
                        int id = allocId++;
                        BitVecSort idxSort = ctx.mkBitVecSort(32);
                        BitVecSort elemSort = ctx.mkBitVecSort(pt.bits);
                        ArrayExpr<BitVecSort, BitVecSort> arr = ctx.mkArrayConst("a" + i, idxSort, elemSort);
                        BitVecExpr len = ctx.mkBVConst("len" + i, 32);
                        solver.add(ctx.mkBVSGE(len, ctx.mkBV(0, 32)),
                                ctx.mkBVSLE(len, ctx.mkBV(spec.maxArrayLen(), 32)));
                        boolean needElemBounds = !dom.isFull(pt) || pt == ValueType.BOOLEAN_ARRAY;
                        if (needElemBounds) {
                            boolean unsigned = pt.isUnsignedElem() || pt == ValueType.BOOLEAN_ARRAY;
                            for (int k = 0; k < spec.maxArrayLen(); k++) {
                                BitVecExpr kExpr = ctx.mkBV(k, 32);
                                BitVecExpr elem = (BitVecExpr) ctx.mkSelect(arr, kExpr);
                                solver.add(ctx.mkImplies(ctx.mkBVSLT(kExpr, len),
                                        bvInRange(ctx, elem, dom, pt.bits, unsigned)));
                            }
                        }
                        initialHeap.put(id, new Arr(pt, arr, len));
                        inputs[i] = new Val.Ref(id);
                    }
                }

                var executor = new SymbolicExecutor(ctx, q -> satisfiable(ctx, solver, q), this::remainingMs,
                        stats, maxPaths, spec.maxUnroll(), allocId);
                ReturnPath a = executor.explore(oldTarget, inputs, initialHeap, oldPaths);
                ReturnPath b = executor.explore(newTarget, inputs, initialHeap, newPaths);
                String limit = executor.limitReason();

                BoolExpr covered = (BoolExpr) ctx.mkAnd(a.condition(), b.condition()).simplify();
                BoolExpr differs = buildDiffExpr(ctx, executor, sig, inputs, a, b);
                stats.pairs = oldPaths.size() * newPaths.size();

                var witnesses = new ArrayList<Witness>();
                var blocks = new ArrayList<BoolExpr>();
                for (int w = 0; w < spec.maxWitnesses(); w++) {
                    BoolExpr query = blocks.isEmpty()
                            ? ctx.mkAnd(covered, differs)
                            : ctx.mkAnd(covered, differs, ctx.mkAnd(blocks.toArray(BoolExpr[]::new)));
                    stats.diffQueries++;
                    if (!satisfiable(ctx, solver, query)) break;
                    stats.candidates++;
                    Model model = solver.getModel();
                    Object[] concreteInput = extractInputs(ctx, model, paramTypes, inputs, initialHeap, doms);
                    Witness witness = confirm(ctx, reportedSpec, sig, inputs, concreteInput, model, executor, a, b, newTarget.javaCall());
                    stats.confirmed++;
                    witnesses.add(witness);
                    if (w + 1 < spec.maxWitnesses()) {
                        blocks.add(blockModel(ctx, paramTypes, inputs, initialHeap, concreteInput));
                    }
                }
                if (!witnesses.isEmpty()) {
                    return new Result(DIFFERENT, reportedSpec, stats, limit,
                            witnesses.get(0), List.copyOf(witnesses), Regression.filename(reportedSpec));
                }
                if (limit != null) throw new Incomplete(limit);
                if (satisfiable(ctx, solver, ctx.mkNot(covered))) {
                    throw new Incomplete("some inputs are not covered by both return summaries");
                }
                return new Result(EQUIVALENT_IN_DOMAIN, reportedSpec, stats, null, null, null, null);
            }
        } catch (Incomplete e) {
            return new Result(UNKNOWN, reportedSpec, stats, e.getMessage(), null, null, null);
        } catch (Exception | LinkageError e) {
            return new Result(ERROR, reportedSpec, stats, e.toString(), null, null, null);
        } finally {
            stats.oldPaths = oldPaths.size();
            stats.newPaths = newPaths.size();
            stats.elapsedMs = elapsedMs();
        }
    }

    private List<Domain> resolveDomains(ValueType.Signature sig) {
        Long gMin = spec.hasExplicitMin() ? spec.min() : null;
        Long gMax = spec.hasExplicitMax() ? spec.max() : null;
        if (spec.domains() == null && (gMin != null || gMax != null) && !sig.params().isEmpty()) {
            boolean singleType = sig.params().stream().distinct().count() == 1;
            if (singleType) {
                ValueType pt = sig.params().get(0);
                if (gMin != null && (gMin < pt.min || gMin > pt.max)) {
                    throw new IllegalArgumentException("--min out of range for " + pt.javaName);
                }
                if (gMax != null && (gMax < pt.min || gMax > pt.max)) {
                    throw new IllegalArgumentException("--max out of range for " + pt.javaName);
                }
            }
        }
        return Domain.resolve(sig, gMin, gMax, spec.domains());
    }

    private static BoolExpr bvInRange(Context ctx, BitVecExpr expr, Domain dom, int bits, boolean unsigned) {
        BitVecExpr lo = ctx.mkBV(dom.min(), bits);
        BitVecExpr hi = ctx.mkBV(dom.max(), bits);
        return unsigned
                ? ctx.mkAnd(ctx.mkBVUGE(expr, lo), ctx.mkBVULE(expr, hi))
                : ctx.mkAnd(ctx.mkBVSGE(expr, lo), ctx.mkBVSLE(expr, hi));
    }

    private static BoolExpr buildDiffExpr(Context ctx, SymbolicExecutor executor, ValueType.Signature sig,
                                          Val[] inputs, ReturnPath a, ReturnPath b) {
        var disjuncts = new ArrayList<BoolExpr>();
        ValueType retType = sig.ret();
        BitVecExpr diffIdx = null;

        if (retType != null) {
            if (!retType.isArray()) {
                BitVecExpr av = ((Val.Bits) a.value()).expr();
                BitVecExpr bv = ((Val.Bits) b.value()).expr();
                if (!av.equals(bv)) {
                    disjuncts.add(ctx.mkNot(ctx.mkEq(av, bv)));
                }
            } else {
                BoolExpr aNull = valIsNull(ctx, a.value());
                BoolExpr bNull = valIsNull(ctx, b.value());
                if (aNull.isTrue() && bNull.isTrue()) {
                    // both return null
                } else if (aNull.isTrue() || bNull.isTrue()) {
                    disjuncts.add(ctx.mkNot(ctx.mkEq(aNull, bNull)));
                } else {
                    Arr aArr = executor.resolveArr(a.value(), a.heap());
                    Arr bArr = executor.resolveArr(b.value(), b.heap());
                    diffIdx = ctx.mkBVConst("diff_idx", 32);
                    BoolExpr elemDiff = ctx.mkAnd(
                            ctx.mkBVSGE(diffIdx, ctx.mkBV(0, 32)),
                            ctx.mkBVSLT(diffIdx, aArr.len()),
                            ctx.mkNot(ctx.mkEq(ctx.mkSelect(aArr.elems(), diffIdx), ctx.mkSelect(bArr.elems(), diffIdx))));
                    BoolExpr nonNullDiff = ctx.mkOr(ctx.mkNot(ctx.mkEq(aArr.len(), bArr.len())), elemDiff);
                    disjuncts.add(ctx.mkOr(ctx.mkNot(ctx.mkEq(aNull, bNull)), ctx.mkAnd(ctx.mkNot(aNull), nonNullDiff)));
                }
            }
        }

        // Check in-place mutations to input array parameters.
        List<ValueType> paramTypes = sig.params();
        for (int i = 0; i < paramTypes.size(); i++) {
            if (!paramTypes.get(i).isArray()) continue;
            int id = ((Val.Ref) inputs[i]).id();
            Arr aArr = a.heap().get(id);
            Arr bArr = b.heap().get(id);
            if (aArr.elems().equals(bArr.elems())) continue;
            if (diffIdx == null) diffIdx = ctx.mkBVConst("diff_idx", 32);
            disjuncts.add(ctx.mkAnd(
                    ctx.mkBVSGE(diffIdx, ctx.mkBV(0, 32)),
                    ctx.mkBVSLT(diffIdx, aArr.len()),
                    ctx.mkNot(ctx.mkEq(ctx.mkSelect(aArr.elems(), diffIdx), ctx.mkSelect(bArr.elems(), diffIdx)))));
        }

        BoolExpr differs = switch (disjuncts.size()) {
            case 0 -> ctx.mkFalse();
            case 1 -> disjuncts.get(0);
            default -> ctx.mkOr(disjuncts.toArray(BoolExpr[]::new));
        };
        Params simplify = ctx.mkParams();
        simplify.add("bv_ite2id", true);
        simplify.add("ite_extra_rules", true);
        simplify.add("som", true);
        return (BoolExpr) differs.simplify(simplify);
    }

    private static BoolExpr valIsNull(Context ctx, Val v) {
        if (v == Val.Null.INSTANCE) return ctx.mkTrue();
        if (v instanceof Val.Ref) return ctx.mkFalse();
        if (v instanceof Val.RefChoice c) {
            return (BoolExpr) ctx.mkITE(c.guard(), valIsNull(ctx, c.yes()), valIsNull(ctx, c.no())).simplify();
        }
        throw new Incomplete("expected array return value");
    }

    private Object[] extractInputs(Context ctx, Model model, List<ValueType> paramTypes, Val[] inputs,
                                   Map<Integer, Arr> initialHeap, List<Domain> doms) {
        var result = new Object[paramTypes.size()];
        for (int i = 0; i < paramTypes.size(); i++) {
            ValueType pt = paramTypes.get(i);
            Domain dom = doms.get(i);
            if (!pt.isArray()) {
                long v = evalBits(model, ((Val.Bits) inputs[i]).expr(), pt);
                if (!dom.contains(v)) throw new Incomplete("model outside input domain");
                result[i] = pt.fromBits(v);
            } else {
                Arr arr = initialHeap.get(((Val.Ref) inputs[i]).id());
                int len = (int) evalRaw(model, arr.len());
                if (len < 0 || len > spec.maxArrayLen()) throw new Incomplete("array length outside domain");
                Object concrete = Array.newInstance(pt.element.javaClass, len);
                for (int k = 0; k < len; k++) {
                    long ev = evalArrayElem(ctx, model, arr, k);
                    if (!dom.contains(ev)) throw new Incomplete("array element outside input domain");
                    Array.set(concrete, k, pt.element.fromBits(ev));
                }
                result[i] = concrete;
            }
        }
        return result;
    }

    private static long evalArrayElem(Context ctx, Model model, Arr arr, int index) {
        BitVecExpr elem = (BitVecExpr) ctx.mkSelect(arr.elems(), ctx.mkBV(index, 32));
        return evalBits(model, elem, arr.type().element);
    }

    private static BoolExpr blockModel(Context ctx, List<ValueType> paramTypes, Val[] inputs,
                                       Map<Integer, Arr> initialHeap, Object[] concrete) {
        var eqs = new ArrayList<BoolExpr>();
        for (int i = 0; i < paramTypes.size(); i++) {
            ValueType pt = paramTypes.get(i);
            if (!pt.isArray()) {
                long v = toLong(pt, concrete[i]);
                eqs.add(ctx.mkEq(((Val.Bits) inputs[i]).expr(), ctx.mkBV(v, pt.bits)));
            } else {
                Arr arr = initialHeap.get(((Val.Ref) inputs[i]).id());
                int len = Array.getLength(concrete[i]);
                eqs.add(ctx.mkEq(arr.len(), ctx.mkBV(len, 32)));
                for (int k = 0; k < len; k++) {
                    long ev = toLong(pt.element, Array.get(concrete[i], k));
                    eqs.add(ctx.mkEq(ctx.mkSelect(arr.elems(), ctx.mkBV(k, 32)), ctx.mkBV(ev, pt.bits)));
                }
            }
        }
        return eqs.isEmpty() ? ctx.mkFalse() : ctx.mkNot(ctx.mkAnd(eqs.toArray(BoolExpr[]::new)));
    }

    private static long toLong(ValueType type, Object value) {
        return switch (type) {
            case INT -> (int) value;
            case LONG -> (long) value;
            case BOOLEAN -> ((boolean) value) ? 1L : 0L;
            case BYTE -> (byte) value;
            case SHORT -> (short) value;
            case CHAR -> (char) value;
            default -> throw new AssertionError(type);
        };
    }

    private Witness confirm(Context ctx, Spec resolvedSpec, ValueType.Signature sig, Val[] inputs, Object[] input,
                            Model model, SymbolicExecutor executor, ReturnPath a, ReturnPath b, String newCall) {
        ValueType ret = sig.ret();
        Object oldPred = ret == null ? null : evalReturn(ctx, model, executor, ret, a);
        Object newPred = ret == null ? null : evalReturn(ctx, model, executor, ret, b);
        Object[] actual;
        int timeout = remainingMs();
        try {
            actual = replayer.run(resolvedSpec, sig, input, timeout);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new Incomplete("replay failed for " + formatInputs(sig.params(), input) + ": " + e);
        }
        remainingMs();
        List<ValueType> paramTypes = sig.params();
        int arrayCount = (int) paramTypes.stream().filter(ValueType::isArray).count();
        int expectedLen = 2 + 2 * arrayCount;
        if (actual == null || actual.length != expectedLen) {
            throw new Incomplete("replay mismatch for " + formatInputs(paramTypes, input) + ": invalid replay result");
        }
        boolean retDiffers = false;
        if (ret != null) {
            if (!ret.valuesEqual(actual[0], oldPred) || !ret.valuesEqual(actual[1], newPred)) {
                throw new Incomplete("replay mismatch for " + formatInputs(paramTypes, input)
                        + ": predicted [" + ret.format(oldPred) + ", " + ret.format(newPred)
                        + "], JVM [" + ret.format(actual[0]) + ", " + ret.format(actual[1]) + "]");
            }
            retDiffers = !ret.valuesEqual(actual[0], actual[1]);
        }
        var arrayDiffs = new ArrayList<Result.ArrayDiff>();
        int slot = 2;
        for (int i = 0; i < paramTypes.size(); i++) {
            ValueType pt = paramTypes.get(i);
            if (!pt.isArray()) continue;
            int id = ((Val.Ref) inputs[i]).id();
            Object oldArrPred = evalHeapArr(ctx, model, a.heap().get(id));
            Object newArrPred = evalHeapArr(ctx, model, b.heap().get(id));
            Object oldArrAct = actual[slot++];
            Object newArrAct = actual[slot++];
            if (!pt.valuesEqual(oldArrAct, oldArrPred) || !pt.valuesEqual(newArrAct, newArrPred)) {
                throw new Incomplete("replay mismatch on arg[" + i + "] for " + formatInputs(paramTypes, input)
                        + ": predicted [" + pt.format(oldArrPred) + ", " + pt.format(newArrPred)
                        + "], JVM [" + pt.format(oldArrAct) + ", " + pt.format(newArrAct) + "]");
            }
            if (!pt.valuesEqual(oldArrAct, newArrAct)) {
                arrayDiffs.add(new Result.ArrayDiff(i, pt.format(oldArrAct), pt.format(newArrAct)));
            }
        }
        if (!retDiffers && arrayDiffs.isEmpty()) {
            throw new Incomplete("replay mismatch for " + formatInputs(paramTypes, input)
                    + ": neither return value nor input arrays differed");
        }
        String oldStr = ret == null ? "void" : ret.format(actual[0]);
        String newStr = ret == null ? "void" : ret.format(actual[1]);
        return new Witness(formatInputs(paramTypes, input), oldStr, newStr,
                arrayDiffs.isEmpty() ? null : List.copyOf(arrayDiffs),
                a.trace().render(model), b.trace().render(model), newCall);
    }

    private static Object evalReturn(Context ctx, Model model, SymbolicExecutor executor, ValueType ret, ReturnPath path) {
        if (!ret.isArray()) {
            long v = evalBits(model, ((Val.Bits) path.value()).expr(), ret);
            return ret.fromBits(v);
        }
        if (model.eval(valIsNull(ctx, path.value()), true).isTrue()) return null;
        return evalHeapArr(ctx, model, executor.resolveArr(path.value(), path.heap()));
    }

    private static Object evalHeapArr(Context ctx, Model model, Arr arr) {
        int len = (int) evalRaw(model, arr.len());
        if (len < 0 || len > 100_000) throw new Incomplete("array length exceeds replay limit: " + len);
        Object out = Array.newInstance(arr.type().element.javaClass, len);
        for (int k = 0; k < len; k++) {
            Array.set(out, k, arr.type().element.fromBits(evalArrayElem(ctx, model, arr, k)));
        }
        return out;
    }

    private static List<String> formatInputs(List<ValueType> types, Object[] values) {
        var list = new ArrayList<String>(types.size());
        for (int i = 0; i < types.size(); i++) list.add(types.get(i).format(values[i]));
        return List.copyOf(list);
    }

    private static long evalRaw(Model model, BitVecExpr expr) {
        return ((BitVecNum) model.eval(expr, true)).getBigInteger().longValue();
    }

    private static long evalBits(Model model, BitVecExpr expr, ValueType type) {
        long raw = evalRaw(model, expr);
        return switch (type) {
            case INT -> (int) raw;
            case LONG -> raw;
            case BOOLEAN -> raw & 1L;
            case BYTE -> (byte) raw;
            case SHORT -> (short) raw;
            case CHAR -> raw & 0xFFFFL;
            default -> throw new AssertionError(type);
        };
    }

    private static Context context() throws java.net.URISyntaxException {
        if (!z3Loaded) {
            synchronized (Analysis.class) {
                if (!z3Loaded) {
                    Path jar = Path.of(Analysis.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                    Path dir = Path.of(System.getProperty("javadiff.nativeDir", jar.getParent().toString()));
                    System.setProperty("z3.skipLibraryLoad", "true");
                    for (String name : new String[]{"z3", "z3java"}) {
                        String file = System.mapLibraryName(name);
                        System.load(dir.resolve(file.startsWith("lib") ? file : "lib" + file).toString());
                    }
                    z3Loaded = true;
                }
            }
        }
        return new Context();
    }

    // The domain stays asserted. Each call adds only a temporary path or path-pair assumption.
    private boolean satisfiable(Context ctx, Solver solver, BoolExpr query) {
        Params params = ctx.mkParams();
        params.add("timeout", remainingMs());
        solver.setParameters(params);
        stats.solverCalls++;
        Status status = check.solve(solver, query);
        remainingMs();
        return switch (status) {
            case SATISFIABLE -> true;
            case UNSATISFIABLE -> false;
            case UNKNOWN -> throw new Incomplete("solver UNKNOWN: " + solver.getReasonUnknown());
        };
    }

    private long elapsedMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private int remainingMs() {
        long left = spec.timeoutMs() - elapsedMs();
        if (left <= 0) throw new Incomplete("timeout: --timeout-ms " + spec.timeoutMs());
        return (int) left;
    }
}
