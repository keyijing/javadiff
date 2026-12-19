package demo;

/**
 * Extended benchmark subjects exercising 64-bit long, sub-word primitives (byte/boolean/char),
 * 1D primitive arrays (input, mutation, void helper, array return), and generalized counting loops.
 */
public class ExtendedCases {
    // 16: 64-bit long arithmetic overflow & safe check
    public static long safeAddLong(long a, long b) {
        if (a > 0 && b > Long.MAX_VALUE - a) return Long.MAX_VALUE;
        if (a < 0 && b < Long.MIN_VALUE - a) return Long.MIN_VALUE;
        return a + b;
    }

    public static long rawAddLong(long a, long b) {
        return a + b;
    }

    public static long xorAddLong(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0) {
            return r < 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    // 17: sub-word primitives & boolean return
    public static boolean validAsciiHeader(byte tag, char code, boolean strict) {
        if (tag < 0) return false;
        int limit = strict ? 127 : 255;
        return code <= limit && (tag & 1) == 0;
    }

    public static boolean looseAsciiHeader(byte tag, char code, boolean strict) {
        if (tag < 0) return false;
        int limit = strict ? 128 : 255;
        return code <= limit && (tag & 1) == 0;
    }

    public static boolean rewriteAsciiHeader(byte tag, char code, boolean strict) {
        if ((tag & 0x81) != 0) return false;
        if (strict) return code < 128;
        return code < 256;
    }

    // 18: 1D int[] search & boundary index
    public static int firstIndexOf(int[] a, int target) {
        for (int i = 0; i < a.length; i++) {
            if (a[i] == target) return i;
        }
        return -1;
    }

    public static int skipLastIndexOf(int[] a, int target) {
        for (int i = 0; i < a.length - 1; i++) {
            if (a[i] == target) return i;
        }
        return -1;
    }

    public static int whileIndexOf(int[] a, int target) {
        int i = 0;
        int n = a.length;
        while (i < n) {
            if (a[i] == target) return i;
            i++;
        }
        return -1;
    }

    // 19: 1D int[] return with in-place void helper
    public static int[] reverseCopy(int[] a) {
        int[] out = new int[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i];
        int lo = 0, hi = out.length - 1;
        while (lo < hi) {
            swap(out, lo, hi);
            lo++;
            hi--;
        }
        return out;
    }

    public static int[] brokenReverse(int[] a) {
        int[] out = new int[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i];
        int lo = 0, hi = out.length - 1;
        while (lo + 1 < hi) {
            swap(out, lo, hi);
            lo++;
            hi--;
        }
        return out;
    }

    public static int[] directReverse(int[] a) {
        int n = a.length;
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = a[n - 1 - i];
        return out;
    }

    private static void swap(int[] a, int i, int j) {
        int tmp = a[i];
        a[i] = a[j];
        a[j] = tmp;
    }

    // 20: Inclusive bound (<=) and symbolic step counting loop
    public static int linearAccum(int n, int step, int init) {
        int sum = init;
        for (int i = 1; i <= n; i++) {
            sum = sum + step;
        }
        return sum;
    }

    public static int offByOneAccum(int n, int step, int init) {
        int sum = init;
        for (int i = 1; i < n; i++) {
            sum = sum + step;
        }
        return sum;
    }

    public static int closedAccum(int n, int step, int init) {
        return n >= 1 ? init + n * step : init;
    }
}
