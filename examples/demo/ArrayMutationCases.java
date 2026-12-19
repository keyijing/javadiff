package demo;

/**
 * Benchmark subjects exercising in-place mutation of input arrays across common algorithms
 * and buffer utilities (void and non-void entry methods, int[]/byte[]/char[], multi-array params).
 */
public class ArrayMutationCases {
    // 21: In-place insertion sort vs off-by-one boundary bug vs bubble sort
    public static void insertionSort(int[] a) {
        for (int i = 1; i < a.length; i++) {
            int key = a[i];
            int j = i - 1;
            while (j >= 0 && a[j] > key) {
                a[j + 1] = a[j];
                j--;
            }
            a[j + 1] = key;
        }
    }

    public static void insertionSortBug(int[] a) {
        for (int i = 1; i < a.length; i++) {
            int key = a[i];
            int j = i - 1;
            while (j > 0 && a[j] > key) {
                a[j + 1] = a[j];
                j--;
            }
            a[j + 1] = key;
        }
    }

    public static void bubbleSort(int[] a) {
        for (int i = 0; i < a.length; i++) {
            for (int j = 0; j + 1 < a.length - i; j++) {
                if (a[j] > a[j + 1]) {
                    int tmp = a[j];
                    a[j] = a[j + 1];
                    a[j + 1] = tmp;
                }
            }
        }
    }

