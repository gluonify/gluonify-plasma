package io.gluonify.plasma.logging;

/**
 * Finds the JOSE compact serialisations of a text: what the expression {@code eyJ[\w-]{2,4096}\.[\w-]{2,65536}\.[\w-]{0,4096}} finds, in a
 * time that grows with the length of the text only. The expression reads a run of characters again from each {@code eyJ} it holds, up to
 * 4,096 characters each time: a long text made of beginnings of tokens held the thread that logs for seconds. Here a run (letters, digits,
 * {@code _} and {@code -}) is read as a whole, a fixed number of times at most: only the last {@code eyJ…} part before a dot can be a header.
 *
 * @author David CABILLIC
 */
final class JwsScanner {

    /** Length of {@code eyJ}, which starts every JSON header in base64url. */
    private static final int START = 3;

    /** Fewest characters after {@code eyJ} in the header, and in the payload. */
    private static final int PART_MIN = 2;

    /** Most characters after {@code eyJ} in the header, and in the signature. */
    private static final int PART_MAX = 4096;

    /** Most characters of the payload. */
    private static final int PAYLOAD_MAX = 65_536;

    private JwsScanner() {

    }

    /**
     * Replaces every token of a text.
     *
     * @param text        The text to scan
     * @param replacement What to write in place of each token
     * @return The text without its tokens
     */
    static String redact(final CharSequence text, final String replacement) {

        final StringBuilder redacted = new StringBuilder();
        int copied = 0;
        int from = 0;
        while (from < text.length()) {
            final int dot = runEnd(text, from, text.length());
            final int header = headerStart(text, from, dot);
            final int end = header < 0 ? -1 : tokenEnd(text, dot);
            if (end < 0) {
                from = dot + 1;
            } else {
                redacted.append(text, copied, header).append(replacement);
                copied = end;
                from = end;
            }
        }
        return copied == 0 ? text.toString() : redacted.append(text, copied, text.length()).toString();
    }

    /**
     * Whether a character can belong to a token, its dots included: a text cut elsewhere than between two of them cuts no token.
     *
     * @param c A character
     * @return {@code true} for the base64url alphabet and the dot
     */
    static boolean isTokenChar(final char c) {

        return c == '.' || isPartChar(c);
    }

    // where the header that ends at the dot begins: the first eyJ of the run that is neither too far from the dot nor too close, or -1
    private static int headerStart(final CharSequence text, final int from, final int dot) {

        if (!isDot(text, dot)) {
            return -1;
        }
        for (int i = Math.max(from, dot - PART_MAX - START); i <= dot - PART_MIN - START; i++) {
            if (text.charAt(i) == 'e' && text.charAt(i + 1) == 'y' && text.charAt(i + 2) == 'J') {
                return i;
            }
        }
        return -1;
    }

    // where the token whose header ends at this dot ends, or -1 when no payload and second dot follow
    private static int tokenEnd(final CharSequence text, final int dot) {

        final int payload = dot + 1;
        final int second = runEnd(text, payload, text.length());
        final int length = second - payload;
        if (length < PART_MIN || length > PAYLOAD_MAX || !isDot(text, second)) {
            return -1;
        }
        return runEnd(text, second + 1, Math.min(text.length(), second + 1 + PART_MAX));
    }

    private static boolean isDot(final CharSequence text, final int index) {

        return index < text.length() && text.charAt(index) == '.';
    }

    // the first character from an index that is not of a run, or the limit
    private static int runEnd(final CharSequence text, final int from, final int limit) {

        int end = from;
        while (end < limit && isPartChar(text.charAt(end))) {
            end++;
        }
        return end;
    }

    private static boolean isPartChar(final char c) {

        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_';
    }
}
