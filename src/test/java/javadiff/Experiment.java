package javadiff;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static javadiff.Result.Status.*;
import static javadiff.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Run with gradlew experiment. The reference checks call compiled Java directly. */
public final class Experiment {
    private static final int BUDGET_MS = 2000;
    private static final long SEED = 20261213L;
    private static final Path OUTPUT = Path.of("build/experiment");

    record Case(String id, Spec spec, Result.Status expected, String oracle) {
        static Case parse(String line) {
            String[] c = line.split(",");
            return new Case(c[0], new Spec(DEMO, c[1], c[2], Integer.parseInt(c[3]), Integer.parseInt(c[4]),
                    Integer.parseInt(c[5]), BUDGET_MS), Result.Status.valueOf(c[6]), c[7]);
        }
    }

    private record RandomRun(String result, long samples, long ms, String input) {}

    static List<Case> cases() throws IOException {
        return Files.readAllLines(Path.of("evaluation/cases.csv")).stream().skip(1).map(Case::parse).toList();
    }

    private final Spec spec;
    private final MethodHandle oldMethod, newMethod;

    Experiment(Spec spec) throws ReflectiveOperationException {
        this.spec = spec;
        oldMethod = method(spec.oldMethod());
        newMethod = method(spec.newMethod());
    }

    private MethodHandle method(String selector) throws ReflectiveOperationException {
        String[] p = selector.split("#");
        Class<?>[] params = new Class<?>[spec.arity()];
        Arrays.fill(params, int.class);
        return MethodHandles.publicLookup().findStatic(Class.forName(p[0]), p[1], MethodType.methodType(int.class, params))
                .asSpreader(int[].class, params.length);
    }

    private boolean differs(int[] x) throws Throwable {
        return (int) oldMethod.invokeExact(x) != (int) newMethod.invokeExact(x);
    }

    String truth(Case c) throws Throwable {
        if (c.oracle.equals("proof")) {
            assertEquals(EQUIVALENT_IN_DOMAIN, c.expected);
            return "proof";
        }
        if (!c.oracle.equals("enumerate")) {
            int[] x = Arrays.stream(c.oracle.split(" ")).mapToInt(Integer::parseInt).toArray();
            assertEquals(spec.arity(), x.length);
            for (int n : x) assertTrue(n >= spec.min() && n <= spec.max());
            assertTrue(differs(x));
            assertEquals(DIFFERENT, c.expected);
            return "witness " + c.oracle;
        }
        int[] x = new int[spec.arity()];
        int width = Math.toIntExact((long) spec.max() - spec.min() + 1);
        int size = 1;
        for (int i = 0; i < x.length; i++) size = Math.multiplyExact(size, width);
        int differences = 0;
        for (int i = 0; i < size; i++) {
            int n = i;
            for (int j = 0; j < x.length; j++, n /= width) x[j] = spec.min() + n % width;
            if (differs(x)) differences++;
        }
        assertEquals(c.expected == DIFFERENT, differences != 0);
        return differences + " of " + size;
    }

    private RandomRun random() throws Throwable {
        var rng = new SplittableRandom(SEED);
        int[] x = new int[spec.arity()];
        long samples = 0;
        long start = System.nanoTime();
        while (System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(BUDGET_MS)) {
            for (int i = 0; i < x.length; i++) {
                x[i] = (int) rng.nextLong(spec.min(), (long) spec.max() + 1);
            }
            samples++;
            if (differs(x)) {
                return new RandomRun("FOUND", samples, elapsed(start), input(x));
            }
        }
        return new RandomRun("NOT_FOUND", samples, elapsed(start), "");
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static String input(int[] values) {
        return Arrays.stream(values).mapToObj(Integer::toString).collect(Collectors.joining(" "));
    }

    private static String csv(Object... values) {
        return Arrays.stream(values).map(String::valueOf).collect(Collectors.joining(","));
    }

    public static void main(String[] args) throws Throwable {
        Files.createDirectories(OUTPUT);
        Path csv = OUTPUT.resolve("results.csv");
        int failures = 0;
        try (var writer = Files.newBufferedWriter(csv)) {
            writer.write("id,expected,truth,status,ms,oldPaths,newPaths,pairs,diffQueries,solverCalls,merges,loopSummaries,calls,candidates,confirmed,"
                    + "input,oldValue,newValue,replayed,regression,random,samples,randomMs,randomInput,seed,budgetMs,issue\n");
            for (Case c : cases()) {
                var runner = new Experiment(c.spec);
                String truth = runner.truth(c);
                Result r = new Analysis(c.spec).run();
                RandomRun random = runner.random();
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
                        assertArrayEquals(new int[]{w.oldValue(), w.newValue()},
                                Replay.run(c.spec, w.input(), BUDGET_MS));
                        replayed = "PASS";
                        regression = "FAIL";
                        verifyGenerated(out, r);
                        regression = "PASS";
                    } catch (Exception | AssertionError failure) {
                        issue = failure.toString();
                    }
                }
                if (r.status() != c.expected || (random.result.equals("FOUND") && c.expected != DIFFERENT)) {
                    issue += " unexpected result";
                }
                if (!issue.isEmpty()) failures++;
                String row = csv(c.id, c.expected, truth, r.status(), s.elapsedMs, s.oldPaths, s.newPaths, s.pairs,
                        s.diffQueries, s.solverCalls, s.merges, s.loopSummaries, s.calls,
                        s.candidates, s.confirmed, w == null ? "" : input(w.input()),
                        w == null ? "" : w.oldValue(), w == null ? "" : w.newValue(), replayed, regression,
                        random.result, random.samples, random.ms, random.input, SEED, BUDGET_MS,
                        issue.replaceAll("[,\\r\\n]", " "));
                writer.write(row + "\n");
                writer.flush();
                System.out.println(row);
            }
        }
        System.out.println(csv + " | failures=" + failures);
        assertEquals(0, failures, "see issue column");
    }
}
