package javadiff;

import java.util.List;

record Result(Status status, Spec comparison, Stats stats, String reason, Witness counterexample,
              String testFile) {
    enum Status {
        EQUIVALENT_IN_DOMAIN(0), DIFFERENT(1), ERROR(2), UNKNOWN(3);

        final int exitCode;
        Status(int exitCode) { this.exitCode = exitCode; }
    }

    static final class Stats {
        int oldPaths, newPaths, pairs, solverCalls, candidates, confirmed;
        int merges, loopSummaries, calls, diffQueries;
        long elapsedMs;
    }

    record Witness(int[] input, int oldValue, int newValue, List<String> oldTrace,
                   List<String> newTrace, String newCall) {}
}
