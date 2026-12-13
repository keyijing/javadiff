package demo;

public class Shipping {
    public static int feeOld(int x) {
        if (x >= 100) return 0;
        return 8;
    }

    public static int feeNew(int x) {
        if (x > 100) return 0;
        return 8;
    }

    public static int feeRewrite(int x) {
        if (x < 100) return 8;
        return 0;
    }
}
