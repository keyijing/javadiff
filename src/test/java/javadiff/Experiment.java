package javadiff;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static javadiff.Result.Status.*;
import static javadiff.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Run with ./gradlew experiment. Evaluates JavaDiff against uniform and boundary-biased random baselines. */
public final class Experiment {
    private static final int BUDGET_MS = 2000;
    private static final long SEED = 20261213L;
    private static final Path OUTPUT = Path.of("build/experiment");

    record Case(String id, Spec spec, ValueType.Signature sig, Result.Status expected, String oracle) {
        static Case parse(String line) {
            String[] c = line.split(",", -1);
            ValueType.Signature sig = ValueType.parseDescriptor(c[3], true);
            long lo = Long.parseLong(c[4]);
            long hi = Long.parseLong(c[5]);
            int maxArr = Integer.parseInt(c[6]);
            var spec = new Spec(DEMO.toString(), DEMO.toString(), c[1], c[2], c[3], -1,
                    lo, hi, null, BUDGET_MS, Spec.DEFAULT_UNROLL, maxArr, Spec.DEFAULT_WITNESSES, true, true);
            return new Case(c[0], spec, sig, Result.Status.valueOf(c[7]), c[8]);
        }
    }

    private record RandomRun(String result, long samples, long ms, String input) {}

    static List<Case> cases() throws IOException {
        return Files.readAllLines(Path.of("evaluation/cases.csv")).stream().skip(1).map(Case::parse).toList();
    }

    private final Spec spec;
    private final ValueType.Signature sig;
    private final List<Domain> doms;
    private final MethodHandle oldMethod, newMethod;

    Experiment(Spec spec, ValueType.Signature sig) throws ReflectiveOperationException {
        this.spec = spec;
        this.sig = sig;
        this.doms = Domain.resolve(sig, spec.min(), spec.max(), spec.domains());
        oldMethod = method(spec.oldMethod());
        newMethod = method(spec.newMethod());
    }

    private MethodHandle method(String selector) throws ReflectiveOperationException {
        String[] p = selector.split("#");
        Class<?>[] params = sig.params().stream().map(t -> t.javaClass).toArray(Class<?>[]::new);
        Class<?> retClass = sig.isVoid() ? void.class : sig.ret().javaClass;
        return MethodHandles.publicLookup()
                .findStatic(Class.forName(p[0]), p[1], MethodType.methodType(retClass, params))
                .asSpreader(Object[].class, params.length);
    }

    private boolean differs(Object[] args) throws Throwable {
        Object[] a1 = cloneArgs(args);
        Object[] a2 = cloneArgs(args);
        if (sig.isVoid()) {
            oldMethod.invoke(a1);
            newMethod.invoke(a2);
        } else {
            Object v1 = oldMethod.invoke(a1);
            Object v2 = newMethod.invoke(a2);
            if (!sig.ret().valuesEqual(v1, v2)) return true;
        }
        List<ValueType> types = sig.params();
        for (int i = 0; i < types.size(); i++) {
            ValueType t = types.get(i);
            if (t.isArray() && !t.valuesEqual(a1[i], a2[i])) return true;
        }
        return false;
    }

    private Object[] cloneArgs(Object[] args) {
        List<ValueType> types = sig.params();
        var copy = new Object[args.length];
        for (int i = 0; i < args.length; i++) copy[i] = types.get(i).cloneValue(args[i]);
        return copy;
    }

    String truth(Case c) throws Throwable {
        if (c.oracle.equals("proof")) {
            assertEquals(EQUIVALENT_IN_DOMAIN, c.expected);
            return "proof";
        }
        if (!c.oracle.equals("enumerate")) {
            String[] parts = c.oracle.split("\\|");
            List<ValueType> types = sig.params();
            assertEquals(types.size(), parts.length);
            var args = new Object[types.size()];
            for (int i = 0; i < types.size(); i++) {
                args[i] = types.get(i).parseValue(parts[i].replace(';', ','));
            }
            assertTrue(differs(args), "oracle witness must differ for " + c.id);
            assertEquals(DIFFERENT, c.expected);
            return "witness " + c.oracle.replace('|', ' ');
        }
        // Exhaustive enumeration for small all-int domains.
        int arity = sig.params().size();
        var args = new Object[arity];
        int width = Math.toIntExact(spec.max() - spec.min() + 1);
        int size = 1;
        for (int i = 0; i < arity; i++) size = Math.multiplyExact(size, width);
        int differences = 0;
        for (int i = 0; i < size; i++) {
            int n = i;
            for (int j = 0; j < arity; j++, n /= width) args[j] = (int) (spec.min() + n % width);
            if (differs(args)) differences++;
        }
        assertEquals(c.expected == DIFFERENT, differences != 0);
        return differences + " of " + size;
    }

