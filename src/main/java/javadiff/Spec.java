package javadiff;

import java.nio.file.Path;

/** The input range is inclusive and applies to every argument independently. */
record Spec(String oldClasses, String newClasses, String oldMethod, String newMethod,
            int arity, int min, int max, int timeoutMs, int maxUnroll) {
    static final int DEFAULT_UNROLL = 32;

    Spec(Path classes, String oldMethod, String newMethod, int arity, int min, int max, int timeoutMs) {
        this(classes.toString(), classes.toString(), oldMethod, newMethod, arity, min, max, timeoutMs, DEFAULT_UNROLL);
    }

    Spec {
        if (arity < 1 || arity > 3) throw new IllegalArgumentException("--arity must be 1, 2 or 3");
        if (min > max) throw new IllegalArgumentException("--min must be <= --max");
        if (timeoutMs <= 0) throw new IllegalArgumentException("--timeout-ms must be positive");
        if (maxUnroll < 0 || maxUnroll > 4096) {
            throw new IllegalArgumentException("--max-unroll must be between 0 and 4096");
        }
    }
}
