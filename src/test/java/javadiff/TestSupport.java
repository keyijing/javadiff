package javadiff;

import com.google.gson.Gson;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import javax.tools.ToolProvider;
import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class TestSupport {
    static final Path DEMO = Path.of("build/demo");
    static final Path JUNIT = DEMO.resolve("junit.jar");
    static final String SHIPPING = "demo.Shipping#";
    static final String RULES = "demo.Rules#";
    static final String EXTENDED = "demo.ExtendedCases#";

    record ProcessResult(int exit, String output) {}

    static ProcessResult process(List<String> command) throws Exception {
        Path log = Files.createTempFile("javadiff-test-", ".log");
        try {
            var child = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTrue(child.waitFor(45, TimeUnit.SECONDS), () -> "process timeout: " + command);
                var encoding = Charset.forName(System.getProperty("native.encoding", "UTF-8"));
                return new ProcessResult(child.exitValue(), new String(Files.readAllBytes(log), encoding));
            } finally {
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        } finally {
            Files.deleteIfExists(log);
        }
    }

    static Result cli(Path out, Result.Status status, String oldName, String newName, String... extra)
            throws Exception {
        String bin = "build/install/javadiff/bin/javadiff";
        var command = new ArrayList<>(File.separatorChar == '\\'
                ? List.of("cmd.exe", "/d", "/c", bin.replace('/', '\\') + ".bat") : List.of(bin));
        command.addAll(List.of("--classes", DEMO.toString(), "--old", oldName, "--new", newName,
                "--arity", "1", "--out", out.toString()));
        command.addAll(List.of(extra));
        var run = process(command);
        assertEquals(status.exitCode, run.exit(), run.output());
        assertTrue(run.output().startsWith(status.name()), run.output());
        Result result = read(out);
        assertEquals(status, result.status());
        assertEquals(status == Result.Status.DIFFERENT, Files.exists(out.resolve(Regression.FILE)));
        return result;
    }

    static Result read(Path out) throws Exception {
        return new Gson().fromJson(Files.readString(out.resolve("result.json")), Result.class);
    }

    static void compile(Path dir, Path source, String classpath) throws Exception {
        Files.createDirectories(dir);
        int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g:none", "-encoding", "UTF-8",
                "--release", "17", "-classpath", classpath, "-d", dir.toString(), source.toString());
        assertEquals(0, exit, "javac " + source);
    }

    // Retain the method under test, its private helpers and the compiled JUnit class.
    // Swap the method body without recompiling the test or including the old entry point.
    static void verifyGenerated(Path out, Result result) throws Exception {
        Path dir = out.resolve("isolated");
        Spec spec = result.comparison();
        String oldSel = stripSig(spec.oldMethod());
        String newSel = stripSig(spec.newMethod());
        String[] target = newSel.split("#");
        String[] base = oldSel.split("#");
        assertEquals(base[0], target[0]);
        String classFile = target[0].replace('.', '/') + ".class";
        Path isolatedClass = dir.resolve(classFile);
        Files.createDirectories(isolatedClass.getParent());
        byte[] changedClass = Files.readAllBytes(Path.of(spec.newClasses()).resolve(classFile));
        byte[] baseClass = Files.readAllBytes(Path.of(spec.oldClasses()).resolve(classFile));
        String desc = spec.signature();
        installMethod(changedClass, target[1], target[1], desc, isolatedClass);
        compile(dir, out.resolve(result.testFile()), dir + File.pathSeparator + JUNIT);
        String testClass = target[0].substring(0, target[0].lastIndexOf('.') + 1)
                + result.testFile().replace(".java", "");
        var command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", JUNIT.toString(), "execute", "--class-path", dir.toString(), "--select-class", testClass,
                "--details=summary", "--disable-banner", "--disable-ansi-colors");
        ProcessResult changed = process(command);
        ValueType.Signature sig = ValueType.parseDescriptor(desc, true);
        int expectedTests = result.counterexamples() != null ? result.counterexamples().size() : 1;
        assertEquals(1, changed.exit, changed.output);
        var w = result.counterexample();
        boolean hasArrayDiff = w.arrayDiffs() != null && !w.arrayDiffs().isEmpty();
        if (!sig.isVoid() && !sig.ret().isArray() && !hasArrayDiff && expectedTests == 1) {
            assertTrue(changed.output.contains("expected: <" + w.oldValue() + "> but was: <" + w.newValue() + ">"),
                    changed.output);
        } else {
            assertTrue(changed.output.contains(expectedTests + " tests failed"), changed.output);
        }
        installMethod(baseClass, base[1], target[1], desc, isolatedClass);
        ProcessResult restored = process(command);
        assertEquals(0, restored.exit, restored.output);
        assertTrue(restored.output.contains(expectedTests + " tests successful"), restored.output);
    }

    private static String stripSig(String sel) {
        int p = sel.indexOf('(');
        return p < 0 ? sel : sel.substring(0, p);
    }

    private static void installMethod(byte[] bytes, String from, String to, String desc, Path file) throws Exception {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        node.methods.removeIf(m -> !(m.name.equals(from) && m.desc.equals(desc))
                && (m.access & org.objectweb.asm.Opcodes.ACC_PRIVATE) == 0);
        node.methods.stream().filter(m -> m.name.equals(from) && m.desc.equals(desc))
                .findFirst().orElseThrow().name = to;
        var writer = new ClassWriter(0);
        node.accept(writer);
        Files.write(file, writer.toByteArray());
    }
}