    private RandomRun random(boolean boundaryBiased) throws Throwable {
        var rng = new SplittableRandom(SEED);
        List<ValueType> types = sig.params();
        var args = new Object[types.size()];
        long samples = 0;
        long start = System.nanoTime();
        long budgetNanos = TimeUnit.MILLISECONDS.toNanos(BUDGET_MS);
        while (System.nanoTime() - start < budgetNanos) {
            for (int i = 0; i < types.size(); i++) {
                args[i] = sampleValue(rng, types.get(i), doms.get(i), boundaryBiased);
            }
            samples++;
            if (differs(args)) {
                return new RandomRun("FOUND", samples, elapsed(start), formatArgs(types, args));
            }
        }
        return new RandomRun("NOT_FOUND", samples, elapsed(start), "");
    }

    private Object sampleValue(SplittableRandom rng, ValueType t, Domain d, boolean biased) {
        if (!t.isArray()) {
            return t.fromBits(sampleScalar(rng, d, biased));
        }
        int maxLen = spec.maxArrayLen();
        int len = biased && rng.nextInt(5) == 0
                ? (rng.nextBoolean() ? 0 : maxLen)
                : rng.nextInt(maxLen + 1);
        Object arr = Array.newInstance(t.element.javaClass, len);
        for (int k = 0; k < len; k++) {
            Array.set(arr, k, t.element.fromBits(sampleScalar(rng, d, biased)));
        }
        return arr;
    }

