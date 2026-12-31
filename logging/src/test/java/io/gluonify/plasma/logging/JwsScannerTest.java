package io.gluonify.plasma.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link JwsScanner} against the expression that defines what a token is, and the work it does on texts made to slow it: the characters it
 * reads are counted, no clock is involved.
 *
 * @author David CABILLIC
 */
class JwsScannerTest {

    /** The definition of a token: the scanner must give what this expression gives. */
    private static final Pattern DEFINITION = Pattern.compile("eyJ[\\w-]{2,4096}\\.[\\w-]{2,65536}\\.[\\w-]{0,4096}");

    private static final String[] PIECES = {"eyJ", "eyJ", "eyJab", "ey", "e", "J", ".", ".", ".", "..", " ", "\n", "-", "_", "a", "Zz9", "é", "$1", "\\", ": ", "/"};

    private static final int[] EDGES = {1, 2, 3, 4093, 4094, 4095, 4096, 4097, 4099, 4100, 65_535, 65_536, 65_537};

    @ParameterizedTest
    @ValueSource(strings = {"eyJ", "eyJab.", "eyJab.cd", "eyJab.cd ", "a.", "ab.", ".", "eyJab.c.", "eyJa.cd."})
    void theWorkGrowsWithTheLengthOnly(final String repeated) {

        final Counted text = new Counted(repeated.repeat(65_536 / repeated.length()));
        assertEquals(DEFINITION.matcher(text.value).replaceAll(JwsRedactionFilter.REDACTED), JwsScanner.redact(text, JwsRedactionFilter.REDACTED));
        assertTrue(text.reads <= 8L * text.length(), text.reads + " reads for " + text.length() + " characters");
    }

    @Test
    void itFindsWhatTheExpressionFinds() {

        final Random random = new Random(91);
        for (int i = 0; i < 100_000; i++) {
            final String text = sample(random);
            assertEquals(DEFINITION.matcher(text).replaceAll(JwsRedactionFilter.REDACTED), JwsScanner.redact(text, JwsRedactionFilter.REDACTED), text);
        }
    }

    @Test
    void theBoundsOfEachPartAreThoseOfTheExpression() {

        int tokens = 0;
        for (final int header : EDGES) {
            for (final int payload : EDGES) {
                for (final int signature : EDGES) {
                    final String text = "x eyJ" + "a".repeat(header) + "." + "b".repeat(payload) + "." + "c".repeat(signature) + " y";
                    final String expected = DEFINITION.matcher(text).replaceAll(JwsRedactionFilter.REDACTED);
                    assertEquals(expected, JwsScanner.redact(text, JwsRedactionFilter.REDACTED), () -> header + "." + payload + "." + signature);
                    tokens += expected.equals(text) ? 0 : 1;
                }
            }
        }
        assertTrue(tokens > 0, "the set has tokens");
        assertFalse(tokens == EDGES.length * EDGES.length * EDGES.length, "and texts that are not");
    }

    @Test
    void aTokenGluedToTheLongestSignatureIsFound() {

        final String text = "eyJab.cd." + "c".repeat(4096) + "eyJab.cd.ef";
        assertEquals(JwsRedactionFilter.REDACTED + JwsRedactionFilter.REDACTED, DEFINITION.matcher(text).replaceAll(JwsRedactionFilter.REDACTED));
        assertEquals(JwsRedactionFilter.REDACTED + JwsRedactionFilter.REDACTED, JwsScanner.redact(text, JwsRedactionFilter.REDACTED));
    }

    @Test
    void everyCharacterOfTheAlphabetBelongsToAToken() {

        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        assertEquals(64, alphabet.length());
        assertEquals("x " + JwsRedactionFilter.REDACTED + " y",
                JwsScanner.redact("x eyJ" + alphabet + "." + alphabet + "." + alphabet + " y", JwsRedactionFilter.REDACTED));
    }

    /** A short text made of pieces of tokens and of what separates them. */
    private static String sample(final Random random) {

        final StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(24); i >= 0; i--) {
            text.append(PIECES[random.nextInt(PIECES.length)]);
        }
        return text.toString();
    }

    /** A text that counts how many of its characters are read. */
    private static final class Counted implements CharSequence {

        private final String value;

        private long reads;

        Counted(final String value) {

            this.value = value;
        }

        @Override
        public int length() {

            return value.length();
        }

        @Override
        public char charAt(final int index) {

            reads++;
            return value.charAt(index);
        }

        @Override
        public CharSequence subSequence(final int start, final int end) {

            return value.substring(start, end);
        }

        @Override
        public String toString() {

            return value;
        }
    }
}
