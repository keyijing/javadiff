package demo;

/**
 * Small, pure adaptations of three library policies. REPORT.md links the exact versions
 * and explains the substituted return codes, fixed configuration and synthetic mutations.
 */
public class LibraryCases {
    // OpenJDK 21 checkFromIndexSize: 1 means the slice is valid, 0 rejects it.
    public static int validSlice(int offset, int size, int length) {
        if (offset < 0 || size < 0 || length < 0) return 0;
        return size <= length - offset ? 1 : 0;
    }

    public static int addFirst(int offset, int size, int length) {
        if (offset < 0 || size < 0 || length < 0) return 0;
        return offset + size <= length ? 1 : 0;
    }

    public static int checkEnd(int offset, int size, int length) {
        if (offset < 0 || size < 0 || length < 0) return 0;
        int end = offset + size;
        return end >= offset && end <= length ? 1 : 0;
    }

    // Netty 4.1.42.Final: retain the small-buffer policy, reject requests outside it.
    private static final int THRESHOLD = 4 * 1024 * 1024;

    public static int capacity(int required, int limit) {
        if (required < 0 || required > limit || required >= THRESHOLD) return -1;
        int bytes = 64;
        while (bytes < required) bytes += bytes;
        return bytes > limit ? limit : bytes;
    }

    public static int growOnEqual(int required, int limit) {
        if (required < 0 || required > limit || required >= THRESHOLD) return -1;
        int bytes = 64;
        while (bytes <= required) bytes += bytes;
        return bytes > limit ? limit : bytes;
    }

    public static int growIfNeeded(int required, int limit) {
        if (required < 0 || required > limit || required >= THRESHOLD) return -1;
        int bytes = 64;
        if (required > bytes) {
            do {
                bytes += bytes;
            } while (bytes < required);
        }
        return limit < bytes ? limit : bytes;
    }

    // Spring 6.2.8 ExponentialBackOff: retry index starts at zero, -1 means STOP.
    public static int retryDelay(int attempt) {
        if (attempt < 0 || attempt >= 6) return -1;
        int ms = 100;
        for (int i = 0; i < attempt; i++) ms += ms;
        return ms > 1500 ? 1500 : ms;
    }

    public static int extraRetry(int attempt) {
        if (attempt < 0 || attempt > 6) return -1;
        int ms = 100;
        for (int i = 0; i < attempt; i++) ms += ms;
        return ms > 1500 ? 1500 : ms;
    }

    public static int stopAtCap(int attempt) {
        if (attempt < 0 || attempt >= 6) return -1;
        int ms = 100;
        while (attempt > 0) {
            if (ms >= 750) return 1500;
            ms += ms;
            attempt--;
        }
        return ms;
    }
}
