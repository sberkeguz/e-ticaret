package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** QA: geri dönmeyen desenler, ilk sürümdeki desenlerle aynı parçaları yakalar (ayırıcı sınırları dahil). */
class ReviewFilterEquivalenceQaTest {
    private static final Pattern OLD_DIGIT_RUN = Pattern.compile("\\d+(?:[\\s().\\-/_,*|:+~;]{1,3}\\d+)+");
    private static final Pattern OLD_EMAIL = Pattern.compile(
            "(?<![a-z0-9._%+-])[a-z0-9._%+-]+@[a-z0-9-]+(?:\\.[a-z0-9-]+)+|[\\[({<]\\s*at\\s*[\\])}>]");
    private static final Pattern OLD_SPACED = Pattern.compile(
            "(?<![\\p{L}\\p{N}])\\p{L}(?![\\p{L}\\p{N}])(?:[^\\p{L}\\p{N}\\n]{1,3}\\p{L}(?![\\p{L}\\p{N}])){2,}");
    private static final String[] UNITS = {"a", "b", "ş", "İ", "1", "5", "0", "١", "²", "𝐀",
            "😀", "̈", "‍", " ", " ", "\n", "\t", ".", "-", "@", "(", ")", "at", "<", ">", "+",
            "_", "%", "   ", "----", "\uD835"};

    @Test
    void sameMatchesOnRandomText() {
        Random random = new Random(27);
        for (int i = 0; i < 300_000; i++) {
            StringBuilder text = new StringBuilder();
            int alphabet = 2 + random.nextInt(UNITS.length - 1);
            int offset = random.nextInt(UNITS.length);
            for (int k = 1 + random.nextInt(24); k > 0; k--) {
                text.append(UNITS[(offset + random.nextInt(alphabet)) % UNITS.length]);
            }
            String s = text.toString();
            assertEquals(all(OLD_DIGIT_RUN, s), all(ReviewContentFilter.DIGIT_RUN, s), s);
            assertEquals(all(OLD_SPACED, s), all(TextNormalizer.SPACED_LETTERS, s), s);
            assertEquals(OLD_EMAIL.matcher(s).find(), ReviewContentFilter.EMAIL.matcher(s).find(), s);
        }
    }

    private static List<String> all(Pattern pattern, String s) {
        List<String> found = new ArrayList<>();
        Matcher m = pattern.matcher(s);
        while (m.find()) {
            found.add(m.start() + "-" + m.end());
        }
        return found;
    }
}
