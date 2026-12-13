package javadiff;

import com.microsoft.z3.*;
import javadiff.Result.Stats;
import javadiff.Result.Witness;
import javadiff.SymbolicExecutor.ReturnPath;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static javadiff.Result.Status.*;

final class Analysis {
    @FunctionalInterface
    interface Check {
        Status solve(Solver solver, BoolExpr query);
    }

    @FunctionalInterface
    interface Replayer {
        int[] run(Spec spec, int[] input, int timeoutMs) throws Exception;
    }

    private final Spec spec;
    private final Stats stats = new Stats();
    private final long start = System.nanoTime();
    private final int maxPaths;
    private final Check check;
    private final Replayer replayer;

    Analysis(Spec spec) {
        this(spec, 4096, Solver::check, Replay::run);
    }

    Analysis(Spec spec, int maxPaths, Check check, Replayer replayer) {
        this.spec = spec;
        this.maxPaths = maxPaths;
        this.check = check;
        this.replayer = replayer;
    }

    Result run() {
        var oldPaths = new ArrayList<ReturnPath>();
        var newPaths = new ArrayList<ReturnPath>();
        try {
            Path oldDir = Path.of(spec.oldClasses());
            Path newDir = Path.of(spec.newClasses());
            for (Path dir : new Path[]{oldDir, newDir}) {
                if (!Files.isDirectory(dir)) throw new IllegalArgumentException("--classes is not a directory: " + dir);
            }
            if (spec.oldMethod().equals(spec.newMethod()) && Files.isSameFile(oldDir, newDir)) {
                throw new IllegalArgumentException("choose two different methods or class directories");
            }
            Target oldTarget = Target.load(oldDir, spec.oldMethod(), spec.arity());
            Target newTarget = Target.load(newDir, spec.newMethod(), spec.arity());
            remainingMs();
            try (Context ctx = context()) {
                var inputs = new BitVecExpr[spec.arity()];
                Solver solver = ctx.mkSolver();
                for (int i = 0; i < inputs.length; i++) {
                    var x = ctx.mkBVConst("x" + i, 32);
                    inputs[i] = x;
                    solver.add(new BoolExpr[]{ctx.mkBVSGE(x, ctx.mkBV(spec.min(), 32)),
                            ctx.mkBVSLE(x, ctx.mkBV(spec.max(), 32))});
                }

                var executor = new SymbolicExecutor(ctx, q -> satisfiable(ctx, solver, q), this::remainingMs,
                        stats, maxPaths, spec.maxUnroll());
                var a = executor.explore(oldTarget, inputs, oldPaths);
                var b = executor.explore(newTarget, inputs, newPaths);
                String limit = executor.limitReason();
                BoolExpr covered = ctx.mkAnd(a.condition(), b.condition());
                BoolExpr differs = ctx.mkNot(ctx.mkEq(a.value(), b.value()));
                Params simplify = ctx.mkParams();
                simplify.add("bv_ite2id", true);
                differs = (BoolExpr) differs.simplify(simplify);
                stats.diffQueries++;
                boolean found = satisfiable(ctx, solver, ctx.mkAnd(covered, differs));
                stats.pairs = oldPaths.size() * newPaths.size();
                if (found) {
                    stats.candidates++;
                    Model model = solver.getModel();
                    int[] input = Arrays.stream(inputs).mapToInt(x -> value(model, x)).toArray();
                    Witness witness = confirm(input, model, a, b, newTarget.javaCall());
                    stats.confirmed++;
                    return new Result(DIFFERENT, spec, stats, limit, witness, Regression.filename(spec));
                }
                if (limit != null) throw new Incomplete(limit);
                if (satisfiable(ctx, solver, ctx.mkNot(covered))) {
                    throw new Incomplete("some inputs are not covered by both return summaries");
                }
                return new Result(EQUIVALENT_IN_DOMAIN, spec, stats, null, null, null);
            }
        } catch (Incomplete e) {
            return new Result(UNKNOWN, spec, stats, e.getMessage(), null, null);
        } catch (Exception | LinkageError e) {
            return new Result(ERROR, spec, stats, e.toString(), null, null);
        } finally {
            stats.oldPaths = oldPaths.size();
            stats.newPaths = newPaths.size();
            stats.elapsedMs = elapsedMs();
        }
    }

    private static Context context() throws java.net.URISyntaxException {
        Path jar = Path.of(Analysis.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path dir = Path.of(System.getProperty("javadiff.nativeDir", jar.getParent().toString()));
        System.setProperty("z3.skipLibraryLoad", "true");
        for (String name : new String[]{"z3", "z3java"}) {
            String file = System.mapLibraryName(name);
            System.load(dir.resolve(file.startsWith("lib") ? file : "lib" + file).toString());
        }
        return new Context();
    }

    // The domain stays asserted. Each call adds only a temporary path or path-pair assumption.
    private boolean satisfiable(Context ctx, Solver solver, BoolExpr query) {
        Params params = ctx.mkParams();
        params.add("timeout", remainingMs());
        solver.setParameters(params);
        stats.solverCalls++;
        Status status = check.solve(solver, query);
        remainingMs();
        return switch (status) {
            case SATISFIABLE -> true;
            case UNSATISFIABLE -> false;
            case UNKNOWN -> throw new Incomplete("solver UNKNOWN: " + solver.getReasonUnknown());
        };
    }

    private Witness confirm(int[] input, Model model, ReturnPath a, ReturnPath b, String newCall) {
        int oldPrediction = value(model, a.value());
        int newPrediction = value(model, b.value());
        for (int x : input) {
            if (x < spec.min() || x > spec.max()) throw new Incomplete("model outside input domain");
        }
        int[] actual;
        int timeout = remainingMs();
        try {
            actual = replayer.run(spec, input, timeout);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new Incomplete("replay failed for " + Arrays.toString(input) + ": " + e);
        }
        remainingMs();
        if (actual.length != 2 || actual[0] != oldPrediction || actual[1] != newPrediction || actual[0] == actual[1]) {
            throw new Incomplete("replay mismatch for " + Arrays.toString(input) + ": predicted ["
                    + oldPrediction + ", " + newPrediction + "], JVM " + Arrays.toString(actual));
        }
        return new Witness(input, actual[0], actual[1], a.trace().render(model), b.trace().render(model), newCall);
    }

    private static int value(Model model, BitVecExpr expr) {
        return (int) ((BitVecNum) model.eval(expr, true)).getLong();
    }

    private long elapsedMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private int remainingMs() {
        long left = spec.timeoutMs() - elapsedMs();
        if (left <= 0) throw new Incomplete("timeout: --timeout-ms " + spec.timeoutMs());
        return (int) left;
    }
}