    // 22: In-place compaction with tail zeroing (same return length, array-only diff on missing zero-fill)
    public static int compactAndZero(int[] a, int target) {
        int w = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != target) {
                a[w] = a[i];
                w++;
            }
        }
        for (int i = w; i < a.length; i++) {
            a[i] = 0;
        }
        return w;
    }

    public static int compactNoZero(int[] a, int target) {
        int w = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != target) {
                a[w] = a[i];
                w++;
            }
        }
        return w;
    }

    public static int compactSkipSelf(int[] a, int target) {
        int w = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != target) {
                if (w != i) {
                    a[w] = a[i];
                }
                w++;
            }
        }
        int len = w;
        while (w < a.length) {
            a[w] = 0;
            w++;
        }
        return len;
    }

    // 23: In-place deduplication of adjacent equal elements (same return length, array-only diff on missing last copy)
    public static int dedupAdjacent(int[] a) {
        if (a.length == 0) return 0;
        int w = 1;
        for (int i = 1; i < a.length; i++) {
            if (a[i] != a[w - 1]) {
                a[w] = a[i];
                w++;
            }
        }
        return w;
    }

    public static int dedupMissingLastCopy(int[] a) {
        if (a.length == 0) return 0;
        int w = 0;
        for (int i = 0; i < a.length - 1; i++) {
            if (a[i] != a[i + 1]) {
                a[w] = a[i];
                w++;
            }
        }
        return w + 1;
    }

    public static int dedupLookAhead(int[] a) {
        if (a.length == 0) return 0;
        int w = 0;
        for (int i = 0; i < a.length - 1; i++) {
            if (a[i] != a[i + 1]) {
                a[w] = a[i];
                w++;
            }
        }
        a[w] = a[a.length - 1];
        return w + 1;
    }

    // 24: In-place stable move-zeros to end (two-pass vs missed last zero vs single-pass swap)
    public static void moveZeros(int[] a) {
        int w = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != 0) {
                a[w] = a[i];
                w++;
            }
        }
        while (w < a.length) {
            a[w] = 0;
            w++;
        }
    }

    public static void moveZerosMissLastZero(int[] a) {
        int w = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != 0) {
                a[w] = a[i];
                w++;
            }
        }
        while (w < a.length - 1) {
            a[w] = 0;
            w++;
        }
    }

    public static void moveZerosBySwap(int[] a) {
        int w = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != 0) {
                if (w != i) {
                    int tmp = a[w];
                    a[w] = a[i];
                    a[i] = tmp;
                }
                w++;
            }
        }
    }

    // 25: In-place array clamping to [lo, hi] returning modified element count
    public static int clampInPlace(int[] a, int lo, int hi) {
        if (lo > hi) return -1;
        int changed = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] < lo) {
                a[i] = lo;
                changed++;
            } else if (a[i] > hi) {
                a[i] = hi;
                changed++;
            }
        }
        return changed;
    }

    public static int clampRejectEqualBounds(int[] a, int lo, int hi) {
        if (lo >= hi) return -1;
        int changed = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] < lo) {
                a[i] = lo;
                changed++;
            } else if (a[i] > hi) {
                a[i] = hi;
                changed++;
            }
        }
        return changed;
    }

    public static int clampWithHelper(int[] a, int lo, int hi) {
        if (lo > hi) return -1;
        int changed = 0;
        for (int i = 0; i < a.length; i++) {
            int v = clampValue(a[i], lo, hi);
            if (v != a[i]) {
                a[i] = v;
                changed++;
            }
        }
        return changed;
    }

    private static int clampValue(int x, int lo, int hi) {
        if (x < lo) return lo;
        return x > hi ? hi : x;
    }

    // 26: In-place prefix sum (loop direction bug vs explicit accumulator)
    public static void prefixSumInPlace(int[] a) {
        for (int i = 1; i < a.length; i++) {
            a[i] = a[i] + a[i - 1];
        }
    }

    public static void prefixSumRightToLeft(int[] a) {
        for (int i = a.length - 1; i >= 1; i--) {
            a[i] = a[i] + a[i - 1];
        }
    }

    public static void prefixSumWithAcc(int[] a) {
        int acc = 0;
        for (int i = 0; i < a.length; i++) {
            acc += a[i];
            a[i] = acc;
        }
    }

    // 27: In-place cyclic right rotation by 1 (shift-direction bug vs two-step reversal helper)
    public static void rotateRightOne(int[] a) {
        if (a.length <= 1) return;
        int last = a[a.length - 1];
        for (int i = a.length - 1; i > 0; i--) {
            a[i] = a[i - 1];
        }
        a[0] = last;
    }

    public static void rotateRightForwardShift(int[] a) {
        if (a.length <= 1) return;
        int last = a[a.length - 1];
        for (int i = 1; i < a.length; i++) {
            a[i] = a[i - 1];
        }
        a[0] = last;
    }

    public static void rotateRightByReverse(int[] a) {
        if (a.length <= 1) return;
        reverseRange(a, 0, a.length - 1);
        reverseRange(a, 1, a.length - 1);
    }

    private static void reverseRange(int[] a, int lo, int hi) {
        while (lo < hi) {
            int tmp = a[lo];
            a[lo] = a[hi];
            a[hi] = tmp;
            lo++;
            hi--;
        }
    }

    // 28: In-place ASCII byte-buffer uppercase conversion (off-by-one '< z' vs bitmask rewrite)
    public static void asciiToUpper(byte[] buf) {
        for (int i = 0; i < buf.length; i++) {
            byte b = buf[i];
            if (b >= 'a' && b <= 'z') {
                buf[i] = (byte) (b - 32);
            }
        }
    }

    public static void asciiToUpperMissZ(byte[] buf) {
        for (int i = 0; i < buf.length; i++) {
            byte b = buf[i];
            if (b >= 'a' && b < 'z') {
                buf[i] = (byte) (b - 32);
            }
        }
    }

    public static void asciiToUpperBitmask(byte[] buf) {
        for (int i = 0; i < buf.length; i++) {
            int v = buf[i] & 0xFF;
            if (v >= 'a' && v <= 'z') {
                buf[i] = (byte) (v & ~0x20);
            }
        }
    }

    // 29: In-place char-buffer replacement returning replacement count (early break vs reverse scan)
    public static int replaceChar(char[] buf, char from, char to) {
        int count = 0;
        for (int i = 0; i < buf.length; i++) {
            if (buf[i] == from) {
                buf[i] = to;
                count++;
            }
        }
        return count;
    }

    public static int replaceCharOnlyFirst(char[] buf, char from, char to) {
        int count = 0;
        for (int i = 0; i < buf.length; i++) {
            if (buf[i] == from) {
                buf[i] = to;
                count++;
                break;
            }
        }
        return count;
    }

    public static int replaceCharReverse(char[] buf, char from, char to) {
        int count = 0;
        for (int i = buf.length - 1; i >= 0; i--) {
            if (buf[i] == from) {
                buf[i] = to;
                count++;
            }
        }
        return count;
    }

    // 30: In-place prefix swap across two int[] arrays (same return value & a[], missing temp corrupts b[] vs XOR swap)
    public static int swapPrefix(int[] a, int[] b) {
        int n = a.length < b.length ? a.length : b.length;
        for (int i = 0; i < n; i++) {
            int tmp = a[i];
            a[i] = b[i];
            b[i] = tmp;
        }
        return n;
    }

    public static int swapPrefixMissingTemp(int[] a, int[] b) {
        int n = a.length < b.length ? a.length : b.length;
        for (int i = 0; i < n; i++) {
            a[i] = b[i];
            b[i] = a[i];
        }
        return n;
    }

    public static int swapPrefixXor(int[] a, int[] b) {
        int n = a.length <= b.length ? a.length : b.length;
        for (int i = 0; i < n; i++) {
            if (a[i] != b[i]) {
                a[i] ^= b[i];
                b[i] ^= a[i];
                a[i] ^= b[i];
            }
        }
        return n;
    }
}
