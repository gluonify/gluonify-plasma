package io.gluonify.plasma.access;

import io.gluonify.plasma.Organizations;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Roles bound to an application <b>identity</b> (round 84, decision of the user of 2026-12-21): the organization and the uuid ({@code spec.uuid}) of the
 * application, never its name, so that a grant dies with the application and never applies to a later application that reuses the name.
 *
 * <pre>
 * gluonify:higgs:appid:&lt;org&gt;:&lt;uuid&gt;:&lt;right&gt;      right = read | write | deploy | logs | metrics
 * gluonify:calorimeter:alerts:appid:&lt;org&gt;:&lt;uuid&gt;
 * </pre>
 *
 * {@code <org>} is an organization identifier ({@link Organizations#PATTERN}) or {@value #NO_ORGANIZATION} for an application attached to none;
 * {@code <uuid>} is the lowercase canonical form {@code 8-4-4-4-12}. A service honours an identity role only when the application currently under the
 * name has exactly that uuid and that organization ({@link Grant#appliesTo}).
 *
 * <p>The <b>retired</b> name-scoped forms ({@code gluonify:higgs:apps:<name>:read|write}, {@code deploy:<name>:write}, {@code logs:app:<name>},
 * {@code metrics:app:<name>}, {@code store:ns:<ns>:read|write} and {@code gluonify:calorimeter:alerts:app:<name>}) are recognised by {@link #legacy}, for
 * the deprecation warnings, the cut-off and the migration. A uuid is a valid application name, so the identity grammar uses its own segment
 * ({@code appid}) and never reads {@code apps:<uuid>:read} as an identity role.
 *
 * <p>Identity roles are at most {@value #MAX_LENGTH} characters: they are <b>not</b> test-token roles (gluonify-charm's {@code TestTokens} caps a role
 * at 100 characters); they are granted to platform accounts, groups and claim rules. Pure functions, Java 17, no framework.
 *
 * @author David CABILLIC
 */
public final class AppRoles {

    /** Organization segment of an application attached to no organization (platform components, admin builds). */
    public static final String NO_ORGANIZATION = "-";

    /** Prefix of the Higgs identity roles. */
    public static final String HIGGS_PREFIX = "gluonify:higgs:appid:";

    /** Prefix of the Calorimeter alert-rule identity role. */
    public static final String CALORIMETER_ALERTS_PREFIX = "gluonify:calorimeter:alerts:appid:";

    /** Lowercase canonical uuid, the form of {@code spec.uuid}. */
    public static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** Longest identity role: the alert role with a 40-character organization (111 characters). */
    public static final int MAX_LENGTH = CALORIMETER_ALERTS_PREFIX.length() + 40 + 1 + 36;

    /** Application or namespace name of the retired roles (the Higgs name grammar). */
    static final Pattern NAME = Pattern.compile("[a-z0-9](?:[-a-z0-9]{0,40}[a-z0-9])?");

    /** Bound on the length of a retired role read back (the longest is 74 characters). */
    private static final int LEGACY_MAX_LENGTH = 100;

    /**
     * Application names Higgs reserves ({@code versions}: {@code gluonify:higgs:apps:versions:read} is the global peer-read role, never the role of an
     * application), so no role naming them is a retired name-scoped role.
     */
    static final java.util.Set<String> RESERVED_NAMES = java.util.Set.of("versions");

    private static final char SEPARATOR = ':';

    private static final String READ_SUFFIX = ":read";

    private static final String WRITE_SUFFIX = ":write";

    private static final String HIGGS_APPS = "gluonify:higgs:apps:";

    private static final String HIGGS_STORE_NS = "gluonify:higgs:store:ns:";

    private AppRoles() {
    }

    /**
     * Right given by an identity role, with the shape of its role string.
     *
     * @author David CABILLIC
     */
    public enum Right {

        /** Read the application: specification, versions, logs, metrics, report, usage. */
        READ(HIGGS_PREFIX, READ_SUFFIX),

        /** Change the application (implies {@link #READ} in Higgs): put, patch, delete, redeploy, rollback, sleep, wake. */
        WRITE(HIGGS_PREFIX, WRITE_SUFFIX),

        /** Deploy the application: put, patch, redeploy, rollback; never delete. */
        DEPLOY(HIGGS_PREFIX, ":deploy"),

        /** Read the application's logs (follow included) and report; Calorimeter log search. */
        LOGS(HIGGS_PREFIX, ":logs"),

        /** Read the application's metrics, report and usage; Calorimeter series, dashboard, alerts read, usage lines. */
        METRICS(HIGGS_PREFIX, ":metrics"),

        /** Write the application's Calorimeter alert rules. */
        ALERTS(CALORIMETER_ALERTS_PREFIX, "");

        private final String prefix;
        private final String suffix;

        Right(final String prefix, final String suffix) {

            this.prefix = prefix;
            this.suffix = suffix;
        }

        /**
         * Whether the right is a Higgs right (all but {@link #ALERTS}, a Calorimeter right).
         *
         * @return true for a {@value AppRoles#HIGGS_PREFIX} role
         */
        public boolean higgs() {

            return HIGGS_PREFIX.equals(prefix);
        }

        /**
         * Role string of this right for one identity, without validation (see {@link Grant}).
         *
         * @param organization organization segment
         * @param uuid         application uuid
         * @return the role string
         */
        String role(final String organization, final String uuid) {

            return prefix + organization + SEPARATOR + uuid + suffix;
        }

        /**
         * The {@code <org>:<uuid>} part of {@code role} when it has the shape of this right, unvalidated.
         *
         * @param role role string
         * @return the middle part, or null when the role does not have this shape
         */
        String middle(final String role) {

            return between(role, prefix, suffix);
        }
    }

    /**
     * A valid identity role.
     *
     * @param organization the organization identifier, or {@value AppRoles#NO_ORGANIZATION}
     * @param uuid         the application uuid, lowercase canonical
     * @param right        the right it gives
     * @author David CABILLIC
     */
    public record Grant(String organization, String uuid, Right right) {

        /**
         * Validates the identity.
         *
         * @throws IllegalArgumentException when the organization, the uuid or the right is invalid
         */
        public Grant {
            if (!validOrganization(organization)) {
                throw new IllegalArgumentException("app role: invalid organization");
            }
            if (uuid == null || !UUID.matcher(uuid).matches()) {
                throw new IllegalArgumentException("app role: invalid application uuid (lowercase 8-4-4-4-12)");
            }
            if (right == null) {
                throw new IllegalArgumentException("app role: right missing");
            }
        }

        /**
         * The role string.
         *
         * @return {@code gluonify:higgs:appid:<org>:<uuid>:<right>} or {@code gluonify:calorimeter:alerts:appid:<org>:<uuid>}
         */
        public String role() {

            return right.role(organization, uuid);
        }

        /**
         * The organization as an {@code AppSpec} holds it.
         *
         * @return the organization, null for {@value AppRoles#NO_ORGANIZATION}
         */
        public String organizationOrNull() {

            return NO_ORGANIZATION.equals(organization) ? null : organization;
        }

        /**
         * Whether the grant applies to the application currently under a name: same uuid and same organization.
         *
         * @param currentOrganization organization of that application, null when it is attached to none
         * @param currentUuid         uuid of that application, null when there is none
         * @return true only when both match
         */
        public boolean appliesTo(final String currentOrganization, final String currentUuid) {

            return uuid.equals(currentUuid) && organization.equals(organizationSegment(currentOrganization));
        }
    }

    /**
     * Kind of a retired name-scoped role, with its shape and the identity right that replaces it.
     *
     * @author David CABILLIC
     */
    public enum LegacyKind {

        /** {@code gluonify:higgs:apps:<name>:read}. */
        APPS_READ(HIGGS_APPS, READ_SUFFIX, Right.READ),

        /** {@code gluonify:higgs:apps:<name>:write}. */
        APPS_WRITE(HIGGS_APPS, WRITE_SUFFIX, Right.WRITE),

        /** {@code gluonify:higgs:deploy:<name>:write}. */
        DEPLOY("gluonify:higgs:deploy:", WRITE_SUFFIX, Right.DEPLOY),

        /** {@code gluonify:higgs:logs:app:<name>}. */
        LOGS("gluonify:higgs:logs:app:", "", Right.LOGS),

        /** {@code gluonify:higgs:metrics:app:<name>}. */
        METRICS("gluonify:higgs:metrics:app:", "", Right.METRICS),

        /** {@code gluonify:calorimeter:alerts:app:<name>}. */
        ALERTS("gluonify:calorimeter:alerts:app:", "", Right.ALERTS),

        /** {@code gluonify:higgs:store:ns:<ns>:read}: namespace-scoped, no identity replacement (decision D6). */
        STORE_NS_READ(HIGGS_STORE_NS, READ_SUFFIX, null),

        /** {@code gluonify:higgs:store:ns:<ns>:write}: namespace-scoped, no identity replacement (decision D6). */
        STORE_NS_WRITE(HIGGS_STORE_NS, WRITE_SUFFIX, null);

        private final String prefix;
        private final String suffix;
        private final Right replacement;

        LegacyKind(final String prefix, final String suffix, final Right replacement) {

            this.prefix = prefix;
            this.suffix = suffix;
            this.replacement = replacement;
        }

        /**
         * The identity right that replaces this kind.
         *
         * @return the right, empty for a storage namespace role
         */
        public Optional<Right> replacement() {

            return Optional.ofNullable(replacement);
        }

        /**
         * Role string of this kind for a name, without validation.
         *
         * @param name application or namespace name
         * @return the role string
         */
        String role(final String name) {

            return prefix + name + suffix;
        }

        /**
         * The name in {@code role} when it has the shape of this kind.
         *
         * @param role role string
         * @return the name, or null when the role does not have this shape or the name is invalid
         */
        String nameIn(final String role) {

            final String name = between(role, prefix, suffix);
            return name != null && NAME.matcher(name).matches() ? name : null;
        }
    }

    /**
     * A retired name-scoped role.
     *
     * @param kind its kind
     * @param name the application (or storage namespace) name it names
     * @author David CABILLIC
     */
    public record Legacy(LegacyKind kind, String name) {

        /**
         * Validates the role.
         *
         * @throws IllegalArgumentException when the kind is missing or the name invalid
         */
        public Legacy {
            if (kind == null || name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("app role: invalid retired role");
            }
        }

        /**
         * The role string.
         *
         * @return the retired role, as it is granted
         */
        public String role() {

            return kind.role(name);
        }

        /**
         * The identity role that replaces this one for a given application identity (the migration's output).
         *
         * @param organization organization of the application, null or {@value AppRoles#NO_ORGANIZATION} when it is attached to none
         * @param uuid         uuid of the application
         * @return the identity role, empty for a storage namespace role
         * @throws IllegalArgumentException when the organization or the uuid is invalid
         */
        public Optional<String> identityRole(final String organization, final String uuid) {

            return kind.replacement().map(r -> of(organization, uuid, r));
        }
    }

    /**
     * Identity role string.
     *
     * @param organization organization identifier, null or {@value #NO_ORGANIZATION} for an application attached to none
     * @param uuid         application uuid, lowercase canonical
     * @param right        the right
     * @return the role string
     * @throws IllegalArgumentException when an argument is invalid
     */
    public static String of(final String organization, final String uuid, final Right right) {

        return new Grant(organizationSegment(organization), uuid, right).role();
    }

    /**
     * Calorimeter alert-rule identity role.
     *
     * @param organization organization identifier, null or {@value #NO_ORGANIZATION} for an application attached to none
     * @param uuid         application uuid, lowercase canonical
     * @return {@code gluonify:calorimeter:alerts:appid:<org>:<uuid>}
     * @throws IllegalArgumentException when an argument is invalid
     */
    public static String calorimeterAlerts(final String organization, final String uuid) {

        return of(organization, uuid, Right.ALERTS);
    }

    /**
     * Strict reading of an identity role: anything else (a global role, a retired role, a malformed or non-canonical identity) is empty.
     *
     * @param role role string, possibly null or untrusted
     * @return the grant, or empty
     */
    public static Optional<Grant> parse(final String role) {

        if (role == null || role.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        for (Right r : Right.values()) {
            final String middle = r.middle(role);
            if (middle != null) {
                return grant(middle, r);
            }
        }
        return Optional.empty();
    }

    private static Optional<Grant> grant(final String middle, final Right right) {

        final int at = middle.indexOf(SEPARATOR);
        if (at < 0) {
            return Optional.empty();
        }
        final String organization = middle.substring(0, at);
        final String uuid = middle.substring(at + 1);
        if (!validOrganization(organization) || !UUID.matcher(uuid).matches()) {
            return Optional.empty();
        }
        return Optional.of(new Grant(organization, uuid, right));
    }

    /**
     * Recognises a retired name-scoped role.
     *
     * @param role role string, possibly null or untrusted
     * @return the retired role, or empty (identity roles, global roles and anything malformed included)
     */
    public static Optional<Legacy> legacy(final String role) {

        if (role == null || role.length() > LEGACY_MAX_LENGTH) {
            return Optional.empty();
        }
        for (LegacyKind k : LegacyKind.values()) {
            final String name = k.nameIn(role);
            if (name != null) {
                return RESERVED_NAMES.contains(name) ? Optional.empty() : Optional.of(new Legacy(k, name));
            }
        }
        return Optional.empty();
    }

    /**
     * The non-empty text of {@code role} between {@code prefix} and {@code suffix}.
     *
     * @param role   role string
     * @param prefix expected start
     * @param suffix expected end, possibly empty
     * @return the text between them, or null when the role does not have that shape
     */
    static String between(final String role, final String prefix, final String suffix) {

        if (role.length() <= prefix.length() + suffix.length() || !role.startsWith(prefix) || !role.endsWith(suffix)) {
            return null;
        }
        return role.substring(prefix.length(), role.length() - suffix.length());
    }

    /**
     * The organization segment of an application: its organization, or {@value #NO_ORGANIZATION} when it is attached to none.
     *
     * @param organization the organization of an {@code AppSpec}, possibly null
     * @return the segment
     */
    public static String organizationSegment(final String organization) {

        return organization == null ? NO_ORGANIZATION : organization;
    }

    /**
     * Whether a role or statement organization segment is valid.
     *
     * @param organization the segment
     * @return true for {@value #NO_ORGANIZATION} or a valid organization identifier
     */
    public static boolean validOrganization(final String organization) {

        return NO_ORGANIZATION.equals(organization) || Organizations.isValid(organization);
    }
}
