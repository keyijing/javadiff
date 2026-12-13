package javadiff;

/** The input range is inclusive and applies to every argument independently. */
record Spec(String oldMethod, String newMethod, int arity, int min, int max, int timeoutMs) {
    Spec {
        if (arity < 1 || arity > 3) throw new IllegalArgumentException("--arity must be 1, 2 or 3");
        if (min > max) throw new IllegalArgumentException("--min must be <= --max");
        if (timeoutMs <= 0) throw new IllegalArgumentException("--timeout-ms must be positive");
        if (oldMethod.equals(newMethod)) throw new IllegalArgumentException("choose two different methods");
    }
}