    private static long sampleScalar(SplittableRandom rng, Domain d, boolean biased) {
        if (biased && rng.nextInt(5) == 0) {
            long[] candidates = {d.min(), d.max(), 0L, 1L, -1L,
                    d.min() < Long.MAX_VALUE ? d.min() + 1 : d.min(),
                    d.max() > Long.MIN_VALUE ? d.max() - 1 : d.max()};
            long pick = candidates[rng.nextInt(candidates.length)];
            if (d.contains(pick)) return pick;
        }
        if (d.min() == Long.MIN_VALUE && d.max() == Long.MAX_VALUE) return rng.nextLong();
        if (d.min() == d.max()) return d.min();
        if (d.max() == Long.MAX_VALUE) {
            long span = d.max() - d.min();
            return span < 0 ? rng.nextLong() : d.min() + rng.nextLong(span);
        }
        return rng.nextLong(d.min(), d.max() + 1);
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static String formatArgs(List<ValueType> types, Object[] values) {
        var sb = new StringBuilder();
        for (int i = 0; i < types.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(types.get(i).format(values[i]));
        }
        return sb.toString().replace(',', ' ');
    }

    private static String csv(Object... values) {
        return Arrays.stream(values).map(v -> String.valueOf(v).replaceAll("[,\\r\\n]", " "))
                .collect(Collectors.joining(","));
    }

    private static String formatOutcome(String retVal, List<Result.ArrayDiff> diffs, boolean oldSide) {
        if (diffs == null || diffs.isEmpty()) return retVal;
        String arrPart = diffs.stream()
                .map(d -> "arg[" + d.paramIndex() + "]=" + (oldSide ? d.oldValue() : d.newValue()))
                .collect(Collectors.joining("; "));
        return "void".equals(retVal) ? arrPart : retVal + "; " + arrPart;
    }

    public static void main(String[] args) throws Throwable {
        if (args.length > 0 && args[0].equals("--ablation")) {
            runArrayAblation();
            return;
        }
        Files.createDirectories(OUTPUT);
        List<Case> all = cases();
        // Warm up Z3 native library, JIT compiler, and the persistent child replay worker before timing.
        new Analysis(all.get(0).spec).run();
        new Analysis(all.get(1).spec).run();

        Path csv = OUTPUT.resolve("results.csv");
        int failures = 0;
        try (var writer = Files.newBufferedWriter(csv)) {
            writer.write("id,sig,expected,truth,status,ms,oldPaths,newPaths,pairs,diffQueries,solverCalls,skippedSolverCalls,"
                    + "merges,loopSummaries,calls,candidates,confirmed,input,oldValue,newValue,replayed,regression,"
                    + "uniformRandom,uniformSamples,uniformMs,biasedRandom,biasedSamples,biasedMs,seed,budgetMs,issue\n");
            for (Case c : all) {
                var runner = new Experiment(c.spec, c.sig);
                String truth = runner.truth(c);
                Result r = new Analysis(c.spec).run();
                RandomRun uniform = runner.random(false);
                RandomRun biased = runner.random(true);
                Path out = OUTPUT.resolve(c.id);
                Main.save(out, r);
                var s = r.stats();
                var w = r.counterexample();
                String issue = r.reason() == null ? "" : r.reason();
                String replayed = "", regression = "";
                if (w != null) {
                    replayed = "FAIL";
                    regression = "NOT_RUN";
                    try {
                        List<ValueType> pTypes = c.sig.params();
                        var concrete = new Object[pTypes.size()];
                        for (int i = 0; i < pTypes.size(); i++) {
                            concrete[i] = pTypes.get(i).parseValue(w.input().get(i));
                        }
                        Object[] actual = Replay.run(r.comparison(), c.sig, concrete, BUDGET_MS);
                        boolean anyDiff = false;
                        if (!c.sig.isVoid()) {
                            ValueType ret = c.sig.ret();
                            assertTrue(ret.valuesEqual(ret.parseValue(w.oldValue()), actual[0]));
                            assertTrue(ret.valuesEqual(ret.parseValue(w.newValue()), actual[1]));
                            if (!ret.valuesEqual(actual[0], actual[1])) anyDiff = true;
                        }
                        var recordedDiffs = new HashMap<Integer, Result.ArrayDiff>();
                        if (w.arrayDiffs() != null) {
                            for (var d : w.arrayDiffs()) recordedDiffs.put(d.paramIndex(), d);
                        }
                        int slot = 2;
                        for (int i = 0; i < pTypes.size(); i++) {
                            ValueType pt = pTypes.get(i);
                            if (!pt.isArray()) continue;
                            Object actOld = actual[slot++];
                            Object actNew = actual[slot++];
                            boolean arrDiffers = !pt.valuesEqual(actOld, actNew);
                            if (arrDiffers) anyDiff = true;
                            var rec = recordedDiffs.get(i);
                            assertEquals(arrDiffers, rec != null, "arrayDiff mismatch at param " + i);
                            if (rec != null) {
                                assertTrue(pt.valuesEqual(pt.parseValue(rec.oldValue()), actOld));
                                assertTrue(pt.valuesEqual(pt.parseValue(rec.newValue()), actNew));
                            }
                        }
                        assertTrue(anyDiff, "replayed counterexample must differ in return or input array");
                        replayed = "PASS";
                        regression = "FAIL";
                        verifyGenerated(out, r);
                        regression = "PASS";
                    } catch (Exception | AssertionError failure) {
                        issue = failure.toString();
                    }
                }
                if (r.status() != c.expected
                        || (uniform.result.equals("FOUND") && c.expected != DIFFERENT)
                        || (biased.result.equals("FOUND") && c.expected != DIFFERENT)) {
                    issue += " unexpected result";
                }
                if (!issue.isEmpty()) failures++;
                String inputStr = w == null ? "" : String.join("; ", w.input());
                String oldOut = w == null ? "" : formatOutcome(w.oldValue(), w.arrayDiffs(), true);
                String newOut = w == null ? "" : formatOutcome(w.newValue(), w.arrayDiffs(), false);
                String row = csv(c.id, c.sig.descriptor(), c.expected, truth, r.status(), s.elapsedMs,
                        s.oldPaths, s.newPaths, s.pairs, s.diffQueries, s.solverCalls, s.skippedSolverCalls,
                        s.merges, s.loopSummaries, s.calls, s.candidates, s.confirmed,
                        inputStr, oldOut, newOut,
                        replayed, regression,
                        uniform.result, uniform.samples, uniform.ms,
                        biased.result, biased.samples, biased.ms,
                        SEED, BUDGET_MS, issue);
                writer.write(row + "\n");
                writer.flush();
                System.out.println(row);
            }
        }
        System.out.println(csv + " | failures=" + failures);
        assertEquals(0, failures, "see issue column");
    }

    private static void runArrayAblation() throws Throwable {
        List<Case> all = cases();
        new Analysis(all.get(0).spec).run();
        new Analysis(all.get(1).spec).run();
        System.out.println("id,sig,maxLen,expected,abvStatus,abvMs,abvCalls,blastStatus,blastMs,blastCalls,autoStatus,autoMs,autoCalls");
        int abvOk = 0, blastOk = 0, autoOk = 0;
        long abvMs = 0, blastMs = 0, autoMs = 0;
        for (Case c : all) {
            if (!c.sig.hasArrayParam()) continue;
            Result rAbv = new Analysis(c.spec, Analysis.ArrayMode.ARRAY_THEORY).run();
            Result rBlast = new Analysis(c.spec, Analysis.ArrayMode.ARRAY_BLASTING).run();
            Result rAuto = new Analysis(c.spec, Analysis.ArrayMode.AUTO).run();
            if (rAbv.status() == c.expected) abvOk++;
            if (rBlast.status() == c.expected) blastOk++;
            if (rAuto.status() == c.expected) autoOk++;
            abvMs += rAbv.stats().elapsedMs;
            blastMs += rBlast.stats().elapsedMs;
            autoMs += rAuto.stats().elapsedMs;
            System.out.println(csv(c.id, c.sig.descriptor(), c.spec.maxArrayLen(), c.expected,
                    rAbv.status(), rAbv.stats().elapsedMs, rAbv.stats().solverCalls,
                    rBlast.status(), rBlast.stats().elapsedMs, rBlast.stats().solverCalls,
                    rAuto.status(), rAuto.stats().elapsedMs, rAuto.stats().solverCalls));
        }
        System.out.println("SUMMARY(24 array pairs): QF_ABV=" + abvOk + "/24 (" + abvMs + "ms)"
                + " | BLAST=" + blastOk + "/24 (" + blastMs + "ms)"
                + " | AUTO=" + autoOk + "/24 (" + autoMs + "ms)");
    }
}
