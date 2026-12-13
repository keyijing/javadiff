package javadiff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static javadiff.Result.Status.*;
import static javadiff.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class CliTest {
    @TempDir Path out;

    @Test void t01AndT12_shippingRegressionFailsThenPasses() throws Exception {
        Result result = cli(out, DIFFERENT, SHIPPING + "feeOld", SHIPPING + "feeNew",
                "--min", "0", "--max", "200", "--timeout-ms", "10000");
        var w = result.counterexample();
        assertArrayEquals(new int[]{100}, w.input());
        assertEquals(0, w.oldValue());
        assertEquals(8, w.newValue());
        assertTrue(w.oldTrace().get(0).contains("line 5"));
        assertTrue(w.newTrace().get(0).endsWith("jump"));
        assertTrue(w.oldTrace().get(0).endsWith("fall-through"));
        assertEquals(1, result.stats().confirmed);
        verifyGenerated(out, result);
    }

    @Test void t02AndT13_fullDomainReuse() throws Exception {
        Files.writeString(out.resolve("keep.txt"), "user data");
        cli(out, DIFFERENT, SHIPPING + "feeOld", SHIPPING + "feeNew", "--min", "0", "--max", "200");
        Result r = cli(out, EQUIVALENT_IN_DOMAIN, SHIPPING + "feeOld", SHIPPING + "feeRewrite");
        assertEquals(Integer.MIN_VALUE, r.comparison().min());
        assertEquals(Integer.MAX_VALUE, r.comparison().max());
        assertEquals(4, r.stats().pairs);
        assertEquals(0, r.stats().candidates);
        assertNull(r.counterexample());
        assertNull(r.testFile());
        assertEquals("user data", Files.readString(out.resolve("keep.txt")));
    }

    @Test void t06_integerOverflow() throws Exception {
        Result r = cli(out, DIFFERENT, RULES + "grows", RULES + "always");
        assertArrayEquals(new int[]{Integer.MAX_VALUE}, r.counterexample().input());
        assertEquals(0, r.counterexample().oldValue());
        assertEquals(1, r.counterexample().newValue());
    }

    @Test void t11_invalidArguments() throws Exception {
        assertTrue(cli(out, ERROR, SHIPPING + "missing", SHIPPING + "feeNew").reason().contains("not found"));
        error("public static int", "feeOld", "feeNew", "2", "0", "100", "10000");
        error("--min", "feeOld", "feeNew", "1", "100", "99", "10000");
        error("--timeout-ms", "feeOld", "feeNew", "1", "0", "200", "0");
        error("--timeout-ms", "feeOld", "feeNew", "1", "0", "200", "-5");
        error("--arity", "feeOld", "feeNew", "4", "0", "1", "10");
        error("--max", "feeOld", "feeNew", "1", "0", "2147483648", "10");
        error("different methods", "feeOld", "feeOld", "1", "0", "1", "10");
        assertEquals(2, Main.run("--classes", out.resolve("absent").toString(), "--arity", "1",
                "--old", "A#a", "--new", "A#b", "--out", out.toString()));
        assertTrue(read(out).reason().contains("--classes"));
        assertEquals(2, Main.run("--invalid", "--out", out.toString()));
        assertEquals(2, Main.run("--out", out.toString(), "--arity"));
        assertEquals(0, Main.run("--help"));
    }

    private void error(String reason, String a, String b, String n, String min, String max, String timeout)
            throws Exception {
        assertEquals(2, Main.run("--classes", DEMO.toString(), "--old", SHIPPING + a, "--new", SHIPPING + b,
                "--arity", n, "--min", min, "--max", max, "--timeout-ms", timeout, "--out", out.toString()));
        var r = read(out);
        assertEquals(ERROR, r.status());
        assertTrue(r.reason().contains(reason), r.reason());
        assertFalse(Files.exists(out.resolve(Regression.FILE)));
    }
}
