package sonartest;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class CoverageProbe {

    private CoverageProbe() {
    }

    public static String normalise(String input) {
        if (input == null) {
            return "";
        }
        String trimmed = input.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    public static List<String> splitWords(String input) {
        List<String> words = new ArrayList<>();
        String normalised = normalise(input);
        if (normalised.isEmpty()) {
            return words;
        }
        for (String part : normalised.split("\\s+")) {
            if (!part.isEmpty()) {
                words.add(part);
            }
        }
        return words;
    }

    public static int countVowels(String input) {
        int count = 0;
        for (char c : normalise(input).toCharArray()) {
            if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u') {
                count++;
            }
        }
        return count;
    }

    public static String longestWord(String input) {
        String longest = "";
        for (String word : splitWords(input)) {
            if (word.length() > longest.length()) {
                longest = word;
            }
        }
        return longest;
    }

    public static boolean isPalindrome(String input) {
        String cleaned = normalise(input).replace(" ", "");
        int left = 0;
        int right = cleaned.length() - 1;
        while (left < right) {
            if (cleaned.charAt(left) != cleaned.charAt(right)) {
                return false;
            }
            left++;
            right--;
        }
        return true;
    }

    public static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }
}
