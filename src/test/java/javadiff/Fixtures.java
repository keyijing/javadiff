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
    public static int thirds(int x) { return x / 3; }
    public static int remainder(int x) { return x % -3; }
    public static int divNeg(int x) { return x / -1; }
    public static int guarded(int x) { return x == 0 ? 0 : 100 / x; }
    public static int guardedCall(int x) { return x != 0 ? divide(x) : 0; }
    public static int masked(int x) { return x << 33; }
    public static int twice(int x) { return x + x; }
    public static int unsigned(int x) { return x >>> -1; }
    public static int signed(int x) { return x >> 34; }
    public static int invert(int x) { return ~x; }
    public static int larger(int x, int y) { return Math.max(x, y); }
    public static int choose(int x, int y) { return x < y ? y : x; }
    public static int dense(int x) {
        return switch (x) {
            case 0, 1 -> 1;
            case 2, 3 -> 2;
            case 4 -> 3;
            default -> -1;
        };
    }
    public static int denseIf(int x) {
        if (x < 0 || x > 4) return -1;
        if (x <= 1) return 1;
        return x < 4 ? 2 : 3;
    }
    public static int recurse(int x) { return x == 0 ? 0 : 1 + recurse(x - 1); }
    public static int loop(int x) { while (x < 10) x++; return x; }
    public static int floorTen(int x) { return x < 10 ? 10 : x; }
    public static int stepTwo(int x) { while (x < 10) x += 2; return x; }
    public static int finishTwo(int x) { return x < 10 ? 10 + (x & 1) : x; }
    public static int downThree(int x) { while (x > 0) x -= 3; return x; }
    public static int wraps(int x) { while (x < Integer.MAX_VALUE) x += 2; return x; }
    public static int movingBound(int x, int n) { while (x < n) { x++; n--; } return x; }
    public static int midway(int x, int n) { return x < n ? x + (n - x + 1) / 2 : x; }
    public static int countdown(int x) { do { x--; } while (x > 0); return x; }
    public static int zero(int x) { return 0; }
    public static int forever(int x) { while (true) {} }
    public static int load(int x) { return global + x; }
    public static int store(int x) { global = x; return x; }
    public static int array(int x) { return new int[]{x}[0]; }
    public static int floating(int x) { return (int) (x * 1.5); }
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
