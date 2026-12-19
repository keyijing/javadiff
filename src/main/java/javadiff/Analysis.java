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
    enum ArrayMode { AUTO, ARRAY_THEORY, ARRAY_BLASTING }

    @FunctionalInterface
    interface Check {
        Status solve(Solver solver, BoolExpr query);
    }

    @FunctionalInterface
    interface Replayer {
        Object[] run(Spec spec, ValueType.Signature sig, Object[] input, int timeoutMs) throws Exception;
    }

    private static final class StageTimeout extends RuntimeException {}

    private static final int STAGE1_CAP_MS = 100;
    private static final long MAX_BLAST_TUPLES = 256;
    private static final Check DEFAULT_CHECK = Solver::check;

    private static volatile boolean z3Loaded;

    private final Spec spec;
    private final Stats stats = new Stats();
    private final long start = System.nanoTime();
    private final long globalDeadlineNanos;
    private long phaseDeadlineNanos;
    private boolean stage1Active;
    private final int maxPaths;
    private final Check check;
    private final Replayer replayer;
    private final ArrayMode arrayMode;

    Analysis(Spec spec) {
        this(spec, 4096, DEFAULT_CHECK, Replay::run, ArrayMode.AUTO);
    }

    Analysis(Spec spec, ArrayMode arrayMode) {
        this(spec, 4096, DEFAULT_CHECK, Replay::run, arrayMode);
    }

    Analysis(Spec spec, int maxPaths, Check check, Replayer replayer) {
        this(spec, maxPaths, check, replayer, ArrayMode.AUTO);
    }

    Analysis(Spec spec, int maxPaths, Check check, Replayer replayer, ArrayMode arrayMode) {
        this.spec = spec;
        this.maxPaths = maxPaths;
        this.check = check;
        this.replayer = replayer;
        this.arrayMode = arrayMode;
        this.globalDeadlineNanos = start + TimeUnit.MILLISECONDS.toNanos(spec.timeoutMs());
        this.phaseDeadlineNanos = globalDeadlineNanos;
    }

    Result run() {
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

            int arrayCount = (int) sig.params().stream().filter(ValueType::isArray).count();
            boolean canBlast = arrayCount > 0 && countLengthTuples(arrayCount, spec.maxArrayLen()) <= MAX_BLAST_TUPLES;

            try (Context ctx = context()) {
                if (arrayCount == 0 || arrayMode == ArrayMode.ARRAY_THEORY
                        || (arrayMode == ArrayMode.AUTO && !canBlast)) {
                    return runArrayTheory(ctx, oldTarget, newTarget, sig, doms, reportedSpec);
                }
                if (arrayMode == ArrayMode.ARRAY_BLASTING) {
                    return runArrayBlasting(ctx, oldTarget, newTarget, sig, doms, reportedSpec);
                }
                // Two-stage AUTO mode: first try pure heuristic-free QF_ABV within a bounded slice;
                // if that slice expires (or hits solver UNKNOWN / path blowup), fall back to length-enumerated Array Blasting.
                long globalLeft = globalRemainingMs();
                long sliceMs = globalLeft < 40 ? Math.max(1L, globalLeft / 2)
                        : Math.min(STAGE1_CAP_MS, Math.max(1L, globalLeft / 4));
                stage1Active = true;
                phaseDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sliceMs);
                try {
                    return runArrayTheory(ctx, oldTarget, newTarget, sig, doms, reportedSpec);
                } catch (StageTimeout fallback) {
                    return fallbackToBlasting(ctx, oldTarget, newTarget, sig, doms, reportedSpec);
                } catch (Incomplete e) {
                    String msg = e.getMessage();
                    if (msg != null && (msg.contains("path limit") || msg.contains("instruction limit"))) {
                        return fallbackToBlasting(ctx, oldTarget, newTarget, sig, doms, reportedSpec);
                    }
                    throw e;
                } finally {
                    stage1Active = false;
                    phaseDeadlineNanos = globalDeadlineNanos;
                }
            }
        } catch (Incomplete e) {
            return new Result(UNKNOWN, reportedSpec, stats, e.getMessage(), null, null, null);
        } catch (Exception | LinkageError e) {
            return new Result(ERROR, reportedSpec, stats, e.toString(), null, null, null);
        } finally {
            stats.elapsedMs = elapsedMs();
        }
    }

    private Result fallbackToBlasting(Context ctx, Target oldTarget, Target newTarget,
                                      ValueType.Signature sig, List<Domain> doms, Spec reportedSpec) {
        stage1Active = false;
        phaseDeadlineNanos = globalDeadlineNanos;
        stats.oldPaths = 0;
        stats.newPaths = 0;
        stats.pairs = 0;
        return runArrayBlasting(ctx, oldTarget, newTarget, sig, doms, reportedSpec);
    }

    /** Stage 1: Pure, heuristic-free SMT array theory (QF_ABV) with symbolic lengths and a single diff query. */
    private Result runArrayTheory(Context ctx, Target oldTarget, Target newTarget,
                                  ValueType.Signature sig, List<Domain> doms, Spec reportedSpec) {
        var oldPaths = new ArrayList<ReturnPath>();
        var newPaths = new ArrayList<ReturnPath>();
        try {
            Solver solver = ctx.mkSolver();
            var domainAssertions = new ArrayList<BoolExpr>();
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
                        BoolExpr bound = bvInRange(ctx, x, dom, pt.bits, false);
                        solver.add(bound);
                        domainAssertions.add(bound);
                    }
                } else {
                    int id = allocId++;
                    BitVecSort idxSort = ctx.mkBitVecSort(32);
                    BitVecSort elemSort = ctx.mkBitVecSort(pt.bits);
                    ArrayExpr<BitVecSort, BitVecSort> arr = ctx.mkArrayConst("a" + i, idxSort, elemSort);
                    BitVecExpr len = ctx.mkBVConst("len" + i, 32);
                    BoolExpr lenLo = ctx.mkBVSGE(len, ctx.mkBV(0, 32));
                    BoolExpr lenHi = ctx.mkBVSLE(len, ctx.mkBV(spec.maxArrayLen(), 32));
                    solver.add(lenLo, lenHi);
                    domainAssertions.add(lenLo);
                    domainAssertions.add(lenHi);
                    boolean needElemBounds = !dom.isFull(pt) || pt == ValueType.BOOLEAN_ARRAY;
                    if (needElemBounds) {
                        boolean unsigned = pt.isUnsignedElem() || pt == ValueType.BOOLEAN_ARRAY;
                        for (int k = 0; k < spec.maxArrayLen(); k++) {
                            BitVecExpr kExpr = ctx.mkBV(k, 32);
                            BitVecExpr elem = (BitVecExpr) ctx.mkSelect(arr, kExpr);
                            BoolExpr elemBound = ctx.mkImplies(ctx.mkBVSLT(kExpr, len),
                                    bvInRange(ctx, elem, dom, pt.bits, unsigned));
                            solver.add(elemBound);
                            domainAssertions.add(elemBound);
                        }
                    }
                    initialHeap.put(id, new Arr.Symbolic(pt, arr, len));
                    inputs[i] = Val.Ptr.of(ctx, id);
                }
            }

            var executor = new SymbolicExecutor(ctx, q -> satisfiable(ctx, solver, q), this::remainingMs,
                    stats, maxPaths, spec.maxUnroll(), allocId, false);
            ReturnPath a = executor.explore(oldTarget, inputs, initialHeap, oldPaths);
            ReturnPath b = executor.explore(newTarget, inputs, initialHeap, newPaths);
            String limit = executor.limitReason();

            BoolExpr covered = (BoolExpr) ctx.mkAnd(a.condition(), b.condition()).simplify();
            BoolExpr differs = buildDiffExpr(ctx, executor, sig, inputs, a, b);
            stats.pairs = oldPaths.size() * newPaths.size();

            boolean pureBv = initialHeap.isEmpty() && !executor.usedSymbolicArray();
            boolean fullyCovered = covered.isTrue();
            boolean uncovered = false;
            if (pureBv && check == DEFAULT_CHECK && !fullyCovered && !differs.isFalse() && !covered.isFalse() && limit == null) {
                if (!satisfiable(ctx, solver, ctx.mkNot(covered))) {
                    fullyCovered = true;
                } else {
                    uncovered = true;
                }
            }

            var witnesses = new ArrayList<Witness>();
            if (pureBv && check == DEFAULT_CHECK) {
                Solver diffSolver = ctx.mkSolver();
                for (BoolExpr d : domainAssertions) diffSolver.add(d);
                diffSolver.add(fullyCovered ? differs : ctx.mkAnd(covered, differs));
                for (int w = 0; w < spec.maxWitnesses(); w++) {
                    stats.diffQueries++;
                    if (!satisfiableAdded(ctx, diffSolver)) break;
                    stats.candidates++;
                    Model model = diffSolver.getModel();
                    Object[] concreteInput = extractInputs(ctx, model, paramTypes, inputs, initialHeap, doms);
                    Witness witness = confirm(ctx, reportedSpec, sig, inputs, concreteInput, model, executor, a, b, newTarget.javaCall());
                    stats.confirmed++;
                    witnesses.add(witness);
                    if (w + 1 < spec.maxWitnesses()) {
                        diffSolver.add(blockModel(ctx, paramTypes, inputs, initialHeap, concreteInput));
                    }
                }
            } else {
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
            }
            if (!witnesses.isEmpty()) {
                return new Result(DIFFERENT, reportedSpec, stats, limit,
                        witnesses.get(0), List.copyOf(witnesses), Regression.filename(reportedSpec));
            }
            if (limit != null) throw new Incomplete(limit);
            if (!fullyCovered && (uncovered || satisfiable(ctx, solver, ctx.mkNot(covered)))) {
                throw new Incomplete("some inputs are not covered by both return summaries");
            }
            return new Result(EQUIVALENT_IN_DOMAIN, reportedSpec, stats, null, null, null, null);
        } finally {
            stats.oldPaths = oldPaths.size();
            stats.newPaths = newPaths.size();
        }
    }

    /** Stage 2: General multi-array length-tuple enumeration with scalarized QF_BV array blasting. */
    private Result runArrayBlasting(Context ctx, Target oldTarget, Target newTarget,
                                    ValueType.Signature sig, List<Domain> doms, Spec reportedSpec) {
        List<ValueType> paramTypes = sig.params();
        int arrayCount = (int) paramTypes.stream().filter(ValueType::isArray).count();
        List<int[]> tuples = enumerateLengthTuples(arrayCount, spec.maxArrayLen());
        var witnesses = new ArrayList<Witness>();
        String firstLimit = null;

        for (int[] lens : tuples) {
            if (witnesses.size() >= spec.maxWitnesses()) break;
            remainingMs();

            Solver solver = ctx.mkSolver();
            var domainAssertions = new ArrayList<BoolExpr>();
            var inputs = new Val[paramTypes.size()];
            var initialHeap = new LinkedHashMap<Integer, Arr>();
            int allocId = 0;
            int arrIdx = 0;

            for (int i = 0; i < paramTypes.size(); i++) {
                ValueType pt = paramTypes.get(i);
                Domain dom = doms.get(i);
                if (!pt.isArray()) {
                    BitVecExpr x = ctx.mkBVConst("x" + i, pt.bits);
                    inputs[i] = new Val.Bits(x);
                    if (!dom.isFull(pt) || (pt != ValueType.INT && pt != ValueType.LONG)) {
                        BoolExpr bound = bvInRange(ctx, x, dom, pt.bits, false);
                        solver.add(bound);
                        domainAssertions.add(bound);
                    }
                } else {
                    int id = allocId++;
                    int len = lens[arrIdx++];
                    var elems = new ArrayList<BitVecExpr>(len);
                    boolean needElemBounds = !dom.isFull(pt) || pt == ValueType.BOOLEAN_ARRAY;
                    boolean unsigned = pt.isUnsignedElem() || pt == ValueType.BOOLEAN_ARRAY;
                    for (int k = 0; k < len; k++) {
                        BitVecExpr elem = ctx.mkBVConst("a" + i + "_" + k, pt.bits);
                        if (needElemBounds) {
                            BoolExpr bound = bvInRange(ctx, elem, dom, pt.bits, unsigned);
                            solver.add(bound);
                            domainAssertions.add(bound);
                        }
                        elems.add(elem);
                    }
                    initialHeap.put(id, new Arr.Fixed(pt, List.copyOf(elems)));
                    inputs[i] = Val.Ptr.of(ctx, id);
                }
            }

            var tupleOld = new ArrayList<ReturnPath>();
            var tupleNew = new ArrayList<ReturnPath>();
            var executor = new SymbolicExecutor(ctx, q -> satisfiable(ctx, solver, q), this::remainingMs,
                    stats, maxPaths, spec.maxUnroll(), allocId, true);
            ReturnPath a, b;
            try {
                a = executor.explore(oldTarget, inputs, initialHeap, tupleOld);
                b = executor.explore(newTarget, inputs, initialHeap, tupleNew);
            } catch (Incomplete e) {
                if (globalRemainingMs() <= 0) throw e;
                if (firstLimit == null) firstLimit = e.getMessage();
                continue;
            } finally {
                stats.oldPaths += tupleOld.size();
                stats.newPaths += tupleNew.size();
                stats.pairs += tupleOld.size() * tupleNew.size();
            }

            String tupleLimit = executor.limitReason();
            if (tupleLimit != null && firstLimit == null) firstLimit = tupleLimit;

            BoolExpr covered = (BoolExpr) ctx.mkAnd(a.condition(), b.condition()).simplify();
            BoolExpr differs = buildDiffExpr(ctx, executor, sig, inputs, a, b);

            boolean fullyCovered = covered.isTrue();
            boolean uncovered = false;
            if (!fullyCovered && !differs.isFalse() && !covered.isFalse() && tupleLimit == null) {
                if (!satisfiable(ctx, solver, ctx.mkNot(covered))) {
                    fullyCovered = true;
                } else {
                    uncovered = true;
                }
            }

            if (covered.isFalse() || differs.isFalse()) {
                stats.skippedSolverCalls++;
            } else if (check == DEFAULT_CHECK && !executor.usedSymbolicArray()) {
                // Fresh non-incremental solver lets Z3 apply its full QF_BV simplification, bit-blasting, AIG, and SAT pipeline.
                Solver diffSolver = ctx.mkSolver();
                for (BoolExpr d : domainAssertions) diffSolver.add(d);
                diffSolver.add(fullyCovered ? differs : ctx.mkAnd(covered, differs));
                while (witnesses.size() < spec.maxWitnesses()) {
                    stats.diffQueries++;
                    if (!satisfiableAdded(ctx, diffSolver)) break;
                    stats.candidates++;
                    Model model = diffSolver.getModel();
                    Object[] concreteInput = extractInputs(ctx, model, paramTypes, inputs, initialHeap, doms);
                    Witness witness = confirm(ctx, reportedSpec, sig, inputs, concreteInput, model, executor, a, b, newTarget.javaCall());
                    stats.confirmed++;
                    witnesses.add(witness);
                    if (witnesses.size() < spec.maxWitnesses()) {
                        diffSolver.add(blockModel(ctx, paramTypes, inputs, initialHeap, concreteInput));
                    }
                }
            } else {
                var blocks = new ArrayList<BoolExpr>();
                BoolExpr baseDiff = fullyCovered ? differs : ctx.mkAnd(covered, differs);
                while (witnesses.size() < spec.maxWitnesses()) {
                    BoolExpr query = blocks.isEmpty()
                            ? baseDiff
                            : ctx.mkAnd(baseDiff, ctx.mkAnd(blocks.toArray(BoolExpr[]::new)));
                    stats.diffQueries++;
                    if (!satisfiable(ctx, solver, query)) break;
                    stats.candidates++;
                    Model model = solver.getModel();
                    Object[] concreteInput = extractInputs(ctx, model, paramTypes, inputs, initialHeap, doms);
                    Witness witness = confirm(ctx, reportedSpec, sig, inputs, concreteInput, model, executor, a, b, newTarget.javaCall());
                    stats.confirmed++;
                    witnesses.add(witness);
                    if (witnesses.size() < spec.maxWitnesses()) {
                        blocks.add(blockModel(ctx, paramTypes, inputs, initialHeap, concreteInput));
                    }
                }
            }

            if (witnesses.isEmpty() && tupleLimit == null && !fullyCovered) {
                if (uncovered || satisfiable(ctx, solver, ctx.mkNot(covered))) {
                    if (firstLimit == null) firstLimit = "some inputs are not covered by both return summaries";
                }
            }
        }

        if (!witnesses.isEmpty()) {
            return new Result(DIFFERENT, reportedSpec, stats, firstLimit,
                    witnesses.get(0), List.copyOf(witnesses), Regression.filename(reportedSpec));
        }
        if (firstLimit != null) throw new Incomplete(firstLimit);
        return new Result(EQUIVALENT_IN_DOMAIN, reportedSpec, stats, null, null, null, null);
    }

    static List<int[]> enumerateLengthTuples(int count, int maxLen) {
        var tuples = new ArrayList<int[]>();
        var cur = new int[count];
        for (int sum = 0; sum <= count * maxLen; sum++) {
            fillTuples(tuples, cur, 0, sum, maxLen);
        }
        return tuples;
    }

    private static void fillTuples(List<int[]> out, int[] cur, int idx, int rem, int maxLen) {
        if (idx == cur.length - 1) {
            if (rem >= 0 && rem <= maxLen) {
                cur[idx] = rem;
                out.add(cur.clone());
            }
            return;
        }
        int lo = Math.max(0, rem - (cur.length - 1 - idx) * maxLen);
        int hi = Math.min(maxLen, rem);
        for (int v = lo; v <= hi; v++) {
            cur[idx] = v;
            fillTuples(out, cur, idx + 1, rem - v, maxLen);
        }
    }

    private static long countLengthTuples(int count, int maxLen) {
        long total = 1;
        long base = (long) maxLen + 1;
        for (int i = 0; i < count; i++) {
            if (total > MAX_BLAST_TUPLES / base + 1) return Long.MAX_VALUE;
            total *= base;
        }
        return total;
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

    private static BoolExpr arrDiffExpr(Context ctx, SymbolicExecutor executor, Arr aArr, Arr bArr, String idxName) {
        if (aArr.equals(bArr)) return ctx.mkFalse();
        if (aArr instanceof Arr.Fixed fa && bArr instanceof Arr.Fixed fb) {
            if (fa.elems().size() != fb.elems().size()) return ctx.mkTrue();
            var diffs = new ArrayList<BoolExpr>();
            for (int k = 0; k < fa.elems().size(); k++) {
                BitVecExpr ae = fa.elems().get(k);
                BitVecExpr be = fb.elems().get(k);
                if (!ae.equals(be)) diffs.add(ctx.mkNot(ctx.mkEq(ae, be)));
            }
            if (diffs.isEmpty()) return ctx.mkFalse();
            return diffs.size() == 1 ? diffs.get(0) : ctx.mkOr(diffs.toArray(BoolExpr[]::new));
        }
        Arr.Symbolic sa = executor.toSymbolic(aArr);
        Arr.Symbolic sb = executor.toSymbolic(bArr);
        if (sa.elems().equals(sb.elems()) && sa.len().equals(sb.len())) return ctx.mkFalse();
        BitVecExpr diffIdx = ctx.mkBVConst(idxName, 32);
        BoolExpr elemDiff = ctx.mkAnd(
                ctx.mkBVSGE(diffIdx, ctx.mkBV(0, 32)),
                ctx.mkBVSLT(diffIdx, sa.len()),
                ctx.mkNot(ctx.mkEq(ctx.mkSelect(sa.elems(), diffIdx), ctx.mkSelect(sb.elems(), diffIdx))));
        return sa.len().equals(sb.len()) ? elemDiff
                : ctx.mkOr(ctx.mkNot(ctx.mkEq(sa.len(), sb.len())), elemDiff);
    }

    private static BoolExpr buildDiffExpr(Context ctx, SymbolicExecutor executor, ValueType.Signature sig,
                                          Val[] inputs, ReturnPath a, ReturnPath b) {
        var disjuncts = new ArrayList<BoolExpr>();
        ValueType retType = sig.ret();

        if (retType != null) {
            if (!retType.isArray()) {
                BitVecExpr av = ((Val.Bits) a.value()).expr();
                BitVecExpr bv = ((Val.Bits) b.value()).expr();
                if (!av.equals(bv)) {
                    disjuncts.add(ctx.mkNot(ctx.mkEq(av, bv)));
                }
            } else {
                BoolExpr aNull = executor.isNullExpr(a.value());
                BoolExpr bNull = executor.isNullExpr(b.value());
                if (aNull.isTrue() && bNull.isTrue()) {
                    // both return null
                } else if (aNull.isTrue() || bNull.isTrue()) {
                    disjuncts.add(ctx.mkNot(ctx.mkEq(aNull, bNull)));
                } else {
                    Arr aArr = executor.resolveArr(a.value(), a.heap());
                    Arr bArr = executor.resolveArr(b.value(), b.heap());
                    BoolExpr nonNullDiff = arrDiffExpr(ctx, executor, aArr, bArr, "diff_ret");
                    if (aNull.isFalse() && bNull.isFalse()) {
                        if (!nonNullDiff.isFalse()) disjuncts.add(nonNullDiff);
                    } else {
                        disjuncts.add(ctx.mkOr(ctx.mkNot(ctx.mkEq(aNull, bNull)),
                                ctx.mkAnd(ctx.mkNot(aNull), nonNullDiff)));
                    }
                }
            }
        }

        List<ValueType> paramTypes = sig.params();
        for (int i = 0; i < paramTypes.size(); i++) {
            if (!paramTypes.get(i).isArray()) continue;
            int id = ((Val.Ptr) inputs[i]).singleId();
            BoolExpr diff = arrDiffExpr(ctx, executor, a.heap().get(id), b.heap().get(id), "diff_arg" + i);
            if (!diff.isFalse()) disjuncts.add(diff);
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
                Arr arr = initialHeap.get(((Val.Ptr) inputs[i]).singleId());
                Object concrete = evalHeapArr(ctx, model, arr);
                int len = Array.getLength(concrete);
                if (len < 0 || len > spec.maxArrayLen()) throw new Incomplete("array length outside domain");
                for (int k = 0; k < len; k++) {
                    long ev = toLong(pt.element, Array.get(concrete, k));
                    if (!dom.contains(ev)) throw new Incomplete("array element outside input domain");
                }
                result[i] = concrete;
            }
        }
        return result;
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
                Arr arr = initialHeap.get(((Val.Ptr) inputs[i]).singleId());
                int len = Array.getLength(concrete[i]);
                if (arr instanceof Arr.Fixed f) {
                    for (int k = 0; k < len; k++) {
                        long ev = toLong(pt.element, Array.get(concrete[i], k));
                        eqs.add(ctx.mkEq(f.elems().get(k), ctx.mkBV(ev, pt.bits)));
                    }
                } else {
                    Arr.Symbolic s = (Arr.Symbolic) arr;
                    eqs.add(ctx.mkEq(s.len(), ctx.mkBV(len, 32)));
                    for (int k = 0; k < len; k++) {
                        long ev = toLong(pt.element, Array.get(concrete[i], k));
                        eqs.add(ctx.mkEq(ctx.mkSelect(s.elems(), ctx.mkBV(k, 32)), ctx.mkBV(ev, pt.bits)));
                    }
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
        int timeout = (int) Math.max(1L, globalRemainingMs());
        try {
            actual = replayer.run(resolvedSpec, sig, input, timeout);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new Incomplete("replay failed for " + formatInputs(sig.params(), input) + ": " + e);
        }
        if (globalRemainingMs() <= 0) throw new Incomplete("timeout: --timeout-ms " + spec.timeoutMs());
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
            int id = ((Val.Ptr) inputs[i]).singleId();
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
        if (model.eval(executor.isNullExpr(path.value()), true).isTrue()) return null;
        return evalHeapArr(ctx, model, executor.resolveArr(path.value(), path.heap()));
    }

    private static Object evalHeapArr(Context ctx, Model model, Arr arr) {
        if (arr instanceof Arr.Fixed f) {
            int len = f.elems().size();
            Object out = Array.newInstance(f.type().element.javaClass, len);
            for (int k = 0; k < len; k++) {
                Array.set(out, k, f.type().element.fromBits(evalBits(model, f.elems().get(k), f.type().element)));
            }
            return out;
        }
        Arr.Symbolic s = (Arr.Symbolic) arr;
        int len = (int) evalRaw(model, s.len());
        if (len < 0 || len > 100_000) throw new Incomplete("array length exceeds replay limit: " + len);
        Object out = Array.newInstance(s.type().element.javaClass, len);
        for (int k = 0; k < len; k++) {
            BitVecExpr elem = (BitVecExpr) ctx.mkSelect(s.elems(), ctx.mkBV(k, 32));
            Array.set(out, k, s.type().element.fromBits(evalBits(model, elem, s.type().element)));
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
        return handleStatus(solver, status);
    }

    // Non-incremental check on a fresh solver whose assertions have been added directly.
    private boolean satisfiableAdded(Context ctx, Solver solver) {
        Params params = ctx.mkParams();
        params.add("timeout", remainingMs());
        solver.setParameters(params);
        stats.solverCalls++;
        Status status = solver.check();
        remainingMs();
        return handleStatus(solver, status);
    }

    private boolean handleStatus(Solver solver, Status status) {
        return switch (status) {
            case SATISFIABLE -> true;
            case UNSATISFIABLE -> false;
            case UNKNOWN -> {
                if (stage1Active) throw new StageTimeout();
                throw new Incomplete("solver UNKNOWN: " + solver.getReasonUnknown());
            }
        };
    }

    private long elapsedMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private long globalRemainingMs() {
        return TimeUnit.NANOSECONDS.toMillis(globalDeadlineNanos - System.nanoTime());
    }

    private int remainingMs() {
        long now = System.nanoTime();
        long globalLeft = TimeUnit.NANOSECONDS.toMillis(globalDeadlineNanos - now);
        if (globalLeft <= 0) throw new Incomplete("timeout: --timeout-ms " + spec.timeoutMs());
        if (stage1Active) {
            long phaseLeft = TimeUnit.NANOSECONDS.toMillis(phaseDeadlineNanos - now);
            if (phaseLeft <= 0) throw new StageTimeout();
            return (int) Math.max(1L, Math.min(globalLeft, phaseLeft));
        }
        return (int) Math.max(1L, globalLeft);
    }
}
