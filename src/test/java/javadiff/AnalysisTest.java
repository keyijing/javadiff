package javadiff;

import com.microsoft.z3.Solver;
import com.microsoft.z3.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.lang.Integer.*;
import static javadiff.Result.Status.*;
import static javadiff.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class AnalysisTest {
    private static final Path FIXTURES = Path.of("build/classes/java/test");
    private static final String F = "javadiff.Fixtures#";
    private static final Spec SHIPPING_CHANGE = new Spec(DEMO, SHIPPING + "feeOld", SHIPPING + "feeNew",
            1, 0, 200, 10000);

    private static Result compare(Path dir, String a, String b, int n, int lo, int hi, Result.Status expected) {
        var r = new Analysis(new Spec(dir, a, b, n, lo, hi, 10000)).run();
        assertEquals(expected, r.status(), r.reason());
        if (expected == EQUIVALENT_IN_DOMAIN) {
            assertNull(r.reason());
            assertTrue(r.stats().pairs > 0);
            assertEquals(r.stats().oldPaths * r.stats().newPaths, r.stats().pairs);
            assertNull(r.counterexample());
        }
        return r;
    }

    @Test void t03_domains() {
        var a = SHIPPING_CHANGE.oldMethod();
        var b = SHIPPING_CHANGE.newMethod();
        var narrow = compare(DEMO, a, b, 1, 0, 99, EQUIVALENT_IN_DOMAIN);
        assertEquals(99, narrow.comparison().max());
        assertEquals(1, narrow.stats().pairs);
        var single = compare(DEMO, a, b, 1, 100, 100, DIFFERENT);
        assertEquals(100, single.comparison().min());
        assertEquals(100, single.comparison().max());
        assertArrayEquals(new int[]{100}, single.counterexample().intInput());
    }

    @Test void t04_sharedArguments() {
        var w = compare(DEMO, RULES + "inRange", RULES + "exclusive", 2, 0, 200, DIFFERENT).counterexample();
        int[] in = w.intInput();
        assertTrue(in[0] >= 0 && in[0] <= 200);
        assertEquals(in[0], in[1]);
        assertEquals(1, w.intOld());
        assertEquals(0, w.intNew());
        compare(DEMO, RULES + "inRange", RULES + "renamed", 2, 0, 200, EQUIVALENT_IN_DOMAIN);
    }

    @Test void t05_independentBranches() {
        var r = compare(DEMO, RULES + "maximum", RULES + "runningMax", 3, MIN_VALUE, MAX_VALUE,
                EQUIVALENT_IN_DOMAIN);
        assertEquals(4, r.stats().oldPaths);
        assertEquals(1, r.stats().newPaths);
        assertEquals(2, r.stats().merges);
        assertEquals(1, r.stats().diffQueries);
    }

    @Test void t07_negation() {
        for (int hi : new int[]{MAX_VALUE, MIN_VALUE}) {
            compare(DEMO, RULES + "negate", RULES + "subtract", 1, MIN_VALUE, hi, EQUIVALENT_IN_DOMAIN);
        }
        var w = compare(DEMO, RULES + "negate", RULES + "saturate", 1, MIN_VALUE, MIN_VALUE, DIFFERENT)
                .counterexample();
        assertEquals(MIN_VALUE, w.intInput()[0]);
        assertEquals(MIN_VALUE, w.intOld());
        assertEquals(MAX_VALUE, w.intNew());
    }

    @Test void t08_infeasibleAndShortCircuit() {
        var r = compare(FIXTURES, F + "impossible", F + "impossibleEdit", 1, MIN_VALUE, MAX_VALUE,
                EQUIVALENT_IN_DOMAIN);
        assertEquals(1, r.stats().oldPaths);
        assertEquals(1, r.stats().newPaths);
        assertEquals(2, r.stats().merges);
        compare(DEMO, RULES + "outside", RULES + "inside", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare(FIXTURES, F + "nested", F + "split", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare(DEMO, RULES + "transfer", RULES + "byDifference", 2, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare(FIXTURES, F + "increment", F + "add", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare(FIXTURES, F + "assignment", F + "identity", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare(FIXTURES, F + "identity", F + "array", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"load", "store", "objectAlloc", "floating"})
    void t09_unsupported(String name) {
        var r = compare(FIXTURES, F + "identity", F + name, 1, MIN_VALUE, MAX_VALUE, UNKNOWN);
        assertTrue(r.reason().contains(name) && r.reason().contains("@"), r.reason());
        assertEquals(1, r.stats().oldPaths);
        assertEquals(0, r.stats().pairs);
    }

    @Test void t09_divByZeroUnknownAndPathLevelDegradation() {
        // When safe inputs agree, potential div-by-zero prevents EQUIVALENT_IN_DOMAIN -> UNKNOWN.
        var u = compare(FIXTURES, F + "guarded", F + "divide", 1, MIN_VALUE, MAX_VALUE, UNKNOWN);
        assertTrue(u.reason().contains("division by zero"), u.reason());
        // When another safe branch exhibits a real difference, path-level degradation still finds it.
        var partial = compare(FIXTURES, F + "partialSafeDivA", F + "partialSafeDivB", 1, -10, 10, DIFFERENT);
        assertTrue(partial.counterexample().intInput()[0] < 0);
        assertTrue(partial.reason().contains("division by zero"), partial.reason());
    }

    @Test void loopBoundAndPartialCounterexample(@TempDir Path dir) throws Exception {
        var exact = compare(FIXTURES, F + "floorTen", F + "loop", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        assertEquals(1, exact.stats().loopSummaries);
        var stride = compare(FIXTURES, F + "finishTwo", F + "stepTwo", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        assertEquals(1, stride.stats().loopSummaries);
        var partial = compare(FIXTURES, F + "identity", F + "countdown", 1, 1, 34, DIFFERENT);
        assertTrue(partial.reason().contains("back edge limit"));
        assertTrue(partial.counterexample().intInput()[0] <= 33);
        assertEquals(0, partial.counterexample().intNew());
        Main.save(dir, partial);
        var unknown = compare(FIXTURES, F + "zero", F + "countdown", 1, 1, 34, UNKNOWN);
        checkUnknown(dir, unknown, "back edge limit");
        assertEquals(33, unknown.stats().newPaths);
        compare(FIXTURES, F + "identity", F + "forever", 1, 0, 0, UNKNOWN);
    }

    @Test void conditionalBackEdge() {
        compare(FIXTURES, F + "countdown", F + "zero", 1, 33, 33, EQUIVALENT_IN_DOMAIN);
        compare(FIXTURES, F + "countdown", F + "zero", 1, 34, 34, UNKNOWN);
    }

    @Test void t09_incompleteSearch(@TempDir Path out) throws Exception {
        var unknown = new Analysis(SHIPPING_CHANGE, 10, (s, q) -> Status.UNKNOWN, Replay::run).run();
        checkUnknown(out, unknown, "solver UNKNOWN");
        assertEquals(1, unknown.stats().solverCalls);
        var timeout = new Analysis(SHIPPING_CHANGE, 10, (s, q) -> {
            throw new Incomplete("solver timeout");
        }, Replay::run).run();
        checkUnknown(out, timeout, "timeout");
        var limit = new Analysis(SHIPPING_CHANGE, 1, Solver::check, Replay::run).run();
        checkUnknown(out, limit, "path limit");
        assertEquals(1, limit.stats().oldPaths);
    }

    @Test void t10_replayFailures(@TempDir Path out) throws Exception {
        var mismatch = new Analysis(SHIPPING_CHANGE, 10, Solver::check, (spec, sig, in, ms) ->
                new Object[]{1, 8}).run();
        checkUnknown(out, mismatch, "mismatch");
        assertEquals(1, mismatch.stats().candidates);
        assertEquals(0, mismatch.stats().confirmed);
        var timeout = new Analysis(SHIPPING_CHANGE, 10, Solver::check, (spec, sig, in, ms) -> {
            throw new IOException("JVM timeout");
        }).run();
        checkUnknown(out, timeout, "timeout");
        var broken = "javadiff.Fixtures$Broken#";
        compare(FIXTURES, F + "identity", broken + "identity", 1, 0, 10, EQUIVALENT_IN_DOMAIN);
        var failure = compare(FIXTURES, F + "identity", broken + "add", 1, 0, 10, UNKNOWN);
        checkUnknown(out, failure, "broken initializer");
        var slow = new Spec(FIXTURES, F + "identity", "javadiff.Fixtures$Slow#add", 1, 0, 10, 1000);
        var realTimeout = new Analysis(slow).run();
        checkUnknown(out, realTimeout, "timeout");
        assertEquals(1, realTimeout.stats().candidates);
        // Verify persistent worker recovers cleanly after forcible termination on timeout.
        compare(DEMO, SHIPPING + "feeOld", SHIPPING + "feeNew", 1, 0, 200, DIFFERENT);
    }

    private static void checkUnknown(Path out, Result result, String reason) throws Exception {
        assertEquals(UNKNOWN, result.status(), result.reason());
        assertTrue(result.reason().contains(reason), result.reason());
        assertNull(result.counterexample());
        assertNull(result.testFile());
        Main.save(out, result);
        assertFalse(Files.exists(out.resolve(Regression.FILE)));
        assertEquals(UNKNOWN, read(out).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong", "wide", "instance", "hidden"})
    void t11_signature(String name) {
        var r = compare(FIXTURES, F + "identity", F + name, 1, 0, 10, ERROR);
        assertTrue(r.reason().contains("public static"), r.reason());
    }

    @Test void classVisibilityAndNoDebugInformation(@TempDir Path dir) throws Exception {
        compare(FIXTURES, F + "identity", "javadiff.Fixtures$PrivateClass#identity", 1, 0, 0, ERROR);
        Path oldFile = Files.writeString(dir.resolve("A.java"),
                "public class A { public static int f(int x) { return x == 2048 ? 4 : 7; } }");
        Path newFile = Files.writeString(dir.resolve("B.java"),
                "public class B { public static int f(int y) { return 7; } }");
        compile(dir, oldFile, dir.toString());
        compile(dir, newFile, dir.toString());
        var r = compare(dir, "A#f", "B#f", 1, MIN_VALUE, MAX_VALUE, DIFFERENT);
        assertArrayEquals(new int[]{2048}, r.counterexample().intInput());
        assertTrue(r.counterexample().oldTrace().get(0).startsWith("A#f(I)I @"));
        assertTrue(r.counterexample().newTrace().get(0).startsWith("B#f(I)I @"));
        Main.save(dir, r);
        compile(dir, dir.resolve(Regression.FILE), dir + java.io.File.pathSeparator + JUNIT);
    }

    @Test void modelCompletion() {
        var w = compare(FIXTURES, F + "ignores", F + "constant", 3, -200, -100, DIFFERENT).counterexample();
        int[] in = w.intInput();
        assertEquals(3, in.length);
        for (int n : in) assertTrue(n >= -200 && n <= -100);
        assertEquals(in[0], w.intOld());
    }

    @Test void regressionClassNameAndInvalidRerun(@TempDir Path dir) throws Exception {
        String source = "public class JavaDiffRegressionTest {"
                + " public static int a(int x) { return x; } public static int b(int x) { return -x; }}";
        Path file = Files.writeString(dir.resolve(Regression.FILE), source);
        compile(dir, file, dir.toString());
        var r = compare(dir, "JavaDiffRegressionTest#a", "JavaDiffRegressionTest#b", 1, -3, -1, DIFFERENT);
        Main.save(dir, r);
        assertNotEquals(Regression.FILE, r.testFile());
        compile(dir, dir.resolve(r.testFile()), dir + java.io.File.pathSeparator + JUNIT);
        assertEquals(2, Main.run("--invalid", "--out", dir.toString()));
        assertEquals(ERROR, read(dir).status());
        assertFalse(Files.exists(dir.resolve(r.testFile())));
        assertEquals(source, Files.readString(file));
    }

    @Test void publicNestedClass(@TempDir Path dir) throws Exception {
        var file = Files.writeString(dir.resolve("Enclosing.java"), """
                public class Enclosing {
                    public static class Nested {
                        public static int a(int x) { return x; }
                        public static int b(int x) { return 1; }
                    }
                }
                """);
        compile(dir, file, dir.toString());
        var r = compare(dir, "Enclosing$Nested#a", "Enclosing$Nested#b", 1, 2, 2, DIFFERENT);
        assertEquals("Enclosing.Nested.b", r.counterexample().newCall());
        Main.save(dir, r);
        compile(dir, dir.resolve(r.testFile()), dir + java.io.File.pathSeparator + JUNIT);
    }

    @ParameterizedTest
    @MethodSource("javadiff.Experiment#cases")
    void dataset(Experiment.Case c) throws Throwable {
        new Experiment(c.spec(), c.sig()).truth(c);
        var r = new Analysis(c.spec()).run();
        assertEquals(c.expected(), r.status(), r.reason());
    }
}
