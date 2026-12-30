package io.gluonify.plasma.fermion.client;

/**
 * How fermion ends a connection: the {@code code} of an {@code Error} without {@code correlationId}.
 *
 * @author David CABILLIC
 */
enum Ending {

    /** Never signed in: nothing sent on the connection was applied, nor will be. */
    REFUSED,

    /** It had been signed in: what was sent may have been applied. */
    ENDED,

    /** No code (an earlier fermion, or the answer to a {@code Start} without an instance, which may not end the connection) or one this version does not know: never a refusal. */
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
            case null, default -> UNKNOWN;
        };
    }
}
