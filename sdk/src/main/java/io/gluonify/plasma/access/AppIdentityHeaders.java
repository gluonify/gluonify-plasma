package io.gluonify.plasma.access;

/**
 * Response headers by which Higgs relays the identity of the application currently under a name to its readers (the Calorimeter's collectors, relay
 * readers): the uuid, the organization, the creation instant and, since round 84, whether the name was used by an earlier, deleted application. A reader
 * that holds a name-scoped role uses {@link #NAME_REUSED} to void it (a reused name), and the uuid and organization to honour an identity role
 * ({@link AppRoles}).
 *
 * @author David CABILLIC
 */
public final class AppIdentityHeaders {

    /** Uuid of the application ({@code spec.uuid}, lowercase canonical); absent when unknown. */
    public static final String UUID = "X-Gluonify-App-Uuid";

    /** Organization of the application; absent when it is attached to none. */
    public static final String ORGANIZATION = "X-Gluonify-App-Organization";

    /** Creation instant of the application identity, epoch milliseconds as decimal text; absent when unknown. */
    public static final String CREATED_AT = "X-Gluonify-App-Created-At";

    /** Set to {@value #NAME_REUSED_VALUE} when the name was used by an earlier, deleted application; absent otherwise. */
    public static final String NAME_REUSED = "X-Gluonify-App-Name-Reused";

    /** The only value of {@link #NAME_REUSED}. */
    public static final String NAME_REUSED_VALUE = "true";

    private AppIdentityHeaders() {
    }

    /**
     * Reads the {@link #NAME_REUSED} header, failing closed: Higgs only sends {@value #NAME_REUSED_VALUE}, and any value present (a malformed one included)
     * reads as reused, so that a name role is never honoured on a doubt. An absent header means "not reused" only when {@link #UUID} is present in the
     * same response: without it (an older Higgs, an unknown identity) the reader treats the identity as unknown and honours no name role.
     *
     * @param value the header value, null when absent
     * @return true when the header is present
     */
    public static boolean nameReused(final String value) {

        return value != null;
    }
}
