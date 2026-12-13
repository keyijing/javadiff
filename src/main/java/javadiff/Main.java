package javadiff;

import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static javadiff.Result.Status.*;

public final class Main {
    private static final String HELP = """
            Usage: javadiff --classes DIR --old "pkg.Class#method" --new "pkg.Class#method" --arity N
                            [--min INT] [--max INT] [--timeout-ms MS] [--out DIR]
            Compare public static int methods with 1-3 int arguments in a trusted class directory.
            Defaults: full signed int range, 10000 ms, build/diff. A candidate runs both classes in a JVM.
            Exit: 0 EQUIVALENT_IN_DOMAIN, 1 DIFFERENT, 2 ERROR, 3 UNKNOWN. --help shows this message.
            """;
    private static final Set<String> OPTIONS = Set.of("--classes", "--old", "--new", "--arity",
            "--min", "--max", "--timeout-ms", "--out");

    public static void main(String[] args) {
        System.exit(run(args));
    }

    static int run(String... args) {
        if (Arrays.asList(args).contains("--help")) {
            System.out.print(HELP);
            return 0;
        }
        try {
            int index = Arrays.asList(args).indexOf("--out");
            Path out = Path.of(index < 0 ? "build/diff" : value(args, index));
            Result result;
            try {
                Map<String, String> options = new HashMap<>();
                for (int i = 0; i < args.length; i += 2) {
                    String key = args[i];
                    if (!OPTIONS.contains(key)) throw new IllegalArgumentException("unknown option " + key);
                    if (options.put(key, value(args, i)) != null) throw new IllegalArgumentException("duplicate " + key);
                }
                for (String key : new String[]{"--classes", "--old", "--new", "--arity"}) {
                    if (!options.containsKey(key)) throw new IllegalArgumentException("missing " + key);
                }
                var spec = new Spec(options.get("--old"), options.get("--new"), number(options, "--arity", 0),
                        number(options, "--min", Integer.MIN_VALUE), number(options, "--max", Integer.MAX_VALUE),
                        number(options, "--timeout-ms", 10000));
                result = new Analysis(Path.of(options.get("--classes")), spec).run();
            } catch (IllegalArgumentException e) {
                result = new Result(ERROR, null, new Result.Stats(), e.getMessage(), null, null);
            }
            save(out, result);
            print(out, result);
            return result.status().exitCode;
        } catch (IOException | RuntimeException e) {
            System.err.println("ERROR: " + e);
            return ERROR.exitCode;
        }
    }

    private static String value(String[] args, int i) {
        if (i + 1 == args.length || args[i + 1].startsWith("--") || args[i + 1].isBlank()) {
            throw new IllegalArgumentException("missing value for " + args[i]);
        }
        return args[i + 1];
    }

    private static int number(Map<String, String> options, String key, int fallback) {
        if (!options.containsKey(key)) return fallback;
        try {
            return Integer.parseInt(options.get(key));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " expects a signed 32-bit integer");
        }
    }

    static void save(Path out, Result result) throws IOException {
        Files.createDirectories(out);
        for (String file : Regression.FILES) {
            Path test = out.resolve(file);
            if (!Files.exists(test)) continue;
            if (Files.readString(test).startsWith(Regression.HEADER)) Files.delete(test);
            else if (file.equals(result.testFile())) throw new IOException("refusing to overwrite " + test);
        }
        Path json = out.resolve("result.json");
        Files.deleteIfExists(json);
        if (result.status() == DIFFERENT) Files.writeString(out.resolve(result.testFile()), Regression.source(result));
        var gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
        Files.writeString(json, gson.toJson(result) + "\n");
    }

    private static void print(Path out, Result r) {
        var stream = r.status() == ERROR ? System.err : System.out;
        stream.println(r.status() + (r.reason() == null ? "" : ": " + r.reason()));
        Spec spec = r.comparison();
        if (spec != null) {
            stream.printf("%s vs %s | %d int(s) in [%d,%d]%n", spec.oldMethod(), spec.newMethod(),
                    spec.arity(), spec.min(), spec.max());
        }
        if (r.status() == EQUIVALENT_IN_DOMAIN) stream.println("Equal return values throughout this domain.");
        if (r.status() == DIFFERENT) {
            var w = r.counterexample();
            stream.printf("input=%s old=%d new=%d%n", Arrays.toString(w.input()), w.oldValue(), w.newValue());
            stream.println("old: " + String.join(" -> ", w.oldTrace()));
            stream.println("new: " + String.join(" -> ", w.newTrace()));
            stream.println("test: " + out.resolve(r.testFile()));
        }
        var s = r.stats();
        stream.printf("paths=%d/%d pairs=%d solverCalls=%d confirmed=%d/%d elapsed=%dms%n",
                s.oldPaths, s.newPaths, s.pairs, s.solverCalls, s.confirmed, s.candidates, s.elapsedMs);
    }
}
