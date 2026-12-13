package javadiff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;

import static java.lang.Integer.*;
import static javadiff.Result.Status.*;
import static javadiff.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class ExtensionTest {
    private static final Path CLASSES = Path.of("build/classes/java/test");
    private static final String F = "javadiff.Fixtures#";

    private static Result compare(String a, String b, int arity, int min, int max, Result.Status expected) {
        var result = new Analysis(new Spec(CLASSES, F + a, F + b, arity, min, max, 10000)).run();
        assertEquals(expected, result.status(), result.reason());
        return result;
    }

    @ParameterizedTest
    @CsvSource({"multiply,2147483647,2147483645", "thirds,-7,-2", "remainder,-7,-1",
            "divNeg,-2147483648,-2147483648", "unsigned,-2,1", "signed,-7,-2", "invert,15,-16"})
    void signedArithmeticAndShiftDistances(String method, int input, int expected) {
        var result = compare(method, "zero", 1, input, input, DIFFERENT);
        assertEquals(expected, result.counterexample().oldValue());
        assertEquals(1, result.stats().confirmed);
    }

    @Test void callsAndBranchGuards() {
        compare("masked", "twice", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare("larger", "choose", 2, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare("call", "identity", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        var guarded = compare("guarded", "guardedCall", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        assertEquals(1, guarded.stats().calls);
        compare("dense", "denseIf", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare("recurse", "identity", 1, 0, 8, EQUIVALENT_IN_DOMAIN);
        var limited = compare("recurse", "identity", 1, 9, 9, UNKNOWN);
        assertTrue(limited.reason().contains("call depth"));
    }

    @Test void useLoopSummariesOnlyWhenSafe() {
        var result = compare("downThree", "zero", 1, 100, 100, DIFFERENT);
        assertEquals(-2, result.counterexample().oldValue());
        assertTrue(result.counterexample().oldTrace().get(0).contains("fall-through x 34"));
        assertEquals(1, result.stats().loopSummaries);
        var unsafe = compare("wraps", "identity", 1, MAX_VALUE - 1, MAX_VALUE - 1, UNKNOWN);
        assertEquals(0, unsafe.stats().loopSummaries);
        assertTrue(unsafe.reason().contains("back edge"));
        var changing = compare("movingBound", "midway", 2, -5, 5, EQUIVALENT_IN_DOMAIN);
        assertEquals(0, changing.stats().loopSummaries);
    }

    @Test void mergedTraceReconstructsTheChosenBits() {
        var r = new Analysis(new Spec(DEMO, RULES + "activeFlags", RULES + "skipTopBit",
                1, 0, 65535, 10000)).run();
        assertEquals(DIFFERENT, r.status(), r.reason());
        assertTrue(r.stats().merges >= 16);
        int mask = r.counterexample().input()[0];
        assertEquals(Integer.bitCount(mask), r.counterexample().oldValue());
        var decisions = r.counterexample().oldTrace().stream().filter(s -> s.contains(" IFEQ ")).toList();
        assertEquals(16, decisions.size());
        for (int i = 0; i < 16; i++) {
            assertTrue(decisions.get(i).endsWith((mask & (1 << i)) == 0 ? "jump" : "fall-through"));
        }
    }

    @Test void configurableLoopBudget(@TempDir Path dir) throws Exception {
        String[] args = {"--classes", CLASSES.toString(), "--old", F + "countdown", "--new", F + "zero",
                "--arity", "1", "--min", "1", "--max", "34", "--out", dir.toString(), "--max-unroll", "32"};
        assertEquals(3, Main.run(args));
        assertEquals(UNKNOWN, read(dir).status());
        args[args.length - 1] = "33";
        assertEquals(0, Main.run(args));
        assertEquals(EQUIVALENT_IN_DOMAIN, read(dir).status());
        args[args.length - 1] = "-1";
        assertEquals(2, Main.run(args));
        assertTrue(read(dir).reason().contains("--max-unroll"));
    }

    @Test void separateBuildsUseTheirOwnPrivateHelper(@TempDir Path dir) throws Exception {
        Path oldDir = dir.resolve("old"), newDir = dir.resolve("new");
        compile(oldDir, Path.of("versions/old/Pricing.java"), oldDir.toString());
        compile(newDir, Path.of("versions/new/Pricing.java"), newDir.toString());
        assertEquals(1, Main.run("--old-classes", oldDir.toString(), "--new-classes", newDir.toString(),
                "--old", "store.Pricing#quote", "--new", "store.Pricing#quote", "--arity", "2",
                "--min", "0", "--max", "50", "--out", dir.toString()));
        var r = read(dir);
        assertEquals(DIFFERENT, r.status());
        var w = r.counterexample();
        assertEquals(20, w.input()[1]);
        assertTrue(w.input()[0] > 0 && w.input()[0] <= 50);
        assertEquals(w.input()[0] * 3, w.oldValue());
        assertEquals(w.input()[0] * 4, w.newValue());
        assertTrue(w.oldTrace().stream().anyMatch(t -> t.contains("LOOKUPSWITCH case 20")));
        verifyGenerated(dir, r);
    }
}
