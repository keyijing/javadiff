package demo;

public class Shipping {
    public static int feeOld(int x) {
        return x >= 100 ? 0 : 8;
    }

    public static int feeNew(int x) {
        return x > 100 ? 0 : 8;
    }

    public static int feeRewrite(int x) {
        return x < 100 ? 8 : 0;
    }
}
