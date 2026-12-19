package javadiff;

import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.*;

/**
 * Reusable isolated child-JVM replay worker.
 * Each replay runs both versions inside fresh URLClassLoaders with cloned array arguments,
 * and forcible process termination protects against blocked class initializers or infinite loops.
 */
final class Replay {
    private static final ExecutorService READER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "javadiff-replay-reader");
        t.setDaemon(true);
        return t;
    });

    private static Process worker;
    private static BufferedWriter workerIn;
    private static BufferedReader workerOut;
    private static Path workerErr;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(Replay::shutdownQuietly, "javadiff-replay-shutdown"));
    }

    static synchronized Object[] run(Spec spec, ValueType.Signature sig, Object[] input, int timeoutMs)
            throws Exception {
        ensureWorker();
        var sb = new StringBuilder();
        appendField(sb, spec.oldClasses());
        appendField(sb, stripInlineSig(spec.oldMethod()));
        appendField(sb, spec.newClasses());
        appendField(sb, stripInlineSig(spec.newMethod()));
        appendField(sb, sig.descriptor());
        List<ValueType> paramTypes = sig.params();
        for (int i = 0; i < paramTypes.size(); i++) {
            appendField(sb, paramTypes.get(i).format(input[i]));
        }
        String line;
        try {
            workerIn.write(sb.toString());
            workerIn.newLine();
            workerIn.flush();
            Future<String> future = READER.submit(() -> workerOut.readLine());
            try {
                line = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                destroyWorker();
                throw new IOException("JVM timeout after " + timeoutMs + " ms");
            } catch (ExecutionException e) {
                destroyWorker();
                throw new IOException("replay worker read failed: " + e.getCause());
            }
        } catch (IOException e) {
            destroyWorker();
            throw e;
        }
        if (line == null) {
            String err = readStderrTail();
            destroyWorker();
            throw new IOException("JVM worker exited unexpectedly" + (err.isEmpty() ? "" : ": " + err));
        }
        String[] parts = line.split("\t", -1);
        if (parts.length < 2) {
            destroyWorker();
            throw new IOException("malformed replay response: " + line);
        }
        if (parts[0].equals("ERR")) {
            throw new IOException(dec(parts[1]));
        }
        int arrayCount = (int) paramTypes.stream().filter(ValueType::isArray).count();
        int expectedParts = 3 + 2 * arrayCount;
        if (!parts[0].equals("OK") || parts.length != expectedParts) {
            destroyWorker();
            throw new IOException("unexpected replay response: " + line);
        }
        var res = new Object[2 + 2 * arrayCount];
        ValueType ret = sig.ret();
        res[0] = ret == null ? null : ret.parseValue(dec(parts[1]));
        res[1] = ret == null ? null : ret.parseValue(dec(parts[2]));
        int idx = 2, p = 3;
        for (ValueType pt : paramTypes) {
            if (pt.isArray()) {
                res[idx++] = pt.parseValue(dec(parts[p++]));
                res[idx++] = pt.parseValue(dec(parts[p++]));
            }
        }
        return res;
    }

    private static void ensureWorker() throws Exception {
        if (worker != null && worker.isAlive()) return;
        destroyWorker();
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path tool = Path.of(Replay.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        workerErr = Files.createTempFile("javadiff-replay-", ".err");
        worker = new ProcessBuilder(java.toString(), "-cp", tool.toString(), Replay.class.getName())
                .redirectError(workerErr.toFile())
                .start();
        workerIn = new BufferedWriter(new OutputStreamWriter(worker.getOutputStream(), StandardCharsets.UTF_8));
        workerOut = new BufferedReader(new InputStreamReader(worker.getInputStream(), StandardCharsets.UTF_8));
    }

    private static void destroyWorker() {
        Process p = worker;
        worker = null;
        workerIn = null;
        workerOut = null;
        if (p != null) {
            try {
                if (p.isAlive()) p.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Path err = workerErr;
        workerErr = null;
        if (err != null) {
            try { Files.deleteIfExists(err); } catch (IOException ignored) {}
        }
    }

    private static String readStderrTail() {
        if (workerErr == null) return "";
        try {
            String s = Files.readString(workerErr).trim();
            return s.length() > 400 ? s.substring(s.length() - 400) : s;
        } catch (IOException e) {
            return "";
        }
    }

    private static void shutdownQuietly() {
        synchronized (Replay.class) {
            destroyWorker();
        }
    }

    private static String stripInlineSig(String selector) {
        int paren = selector.indexOf('(');
        return paren < 0 ? selector : selector.substring(0, paren);
    }

    private static void appendField(StringBuilder sb, String s) {
        if (sb.length() > 0) sb.append('\t');
        sb.append(enc(s));
    }

    private static String enc(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String dec(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws IOException {
        PrintStream proto = System.out;
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        // Isolate target method stdout/stderr from the wire protocol.
        PrintStream sink = new PrintStream(OutputStream.nullOutputStream());
        System.setOut(sink);
        System.setErr(sink);
        URLConnection.setDefaultUseCaches("jar", false);

        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty()) continue;
            try {
                String[] f = line.split("\t", -1);
                String oldCp = dec(f[0]), oldSel = dec(f[1]);
                String newCp = dec(f[2]), newSel = dec(f[3]);
                ValueType.Signature sig = ValueType.parseDescriptor(dec(f[4]), true);
                List<ValueType> paramTypes = sig.params();
                var parsed = new Object[paramTypes.size()];
                for (int i = 0; i < paramTypes.size(); i++) {
                    parsed[i] = paramTypes.get(i).parseValue(dec(f[5 + i]));
                }
                Object[] oldArgs = cloneArgs(paramTypes, parsed);
                Object[] newArgs = cloneArgs(paramTypes, parsed);
                Object oldVal = invoke(oldCp, oldSel, sig, oldArgs);
                Object newVal = invoke(newCp, newSel, sig, newArgs);
                var out = new StringBuilder("OK\t");
                out.append(enc(sig.isVoid() ? "void" : sig.ret().format(oldVal))).append('\t');
                out.append(enc(sig.isVoid() ? "void" : sig.ret().format(newVal)));
                for (int i = 0; i < paramTypes.size(); i++) {
                    if (paramTypes.get(i).isArray()) {
                        out.append('\t').append(enc(paramTypes.get(i).format(oldArgs[i])));
                        out.append('\t').append(enc(paramTypes.get(i).format(newArgs[i])));
                    }
                }
                proto.println(out);
                proto.flush();
            } catch (Throwable t) {
                while (t.getCause() != null && (t instanceof InvocationTargetException
                        || t instanceof ExceptionInInitializerError)) {
                    t = t.getCause();
                }
                proto.println("ERR\t" + enc(t.toString()));
                proto.flush();
            }
        }
    }

    private static Object[] cloneArgs(List<ValueType> types, Object[] args) {
        var copy = new Object[args.length];
        for (int i = 0; i < args.length; i++) copy[i] = types.get(i).cloneValue(args[i]);
        return copy;
    }

    private static Object invoke(String classpath, String selector, ValueType.Signature sig, Object[] input)
            throws ReflectiveOperationException, IOException {
        String[] parts = selector.split("#");
        Class<?>[] paramClasses = sig.params().stream().map(t -> t.javaClass).toArray(Class<?>[]::new);
        String[] entries = classpath.split(java.util.regex.Pattern.quote(File.pathSeparator));
        var urls = new java.net.URL[entries.length];
        for (int i = 0; i < entries.length; i++) urls[i] = Path.of(entries[i].trim()).toUri().toURL();
        try (var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
            return loader.loadClass(parts[0]).getDeclaredMethod(parts[1], paramClasses).invoke(null, input);
        }
    }
}
