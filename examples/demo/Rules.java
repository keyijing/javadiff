package demo;

public class Rules {
    public static int inRange(int x, int limit) { return 0 <= x && x <= limit ? 1 : 0; }
    public static int exclusive(int x, int limit) { return 0 <= x && x < limit ? 1 : 0; }
    public static int renamed(int amount, int bound) { return 0 <= amount && amount <= bound ? 1 : 0; }

    public static int maximum(int x, int y, int z) {
        if (x > y) {
            if (x > z) return x;
            return z;
        }
        if (y > z) return y;
        return z;
    }

    public static int wrongMax(int x, int y, int z) {
        if (x > y) return x > z ? x : y;
        return y > z ? y : z;
    }

    public static int runningMax(int x, int y, int z) {
        int best = x;
        if (y > best) best = y;
        if (z > best) best = z;
        return best;
    }

    public static int grows(int x) { return x + 1 > x ? 1 : 0; }
    public static int always(int x) { return 1; }
    public static int hasRoom(int x) { return x == Integer.MAX_VALUE ? 0 : 1; }

    public static int negate(int x) { return -x; }
    public static int saturate(int x) { return x == Integer.MIN_VALUE ? Integer.MAX_VALUE : -x; }
    public static int subtract(int x) { return 0 - x; }

    public static int clamp(int x) {
        if (x < -10) return -10;
        if (x > 20) return 20;
        return x;
    }

    public static int wider(int x) { return x > 21 ? 21 : (x < -10 ? -10 : x); }

    public static int clipped(int x) {
        int value = x;
        if (value > 20) value = 20;
        if (value < -10) value = -10;
        return value;
    }

    public static int outside(int x) { return x < -5 || x > 7 ? 2 : 0; }
    public static int earlier(int x) { return x < -5 || x >= 7 ? 2 : 0; }
    public static int inside(int x) { return x >= -5 && x <= 7 ? 0 : 2; }

    public static int stock(int count, int sold) { return sold > count ? 0 : count - sold; }
    public static int shortage(int count, int sold) { return sold > count ? -1 : count - sold; }
    public static int balance(int count, int sold) {
        int left = count - sold;
        return left < 0 ? 0 : left;
    }

    public static int credit(int balance, int delta, int cap) {
        int total = balance + delta;
        return total > cap ? cap : total;
    }

    public static int movedTerm(int balance, int delta, int cap) {
        return balance > cap - delta ? cap : balance + delta;
    }

    public static int capped(int a, int b, int c) {
        if (c < b + a) return c;
        return b + a;
    }

    public static int transfer(int from, int to) { return from == to ? 0 : 12; }
    public static int positiveOnly(int from, int to) { return from == to && from > 0 ? 0 : 12; }
    public static int byDifference(int from, int to) { return to - from != 0 ? 12 : 0; }

    public static int parkingFee(int minutes, int cents) {
        for (int i = 0; i < minutes; i++) cents += 3;
        return cents;
    }

    public static int higherRate(int minutes, int cents) {
        for (int i = 0; i < minutes; i++) cents += 4;
        return cents;
    }

    public static int directFee(int minutes, int cents) {
        return minutes > 0 ? cents + 3 * minutes : cents;
    }

    public static int activeFlags(int mask) {
        int count = 0;
        for (int i = 0; i < 16; i++) {
            if ((mask & (1 << i)) != 0) count++;
        }
        return count;
    }

    public static int skipTopBit(int mask) {
        int count = 0;
        for (int i = 0; i < 15; i++) {
            if ((mask & (1 << i)) != 0) count++;
        }
        return count;
    }

    public static int countBits(int mask) {
        int count = 0;
        for (int i = 0; i < 16; i++) count += (mask >>> i) & 1;
        return count;
    }
}
