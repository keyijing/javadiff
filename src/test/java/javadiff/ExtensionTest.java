package javadiff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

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

    private static Result compareSig(Path cp, String a, String b, String sig, Result.Status expected) {
        var spec = new Spec(cp.toString(), cp.toString(), a, b, sig, -1, 0, 0, null,
                10000, Spec.DEFAULT_UNROLL, 6, 1, false, false);
        var result = new Analysis(spec).run();
        assertEquals(expected, result.status(), result.reason());
        return result;
    }

    @ParameterizedTest
    @CsvSource({"multiply,2147483647,2147483645", "thirds,-7,-2", "remainder,-7,-1",
            "divNeg,-2147483648,-2147483648", "unsigned,-2,1", "signed,-7,-2", "invert,15,-16"})
    void signedArithmeticAndShiftDistances(String method, int input, int expected) {
        var result = compare(method, "zero", 1, input, input, DIFFERENT);
        assertEquals(expected, result.counterexample().intOld());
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

    @Test void builtinJdkPureFunctions() {
        compare("absBuiltin", "absManual", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare("clzBuiltin", "clzZero", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        compare("ctzBuiltin", "ctzAlt", 1, MIN_VALUE, MAX_VALUE, EQUIVALENT_IN_DOMAIN);
        var r = new Analysis(new Spec(CLASSES.toString(), DEMO.toString(), F + "bitCountBuiltin",
                RULES + "activeFlags", "(I)I", -1, 0, 65535, null, 10000, 32, 0, 1, true, true)).run();
        assertEquals(EQUIVALENT_IN_DOMAIN, r.status(), r.reason());
    }

    @Test void useLoopSummariesOnlyWhenSafe() {
        var result = compare("downThree", "zero", 1, 100, 100, DIFFERENT);
        assertEquals(-2, result.counterexample().intOld());
        assertTrue(result.counterexample().oldTrace().get(0).contains("fall-through x 34"));
        assertEquals(1, result.stats().loopSummaries);
        var unsafe = compare("wraps", "identity", 1, MAX_VALUE - 1, MAX_VALUE - 1, UNKNOWN);
        assertEquals(0, unsafe.stats().loopSummaries);
        assertTrue(unsafe.reason().contains("back edge"));
        var unsafeInc = compare("wrapsInclusive", "identity", 1, MAX_VALUE, MAX_VALUE, UNKNOWN);
        assertEquals(0, unsafeInc.stats().loopSummaries);
        assertTrue(unsafeInc.reason().contains("back edge"));
        var changing = compare("movingBound", "midway", 2, -5, 5, EQUIVALENT_IN_DOMAIN);
        assertEquals(0, changing.stats().loopSummaries);
        // Inclusive bound + symbolic step summary
        var accum = new Analysis(new Spec(DEMO, EXTENDED + "linearAccum", EXTENDED + "closedAccum",
                3, 0, 1_000_000, 10000)).run();
        assertEquals(EQUIVALENT_IN_DOMAIN, accum.status(), accum.reason());
        assertEquals(1, accum.stats().loopSummaries);
    }

    @Test void constantPruningReducesSolverCalls() {
        var r = new Analysis(new Spec(DEMO, RULES + "activeFlags", RULES + "skipTopBit",
                1, 0, 65535, 10000)).run();
        assertEquals(DIFFERENT, r.status(), r.reason());
        assertTrue(r.stats().merges >= 16);
        assertTrue(r.stats().skippedSolverCalls > 30, "expected constant-condition pruning");
        int mask = r.counterexample().intInput()[0];
        assertEquals(Integer.bitCount(mask), r.counterexample().intOld());
        var decisions = r.counterexample().oldTrace().stream().filter(s -> s.contains(" IFEQ ")).toList();
        assertEquals(16, decisions.size());
        for (int i = 0; i < 16; i++) {
            assertTrue(decisions.get(i).endsWith((mask & (1 << i)) == 0 ? "jump" : "fall-through"));
        }
    }

    @Test void longAndSubWordTypes(@TempDir Path dir) throws Exception {
        compareSig(CLASSES, F + "longShiftA", F + "longShiftB", "(long)long", EQUIVALENT_IN_DOMAIN);
        var neg = compareSig(CLASSES, F + "longNegA", F + "longNegB", null, DIFFERENT);
        assertEquals(Long.toString(Long.MIN_VALUE), neg.counterexample().input().get(0));
        assertEquals(Long.toString(Long.MIN_VALUE), neg.counterexample().oldValue());
        assertEquals(Long.toString(Long.MAX_VALUE), neg.counterexample().newValue());
        Main.save(dir, neg);
        compile(dir, dir.resolve(neg.testFile()), CLASSES + java.io.File.pathSeparator + JUNIT);

        compareSig(CLASSES, F + "narrowA", F + "narrowB", "(int)short", EQUIVALENT_IN_DOMAIN);
        compareSig(DEMO, EXTENDED + "safeAddLong", EXTENDED + "xorAddLong", null, EQUIVALENT_IN_DOMAIN);
        compareSig(DEMO, EXTENDED + "validAsciiHeader", EXTENDED + "rewriteAsciiHeader", null, EQUIVALENT_IN_DOMAIN);
    }

    @Test void arraySemanticsAliasingAndRegression(@TempDir Path dir) throws Exception {
        compareSig(CLASSES, F + "aliasWriteA", F + "aliasWriteMutEq", null, EQUIVALENT_IN_DOMAIN);
        compareSig(CLASSES, F + "conditionalArrayStoreA", F + "conditionalArrayStoreEq", null, EQUIVALENT_IN_DOMAIN);
        compareSig(CLASSES, F + "byteArrFlipA", F + "byteArrFlipB", null, EQUIVALENT_IN_DOMAIN);
        compareSig(CLASSES, F + "boolNotA", F + "boolNotB", null, EQUIVALENT_IN_DOMAIN);
        // Potential out-of-bounds read blocks EQUIVALENT_IN_DOMAIN
        var oob = compareSig(CLASSES, F + "guardedArrayRead", F + "unsafeArrayRead", null, UNKNOWN);
        assertTrue(oob.reason().contains("out of bounds"), oob.reason());

        // Array-returning counterexample with assertArrayEquals JUnit verification
        assertEquals(1, Main.run("--classes", DEMO.toString(),
                "--old", EXTENDED + "reverseCopy", "--new", EXTENDED + "brokenReverse",
                "--max-array-len", "5", "--out", dir.toString()));
        var r = read(dir);
        assertEquals(DIFFERENT, r.status());
        verifyGenerated(dir, r);
    }

    @Test void inputArrayMutationWithSameReturnValue(@TempDir Path dir) throws Exception {
        // Same int return value, but aliasWriteA mutates a[0] in place while aliasWriteB does not.
        Path out1 = dir.resolve("alias");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "aliasWriteA", "--new", F + "aliasWriteB",
                "--max-array-len", "4", "--out", out1.toString()));
        var r1 = read(out1);
        assertEquals(DIFFERENT, r1.status());
        var w1 = r1.counterexample();
        assertEquals(w1.oldValue(), w1.newValue());
        assertNotNull(w1.arrayDiffs());
        assertEquals(1, w1.arrayDiffs().size());
        assertEquals(0, w1.arrayDiffs().get(0).paramIndex());
        verifyGenerated(out1, r1);

        // Conditional in-place mutation on one of two input arrays with equal return value.
        Path out2 = dir.resolve("cond");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "conditionalArrayStoreA", "--new", F + "conditionalArrayStoreB",
                "--max-array-len", "3", "--out", out2.toString()));
        var r2 = read(out2);
        assertEquals(DIFFERENT, r2.status());
        assertEquals(r2.counterexample().oldValue(), r2.counterexample().newValue());
        assertNotNull(r2.counterexample().arrayDiffs());
        verifyGenerated(out2, r2);
    }

    @Test void voidEntryMethodsWithArrayParameters(@TempDir Path dir) throws Exception {
        // Equivalent in-place reversal (via private void swap helper vs inline loop)
        compareSig(CLASSES, F + "reverseInPlace", F + "directReverseInPlace", "(int[])void", EQUIVALENT_IN_DOMAIN);
        compareSig(CLASSES, F + "reverseInPlace", F + "directReverseInPlace", "([I)V", EQUIVALENT_IN_DOMAIN);

        // Buggy in-place reversal detected and verified with standalone JUnit 5 test
        Path revOut = dir.resolve("rev");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "reverseInPlace", "--new", F + "brokenReverseInPlace",
                "--max-array-len", "5", "--out", revOut.toString()));
        var rev = read(revOut);
        assertEquals(DIFFERENT, rev.status());
        assertEquals("void", rev.counterexample().oldValue());
        assertEquals("void", rev.counterexample().newValue());
        assertEquals(1, rev.counterexample().arrayDiffs().size());
        verifyGenerated(revOut, rev);

        // Multi-witness void entry with --sig "(int[],int)void"
        Path clampOut = dir.resolve("clamp");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "clampInPlace", "--new", F + "brokenClampInPlace",
                "--sig", "(int[],int)void", "--min", "0", "--max", "10",
                "--max-array-len", "3", "--max-witnesses", "2", "--out", clampOut.toString()));
        var clamp = read(clampOut);
        assertEquals(DIFFERENT, clamp.status());
        assertEquals(2, clamp.counterexamples().size());
        assertEquals(2, clamp.counterexamples().stream().map(Result.Witness::input).distinct().count());
        verifyGenerated(clampOut, clamp);

        // Sub-word byte[] in-place void method (equivalent and different)
        compareSig(CLASSES, F + "flipBytesInPlace", F + "flipBytesInPlaceEq", null, EQUIVALENT_IN_DOMAIN);
        Path byteOut = dir.resolve("byte");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "flipBytesInPlace", "--new", F + "flipBytesInPlaceBug",
                "--max-array-len", "4", "--out", byteOut.toString()));
        verifyGenerated(byteOut, read(byteOut));

        // Multiple mutated array parameters in one void method
        Path multiArrOut = dir.resolve("swap2");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "swapFirstTwoArrays", "--new", F + "brokenSwapFirstTwoArrays",
                "--max-array-len", "3", "--out", multiArrOut.toString()));
        var swap2 = read(multiArrOut);
        assertEquals(DIFFERENT, swap2.status());
        assertEquals(1, swap2.counterexample().arrayDiffs().size()); // arg[1] differs (b[0] overwritten with b[0])
        assertEquals(1, swap2.counterexample().arrayDiffs().get(0).paramIndex());
        verifyGenerated(multiArrOut, swap2);

        // Void entry method without any array parameter must be rejected as ERROR
        compareSig(CLASSES, F + "voidNoArrayA", F + "voidNoArrayB", null, ERROR);
        compareSig(CLASSES, F + "voidNoArrayA", F + "voidNoArrayB", "(int)void", ERROR);
    }

    @Test void arrayMutationEdgeCases(@TempDir Path dir) throws Exception {
        // Both input arrays mutated differently -> 2 ArrayDiff entries and 2 assertArrayEquals checks
        Path bothOut = dir.resolve("both");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "mutateBothOld", "--new", F + "mutateBothNew",
                "--max-array-len", "2", "--out", bothOut.toString()));
        var both = read(bothOut);
        assertEquals(DIFFERENT, both.status());
        assertEquals(2, both.counterexample().arrayDiffs().size());
        verifyGenerated(bothOut, both);

        // OOB write risk on void method must block EQUIVALENT_IN_DOMAIN
        var unsafe = compareSig(CLASSES, F + "safeSetZero", F + "unsafeSetZero", null, UNKNOWN);
        assertTrue(unsafe.reason().contains("out of bounds"), unsafe.reason());

        // Read-only void methods over array are equivalent
        compareSig(CLASSES, F + "noopArrA", F + "noopArrB", null, EQUIVALENT_IN_DOMAIN);

        // Identical returned int[] copy, but new version corrupts input array in place
        Path corruptOut = dir.resolve("corrupt");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "copyOnly", "--new", F + "copyAndCorruptInput",
                "--max-array-len", "4", "--out", corruptOut.toString()));
        var corrupt = read(corruptOut);
        assertEquals(DIFFERENT, corrupt.status());
        assertEquals(corrupt.counterexample().oldValue(), corrupt.counterexample().newValue());
        assertEquals(1, corrupt.counterexample().arrayDiffs().size());
        verifyGenerated(corruptOut, corrupt);
    }

    @Test void engineeringFeaturesAutoSigDomainsMultiWitnessAndJar(@TempDir Path dir) throws Exception {
        // 0-arity and 4-arity support via auto signature resolution
        compareSig(CLASSES, F + "zeroArityA", F + "zeroArityB", null, DIFFERENT);
        compareSig(CLASSES, F + "fourArityA", F + "fourArityB", null, EQUIVALENT_IN_DOMAIN);

        // Per-parameter --domains and inline signature selector
        Path domOut = dir.resolve("dom");
        assertEquals(1, Main.run("--classes", DEMO.toString(),
                "--old", RULES + "inRange(int,int)", "--new", RULES + "exclusive(int,int)",
                "--domains", "50..60,55..70", "--out", domOut.toString()));
        var dr = read(domOut);
        assertEquals(DIFFERENT, dr.status());
        int[] din = dr.counterexample().intInput();
        assertTrue(din[0] >= 55 && din[0] <= 60 && din[0] == din[1]);

        // --max-witnesses 3 produces 3 distinct verified JUnit @Test methods
        Path multiOut = dir.resolve("multi");
        assertEquals(1, Main.run("--classes", DEMO.toString(),
                "--old", RULES + "inRange", "--new", RULES + "exclusive",
                "--min", "0", "--max", "20", "--max-witnesses", "3", "--out", multiOut.toString()));
        var mr = read(multiOut);
        assertEquals(DIFFERENT, mr.status());
        assertEquals(3, mr.counterexamples().size());
        assertEquals(3, mr.counterexamples().stream().map(Result.Witness::input).distinct().count());
        verifyGenerated(multiOut, mr);

        // .jar classpath support
        Path jar = dir.resolve("demo.jar");
        try (var jos = new JarOutputStream(Files.newOutputStream(jar))) {
            jos.putNextEntry(new JarEntry("demo/Shipping.class"));
            jos.write(Files.readAllBytes(DEMO.resolve("demo/Shipping.class")));
            jos.closeEntry();
        }
        Path jarOut = dir.resolve("jar");
        assertEquals(1, Main.run("--classes", jar.toString(),
                "--old", SHIPPING + "feeOld", "--new", SHIPPING + "feeNew",
                "--min", "0", "--max", "200", "--out", jarOut.toString()));
        assertEquals(DIFFERENT, read(jarOut).status());
        assertArrayEquals(new int[]{100}, read(jarOut).counterexample().intInput());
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
        compile(oldDir, Path.of("examples/versions/old/store/Pricing.java"), oldDir.toString());
        compile(newDir, Path.of("examples/versions/new/store/Pricing.java"), newDir.toString());
        assertEquals(1, Main.run("--old-classes", oldDir.toString(), "--new-classes", newDir.toString(),
                "--old", "store.Pricing#quote", "--new", "store.Pricing#quote", "--arity", "2",
                "--min", "0", "--max", "50", "--out", dir.toString()));
        var r = read(dir);
        assertEquals(DIFFERENT, r.status());
        var w = r.counterexample();
        int[] in = w.intInput();
        assertEquals(20, in[1]);
        assertTrue(in[0] > 0 && in[0] <= 50);
        assertEquals(in[0] * 3, w.intOld());
        assertEquals(in[0] * 4, w.intNew());
        assertTrue(w.oldTrace().stream().anyMatch(t -> t.contains("LOOKUPSWITCH case 20")));
        verifyGenerated(dir, r);
    }

    @Test void flatPointsToMapAcrossLoop(@TempDir Path dir) throws Exception {
        var eqSpec = new Spec(CLASSES.toString(), CLASSES.toString(), F + "loopPointerSwitchOld", F + "loopPointerSwitchEq",
                null, -1, 0, 63, null, 5000, 32, 2, 1, false, false);
        assertEquals(EQUIVALENT_IN_DOMAIN, new Analysis(eqSpec, Analysis.ArrayMode.ARRAY_THEORY).run().status());
        assertEquals(EQUIVALENT_IN_DOMAIN, new Analysis(eqSpec, Analysis.ArrayMode.ARRAY_BLASTING).run().status());
        assertEquals(EQUIVALENT_IN_DOMAIN, new Analysis(eqSpec, Analysis.ArrayMode.AUTO).run().status());

        Path bugOut = dir.resolve("ptr-bug");
        assertEquals(1, Main.run("--classes", CLASSES.toString(),
                "--old", F + "loopPointerSwitchOld", "--new", F + "loopPointerSwitchBug",
                "--max-array-len", "2", "--out", bugOut.toString()));
        var bugRes = read(bugOut);
        assertEquals(DIFFERENT, bugRes.status());
        verifyGenerated(bugOut, bugRes);
    }

    @Test void arrayTheoryAndArrayBlastingModes() {
        // Length tuple enumeration is complete and sorted by non-decreasing total length
        var tuples = Analysis.enumerateLengthTuples(2, 2);
        assertEquals(9, tuples.size());
        int prevSum = -1;
        for (int[] t : tuples) {
            int sum = t[0] + t[1];
            assertTrue(sum >= prevSum);
            prevSum = sum;
        }
        assertArrayEquals(new int[]{0, 0}, tuples.get(0));
        assertArrayEquals(new int[]{2, 2}, tuples.get(tuples.size() - 1));

        // Pure QF_ABV, pure QF_BV Array Blasting, and two-stage AUTO agree across single-array and multi-array cases
        var swapEq = new Spec(DEMO.toString(), DEMO.toString(),
                "demo.ArrayMutationCases#swapPrefix", "demo.ArrayMutationCases#swapPrefixXor",
                "([I[I)I", -1, Integer.MIN_VALUE, Integer.MAX_VALUE, null, 5000, 32, 3, 1, false, false);
        for (var mode : Analysis.ArrayMode.values()) {
            assertEquals(EQUIVALENT_IN_DOMAIN, new Analysis(swapEq, mode).run().status(), "mode=" + mode);
        }

        // Array Blasting & two-stage AUTO even prove insertionSort == bubbleSort at maxArrayLen=4
        var sort4 = new Spec(DEMO.toString(), DEMO.toString(),
                "demo.ArrayMutationCases#insertionSort", "demo.ArrayMutationCases#bubbleSort",
                "([I)V", -1, Integer.MIN_VALUE, Integer.MAX_VALUE, null, 5000, 32, 4, 1, false, false);
        assertEquals(EQUIVALENT_IN_DOMAIN, new Analysis(sort4, Analysis.ArrayMode.ARRAY_BLASTING).run().status());
        assertEquals(EQUIVALENT_IN_DOMAIN, new Analysis(sort4, Analysis.ArrayMode.AUTO).run().status());
    }
}
