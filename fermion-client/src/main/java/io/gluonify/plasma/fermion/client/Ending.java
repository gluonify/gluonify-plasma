package io.gluonify.plasma.fermion.client;

/**
 * How fermion ends a connection: the {@code code} of an {@code Error} without {@code correlationId}. What may be sent again after each is the table of
 * fermion's README, "What a node may send again when its connection ends".
 *
 * @author David CABILLIC
 */
enum Ending {

    /** Never signed in: nothing sent on the connection was applied, nor will be. */
    REFUSED,

    /** It had been signed in: what was sent may have been applied. */
    ENDED,

    /**
     * No code: an earlier fermion, most often one that refuses the token when it had said nothing else on the connection; or the answer to a {@code Start}
     * without an instance, which may not end the connection.
     */
    UNSAID,

    /** A code this version does not know: never a refusal. */
    UNKNOWN;

    /**
     * Reads a code.
     *
     * @param code the code, or {@code null}
     * @return what it says, {@link #UNKNOWN} for any other than the two known, to the letter
     */
    static Ending of(final String code) {

        return switch (code) {
            case "SIGN_IN_REFUSED" -> REFUSED;
            case "CONNECTION_ENDED" -> ENDED;
            case null -> UNSAID;
            default -> UNKNOWN;
        };
    }

    /**
     * Whether a result handed over on the connection may be sent again. Fermion drops the second of two by its {@code taskId}, but not of a {@code busy} nor of
     * an {@code interrupted}; without a {@code taskId}, only a long one is worth the risk (not sent again, a long task runs again).
     *
     * @param entry  the result
     * @param spoken whether fermion had said something else on the connection
     * @return true when it may
     */
    boolean mayRepeat(final ResultQueue.Queued entry, final boolean spoken) {

        if (this == REFUSED || this == UNSAID && !spoken) {
            return true;
        }
        if (entry.once()) {
            return false;
        }
        return entry.taskId() != null || entry.isLong() && (this != UNKNOWN || spoken);
    }
}
