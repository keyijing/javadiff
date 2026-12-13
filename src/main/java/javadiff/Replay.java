package javadiff;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A separate JVM lets us stop a blocked class initializer and isolate the target class path. */
final class Replay {
    static int[] run(Path classes, Spec spec, int[] input, int timeoutMs) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path tool = Path.of(Replay.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path reply = Files.createTempFile("javadiff-", ".txt");
        try {
            var command = new ArrayList<>(List.of(java.toString(), "-cp", tool.toString(),
                    Replay.class.getName(), reply.toString(), classes.toAbsolutePath().toString(),
                    spec.oldMethod(), spec.newMethod()));
            for (int x : input) command.add(Integer.toString(x));
            Process child = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!child.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    throw new IOException("JVM timeout after " + timeoutMs + " ms");
                }
                String text = Files.readString(reply);
                if (child.exitValue() != 0 || text.isEmpty()) {
                    throw new IOException("JVM exit " + child.exitValue() + ": " + text);
                }
                return Arrays.stream(text.split(" ")).mapToInt(Integer::parseInt).toArray();
            } finally {
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        } finally {
            Files.deleteIfExists(reply);
        }
    }

    public static void main(String[] args) throws IOException {
        Path reply = Path.of(args[0]);
        try (var loader = new URLClassLoader(new URL[]{Path.of(args[1]).toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Object[] input = Arrays.stream(args, 4, args.length).map(Integer::valueOf).toArray();
            int oldValue = invoke(loader, args[2], input);
            int newValue = invoke(loader, args[3], input);
            Files.writeString(reply, oldValue + " " + newValue);
        } catch (Throwable t) {
            while (t.getCause() != null && (t instanceof InvocationTargetException
                    || t instanceof ExceptionInInitializerError)) t = t.getCause();
            Files.writeString(reply, t.toString());
            System.exit(1);
        }
    }

    private static int invoke(ClassLoader loader, String selector, Object[] input)
            throws ReflectiveOperationException {
        String[] parts = selector.split("#");
        Class<?>[] ints = new Class<?>[input.length];
        Arrays.fill(ints, int.class);
        return (int) loader.loadClass(parts[0]).getDeclaredMethod(parts[1], ints).invoke(null, input);
    }
}
