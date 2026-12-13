package javadiff;

/** Self-contained input classes. None of these methods use the analysis API. */
public class Fixtures {
    public static int impossible(int x) { return x > 0 && x < 0 ? 17 : x; }
    public static int impossibleEdit(int x) { return x > 0 && x < 0 ? -9 : x; }
    public static int identity(int x) { return x; }
    public static int add(int x) { return x + 1; }
    public static int increment(int x) { x++; return x; }
    public static int assignment(int x) { return (x = x + 1) - 1; }
    public static int minimum(int x) { return Integer.MIN_VALUE; }
    public static int nested(int x) { return x + (x == 0 ? 7 : (x > 0 ? 8 : 9)); }
    public static int split(int x) {
        if (x < 0) return x + 9;
        if (x != 0) return x + 8;
        return 7;
    }
    public static int ignores(int a, int b, int c) { return a; }
    public static int constant(int a, int b, int c) { return -1; }

    public static int multiply(int x) { return x * 3; }
    public static int divide(int x) { return 100 / x; }
    public static int call(int x) { return identity(x); }
    public static int loop(int x) { while (x < 10) x++; return x; }
    public static int floorTen(int x) { return x < 10 ? 10 : x; }
    public static int countdown(int x) { do { x--; } while (x > 0); return x; }
    public static int zero(int x) { return 0; }
    public static int forever(int x) { while (true) {} }
    public static int load(int x) { return global + x; }
    public static int global;
    public static int wrong(long x) { return 0; }
    public static long wide(int x) { return x; }
    public int instance(int x) { return x; }
    private static int hidden(int x) { return x; }
    static class PrivateClass {
        public static int identity(int x) { return x; }
    }

    public static class Broken {
        static { if (Boolean.parseBoolean("true")) throw new IllegalStateException("broken initializer"); }
        public static int identity(int x) { return x; }
        public static int add(int x) { return x + 1; }
    }

    public static class Slow {
        static {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        public static int add(int x) { return x + 1; }
    }
}
