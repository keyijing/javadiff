package javadiff;

import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static javadiff.Result.Status.*;

public final class Main {
    private static final String HELP = """
            Usage: javadiff --old "pkg.Class#method[(types)]" --new "pkg.Class#method[(types)]"
                            (--classes PATH | --old-classes PATH --new-classes PATH)
                            [--sig SIG | --arity N] [--min INT64 --max INT64 | --domains R1,R2,...]
                            [--max-array-len N] [--max-witnesses N] [--timeout-ms MS] [--max-unroll N] [--out DIR]
            Compare public static methods over int/long/boolean/byte/short/char and 1D primitive arrays.
            Classpath entries may be directories or .jar files separated by the OS path separator.
            Defaults: auto-resolve unique signature, full type range, 10000 ms, 32 back edges,
                      array len <= 8, 1 witness, build/diff. Candidates run in an isolated child JVM.
            Exit: 0 EQUIVALENT_IN_DOMAIN, 1 DIFFERENT, 2 ERROR, 3 UNKNOWN. --help shows this message.
            """;
    private static final Set<String> OPTIONS = Set.of(
            "--classes", "--old-classes", "--new-classes", "--old", "--new",
            "--arity", "--sig", "--min", "--max", "--domains",
            "--timeout-ms", "--max-unroll", "--max-array-len", "--max-witnesses", "--out");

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
                for (String key : new String[]{"--old", "--new"}) {
                    if (!options.containsKey(key)) throw new IllegalArgumentException("missing " + key);
                }
                String shared = options.get("--classes");
                String oldDir = options.getOrDefault("--old-classes", shared);
                String newDir = options.getOrDefault("--new-classes", shared);
                if (oldDir == null || newDir == null || shared != null && (options.containsKey("--old-classes")
                        || options.containsKey("--new-classes"))) {
                    throw new IllegalArgumentException("use either --classes or both --old-classes and --new-classes");
                }
                boolean hasMin = options.containsKey("--min");
                boolean hasMax = options.containsKey("--max");
                long min = hasMin ? Domain.parseLong(options.get("--min"), "--min") : 0L;
                long max = hasMax ? Domain.parseLong(options.get("--max"), "--max") : 0L;
                var spec = new Spec(oldDir, newDir, options.get("--old"), options.get("--new"),
                        options.get("--sig"),
                        options.containsKey("--arity") ? number(options, "--arity", -1) : -1,
                        min, max, options.get("--domains"),
                        number(options, "--timeout-ms", 10000),
                        number(options, "--max-unroll", Spec.DEFAULT_UNROLL),
                        number(options, "--max-array-len", Spec.DEFAULT_ARRAY_LEN),
                        number(options, "--max-witnesses", Spec.DEFAULT_WITNESSES),
                        hasMin, hasMax);
                result = new Analysis(spec).run();
            } catch (IllegalArgumentException e) {
                result = new Result(ERROR, null, new Result.Stats(), e.getMessage(), null, null, null);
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
            if (!spec.oldClasses().equals(spec.newClasses())) {
                stream.println("classes: " + spec.oldClasses() + " vs " + spec.newClasses());
            }
            String domDesc = spec.domains() != null ? "domains=[" + spec.domains() + "]"
                    : "[" + spec.min() + "," + spec.max() + "]";
            String sigDesc = spec.signature() != null ? spec.signature() : spec.arity() + " arg(s)";
            stream.printf("%s vs %s | %s in %s%n", spec.oldMethod(), spec.newMethod(), sigDesc, domDesc);
        }
        if (r.status() == EQUIVALENT_IN_DOMAIN) stream.println("Equal behavior throughout this domain.");
        if (r.status() == DIFFERENT) {
            List<Result.Witness> list = r.counterexamples() != null && !r.counterexamples().isEmpty()
                    ? r.counterexamples() : List.of(r.counterexample());
            for (int i = 0; i < list.size(); i++) {
                var w = list.get(i);
                String prefix = list.size() > 1 ? "#" + (i + 1) + " " : "";
                stream.printf("%sinput=%s old=%s new=%s%n", prefix, w.input(), w.oldValue(), w.newValue());
                if (w.arrayDiffs() != null) {
                    for (var d : w.arrayDiffs()) {
                        stream.printf("%sarg[%d] old=%s new=%s%n", prefix, d.paramIndex(), d.oldValue(), d.newValue());
                    }
                }
                stream.println(prefix + "old: " + String.join(" -> ", w.oldTrace()));
                stream.println(prefix + "new: " + String.join(" -> ", w.newTrace()));
            }
            stream.println("test: " + out.resolve(r.testFile()));
        }
        var s = r.stats();
        stream.printf("paths=%d/%d pairs=%d diffQueries=%d solverCalls=%d skipped=%d confirmed=%d/%d elapsed=%dms%n",
                s.oldPaths, s.newPaths, s.pairs, s.diffQueries, s.solverCalls, s.skippedSolverCalls,
                s.confirmed, s.candidates, s.elapsedMs);
        if (s.merges + s.loopSummaries + s.calls > 0) {
            stream.printf("merges=%d loopSummaries=%d calls=%d%n", s.merges, s.loopSummaries, s.calls);
        }
    }
}
