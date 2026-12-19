package store;

public class Pricing {
    public static int quote(int units, int plan) {
        if (units < 0 || units > 1_000_000) return -1;
        int rate = centsPerUnit(plan);
        return rate < 0 ? -1 : units * rate;
    }

    private static int centsPerUnit(int plan) {
        return switch (plan) {
            case 10 -> 5;
            case 20 -> 3;
            case 30 -> 2;
            default -> -1;
        };
    }
}
