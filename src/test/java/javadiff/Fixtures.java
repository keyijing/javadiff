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
    public static int wrapsInclusive(int x) { while (x <= Integer.MAX_VALUE) x++; return x; }
    public static int movingBound(int x, int n) { while (x < n) { x++; n--; } return x; }
    public static int midway(int x, int n) { return x < n ? x + (n - x + 1) / 2 : x; }
    public static int countdown(int x) { do { x--; } while (x > 0); return x; }
    public static int zero(int x) { return 0; }
    public static int forever(int x) { while (true) {} }
    public static int load(int x) { return global + x; }
    public static int store(int x) { global = x; return x; }
    public static int array(int x) { return new int[]{x}[0]; }
    public static int objectAlloc(int x) { return new Object().hashCode() ^ x; }
    public static int floating(int x) { return (int) (x * 1.5); }
    public static int global;
    public static int wrong(double x) { return 0; }
    public static double wide(int x) { return x; }
    public int instance(int x) { return x; }
    private static int hidden(int x) { return x; }

    // Extended multi-type, built-in JDK, array & arity fixtures
    public static int zeroArityA() { return 42; }
    public static int zeroArityB() { return 43; }
    public static int fourArityA(int a, int b, int c, int d) { return a + b + c + d; }
    public static int fourArityB(int a, int b, int c, int d) { return (d + c) + (b + a); }
    public static int absBuiltin(int x) { return Math.abs(x); }
    public static int absManual(int x) { return x < 0 ? -x : x; }
    public static int bitCountBuiltin(int x) { return Integer.bitCount(x & 0xFFFF); }
    public static int clzBuiltin(int x) { return Integer.numberOfLeadingZeros(x); }
    public static int clzZero(int x) { return x == 0 ? 32 : Integer.numberOfLeadingZeros(x); }
    public static int ctzBuiltin(int x) { return Integer.numberOfTrailingZeros(x); }
    public static int ctzAlt(int x) { return x == 0 ? 32 : 31 - Integer.numberOfLeadingZeros(x & -x); }
    public static long longShiftA(long x) { return x << 65; }
    public static long longShiftB(long x) { return x + x; }
    public static long longNegA(long x) { return -x; }
    public static long longNegB(long x) { return x == Long.MIN_VALUE ? Long.MAX_VALUE : -x; }
    public static short narrowA(int x) { return (short) ((byte) x); }
    public static short narrowB(int x) { return (short) ((x << 24) >> 24); }
    public static int aliasWriteA(int[] a) {
        if (a == null || a.length == 0) return -1;
        int[] b = a;
        b[0] = b[0] + 1;
        return a[0];
    }
    public static int aliasWriteB(int[] a) {
        if (a.length == 0) return -1;
        return a[0] + 1;
    }
    public static int aliasWriteMutEq(int[] a) {
        if (a.length == 0) return -1;
        a[0]++;
        return a[0];
    }
    public static int conditionalArrayStoreA(int[] a, int[] b, boolean pickA) {
        if (a.length == 0 || b.length == 0) return 0;
        int[] t = pickA ? a : b;
        t[0] = 7;
        return a[0] + b[0];
    }
    public static int conditionalArrayStoreB(int[] a, int[] b, boolean pickA) {
        if (a.length == 0 || b.length == 0) return 0;
        return pickA ? 7 + b[0] : a[0] + 7;
    }
    public static int conditionalArrayStoreEq(int[] a, int[] b, boolean pickA) {
        if (a.length == 0 || b.length == 0) return 0;
        if (pickA) a[0] = 7;
        else b[0] = 7;
        return a[0] + b[0];
    }
    private static void swapInt(int[] a, int i, int j) {
        int tmp = a[i];
        a[i] = a[j];
        a[j] = tmp;
    }
    public static void reverseInPlace(int[] a) {
        int lo = 0, hi = a.length - 1;
        while (lo < hi) {
            swapInt(a, lo, hi);
            lo++;
            hi--;
        }
    }
    public static void brokenReverseInPlace(int[] a) {
        int lo = 0, hi = a.length - 1;
        while (lo + 1 < hi) {
            swapInt(a, lo, hi);
            lo++;
            hi--;
        }
    }
    public static void directReverseInPlace(int[] a) {
        int half = a.length / 2;
        for (int i = 0; i < half; i++) {
            int j = a.length - 1 - i;
            int tmp = a[i];
            a[i] = a[j];
            a[j] = tmp;
        }
    }
    public static void clampInPlace(int[] a, int cap) {
        for (int i = 0; i < a.length; i++) {
            if (a[i] > cap) a[i] = cap;
        }
    }
    public static void brokenClampInPlace(int[] a, int cap) {
        for (int i = 0; i < a.length; i++) {
            if (a[i] >= cap) a[i] = cap - 1;
        }
    }
    public static void flipBytesInPlace(byte[] a) {
        for (int i = 0; i < a.length; i++) a[i] = (byte) (a[i] ^ 1);
    }
    public static void flipBytesInPlaceEq(byte[] a) {
        for (int i = 0; i < a.length; i++) a[i] = (byte) (1 ^ a[i]);
    }
    public static void flipBytesInPlaceBug(byte[] a) {
        for (int i = 0; i + 1 < a.length; i++) a[i] = (byte) (a[i] ^ 1);
    }
    public static void swapFirstTwoArrays(int[] a, int[] b) {
        if (a.length == 0 || b.length == 0) return;
        int tmp = a[0];
        a[0] = b[0];
        b[0] = tmp;
    }
    public static void brokenSwapFirstTwoArrays(int[] a, int[] b) {
        if (a.length == 0 || b.length == 0) return;
        a[0] = b[0];
        b[0] = a[0];
    }
    public static void mutateBothOld(int[] a, int[] b) {
        if (a.length == 0 || b.length == 0) return;
        a[0] = 1;
        b[0] = 2;
    }
    public static void mutateBothNew(int[] a, int[] b) {
        if (a.length == 0 || b.length == 0) return;
        a[0] = 3;
        b[0] = 4;
    }
    public static void safeSetZero(int[] a) {
        if (a.length > 0) a[0] = 1;
    }
    public static void unsafeSetZero(int[] a) {
        a[0] = 1;
    }
    public static void noopArrA(int[] a) {}
    public static void noopArrB(int[] a) { int len = a.length; }
    public static int[] copyOnly(int[] a) {
        int[] r = new int[a.length];
        for (int i = 0; i < a.length; i++) r[i] = a[i];
        return r;
    }
    public static int[] copyAndCorruptInput(int[] a) {
        int[] r = new int[a.length];
        for (int i = 0; i < a.length; i++) r[i] = a[i];
        if (a.length > 0) a[0] = a[0] ^ 1;
        return r;
    }
    public static void voidNoArrayA(int x) { int y = x + 1; }
    public static void voidNoArrayB(int x) { int y = x + 2; }
    public static int unsafeArrayRead(int[] a, int i) { return a[i]; }
    public static int guardedArrayRead(int[] a, int i) {
        return (i >= 0 && i < a.length) ? a[i] : 0;
    }
    public static byte[] byteArrFlipA(byte[] a) {
        byte[] r = new byte[a.length];
        for (int i = 0; i < a.length; i++) r[i] = (byte) (a[i] + 1);
        return r;
    }
    public static byte[] byteArrFlipB(byte[] a) {
        byte[] r = new byte[a.length];
        for (int i = 0; i < a.length; i++) r[i] = (byte) (1 + a[i]);
        return r;
    }
    public static boolean[] boolNotA(boolean[] a) {
        boolean[] r = new boolean[a.length];
        for (int i = 0; i < a.length; i++) r[i] = !a[i];
        return r;
    }
    public static boolean[] boolNotB(boolean[] a) {
        boolean[] r = new boolean[a.length];
        for (int i = 0; i < a.length; i++) r[i] = a[i] ^ true;
        return r;
    }
    public static int partialSafeDivA(int x) { return x < 0 ? 1 : 100 / x; }
    public static int partialSafeDivB(int x) { return x < 0 ? 2 : 100 / x; }

    // Flat points-to map test: toggles pointer p between a and b across 6 loop iterations.
    public static void loopPointerSwitchOld(int[] a, int[] b, int mask) {
        if (a.length == 0 || b.length == 0) return;
        int[] p = a;
        for (int i = 0; i < 6; i++) {
            if (((mask >> i) & 1) != 0) {
                p = (p == a) ? b : a;
            }
        }
        p[0] = 7;
    }

    public static void loopPointerSwitchEq(int[] a, int[] b, int mask) {
        if (a.length == 0 || b.length == 0) return;
        if ((Integer.bitCount(mask & 63) & 1) == 0) {
            a[0] = 7;
        } else {
            b[0] = 7;
        }
    }

    public static void loopPointerSwitchBug(int[] a, int[] b, int mask) {
        if (a.length == 0 || b.length == 0) return;
        if ((Integer.bitCount(mask & 31) & 1) == 0) {
            a[0] = 7;
        } else {
            b[0] = 7;
        }
    }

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
