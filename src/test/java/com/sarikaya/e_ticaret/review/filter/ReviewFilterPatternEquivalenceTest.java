package com.sarikaya.e_ticaret.review.filter;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Yığın kullanmayan desenler, yerine geçtikleri desenlerle aynı şeyi yakalar (rastgele kısa metinlerde karşılaştırma). */
class ReviewFilterPatternEquivalenceTest {
    private static final Pattern OLD_EMAIL = Pattern.compile(
            "(?<![a-z0-9._%+-])[a-z0-9._%+-]+@[a-z0-9-]+(?:\\.[a-z0-9-]+)+|[\\[({<]\\s*at\\s*[\\])}>]");
    private static final Pattern OLD_DIGIT_RUN = Pattern.compile("\\d+(?:[\\s().\\-/_,*|:+~;]{1,3}\\d+)+");
    private static final Pattern OLD_SPACED = Pattern.compile(
            "(?<![\\p{L}\\p{N}])\\p{L}(?![\\p{L}\\p{N}])(?:[^\\p{L}\\p{N}\\n]{1,3}\\p{L}(?![\\p{L}\\p{N}])){2,}");

    @Test
    void sameMatchesAsTheReplacedPatterns() {
        Random random = new Random(20261202);
        for (int i = 0; i < 400_000; i++) {
            String email = random(random, "ab1.@-_%[( at)]");
            assertEquals(OLD_EMAIL.matcher(email).find(), ReviewContentFilter.EMAIL.matcher(email).find(), email);
            String digits = random(random, "0159 -.()/;~x\n");
            assertEquals(matches(OLD_DIGIT_RUN, digits), matches(ReviewContentFilter.DIGIT_RUN, digits), digits);
            String spaced = random(random, "aşb1 .-\n😀𝐚");
            assertEquals(matches(OLD_SPACED, spaced), matches(TextNormalizer.SPACED_LETTERS, spaced), spaced);
        }
    }

    private static List<String> matches(Pattern pattern, String text) {
        return pattern.matcher(text).results().map(MatchResult::start).map(String::valueOf).toList().isEmpty()
                ? List.of()
                : pattern.matcher(text).results().map(r -> r.start() + ":" + r.group()).toList();
    }

    private static String random(Random random, String alphabet) {
        int[] points = alphabet.codePoints().toArray();
        StringBuilder text = new StringBuilder();
        for (int n = random.nextInt(24); n >= 0; n--) {
            text.appendCodePoint(points[random.nextInt(points.length)]);
        }
        return text.toString();
    }
}
