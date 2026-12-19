package javadiff;

import java.nio.file.Path;

/** Comparison configuration. Supports multi-type signatures, per-parameter domains, and arrays. */
record Spec(String oldClasses, String newClasses, String oldMethod, String newMethod,
            String signature, int arity, long min, long max, String domains,
            int timeoutMs, int maxUnroll, int maxArrayLen, int maxWitnesses,
            boolean hasExplicitMin, boolean hasExplicitMax) {
    static final int DEFAULT_UNROLL = 32;
    static final int DEFAULT_ARRAY_LEN = 8;
    static final int DEFAULT_WITNESSES = 1;
    static final int MAX_ARITY = 16;

    Spec(Path classes, String oldMethod, String newMethod, int arity, int min, int max, int timeoutMs) {
        this(classes.toString(), classes.toString(), oldMethod, newMethod, null, arity,
                min, max, null, timeoutMs, DEFAULT_UNROLL, DEFAULT_ARRAY_LEN, DEFAULT_WITNESSES, true, true);
    }

    Spec(Path classes, String oldMethod, String newMethod, String signature, long min, long max,
         String domains, int timeoutMs, int maxUnroll, int maxArrayLen, int maxWitnesses) {
        this(classes.toString(), classes.toString(), oldMethod, newMethod, signature, -1,
                min, max, domains, timeoutMs, maxUnroll, maxArrayLen, maxWitnesses,
                domains == null, domains == null);
    }

    Spec {
        if (arity < -1 || arity > MAX_ARITY) {
            throw new IllegalArgumentException("--arity must be between 0 and " + MAX_ARITY);
        }
        if (hasExplicitMin && hasExplicitMax && min > max) {
            throw new IllegalArgumentException("--min must be <= --max");
        }
        if (timeoutMs <= 0) throw new IllegalArgumentException("--timeout-ms must be positive");
        if (maxUnroll < 0 || maxUnroll > 4096) {
            throw new IllegalArgumentException("--max-unroll must be between 0 and 4096");
        }
        if (maxArrayLen < 0 || maxArrayLen > 64) {
            throw new IllegalArgumentException("--max-array-len must be between 0 and 64");
        }
        if (maxWitnesses < 1 || maxWitnesses > 32) {
            throw new IllegalArgumentException("--max-witnesses must be between 1 and 32");
        }
    }

    Spec resolved(ValueType.Signature sig, java.util.List<Domain> doms) {
        long lo = doms.isEmpty() ? 0 : doms.stream().mapToLong(Domain::min).min().orElse(0);
        long hi = doms.isEmpty() ? 0 : doms.stream().mapToLong(Domain::max).max().orElse(0);
        String domStr = domains;
        if (domStr == null && doms.size() > 1) {
            boolean uniform = doms.stream().allMatch(d -> d.min() == lo && d.max() == hi);
            if (!uniform) {
                domStr = doms.stream().map(d -> d.min() + ".." + d.max())
                        .collect(java.util.stream.Collectors.joining(","));
            }
        }
        return new Spec(oldClasses, newClasses, oldMethod, newMethod, sig.descriptor(),
                sig.params().size(), lo, hi, domStr, timeoutMs, maxUnroll, maxArrayLen, maxWitnesses,
                hasExplicitMin, hasExplicitMax);
    }
}
