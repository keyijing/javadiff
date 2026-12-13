package javadiff;

/** An inconclusive comparison, never evidence of equality. */
final class Incomplete extends RuntimeException {
    Incomplete(String reason) { super(reason); }
}
