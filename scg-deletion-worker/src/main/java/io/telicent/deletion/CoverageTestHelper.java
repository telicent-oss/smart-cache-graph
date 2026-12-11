// TEMPORARY - TELDEVOPS-1292 coverage test, revert after testing
public final class CoverageTestHelper {
    private CoverageTestHelper() {}

    public static int add(int a, int b) {
        return a + b;
    }

    public static int subtract(int a, int b) {
        return a - b;
    }

    public static int multiply(int a, int b) {
        return a * b;
    }

    public static int max(int a, int b) {
        return Math.max(a, b);
    }

    public static int min(int a, int b) {
        return Math.min(a, b);
    }

    public static boolean isPositive(int a) {
        return a > 0;
    }
}
