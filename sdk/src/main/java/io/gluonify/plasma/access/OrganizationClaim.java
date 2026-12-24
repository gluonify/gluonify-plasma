package io.gluonify.plasma.access;

import io.gluonify.plasma.Organizations;
import io.gluonify.plasma.services.internal.Json;
import java.util.Collection;
import java.util.function.Function;

/**
 * The organization claim of a token in its three states: {@link Absent}, {@link Named}, or {@link Unusable} (present, but null, blank, a number, a boolean, an
 * object, a list that does not hold exactly one text). A list of several is refused like in {@link CustomerAccess}: nothing says which one counts. A service that reads the third state as the first gives the token its default
 * organization, or the view of the platform: a {@code switch} over this type does not compile until it says what happens to it.
 *
 * <pre>{@code
 * return switch (OrganizationClaim.of(jwt.getClaimNames(), jwt::getClaim, config.orgClaim())) {
 *     case Absent() -> config.defaultOrganization();
 *     case Named(var organization) -> organization;
 *     case Unusable() -> throw new ForbiddenException("the organization of the token is not usable");
 * };
 * }</pre>
 *
 * <p>Pure Java, no JWT nor JSON library needed: a value is a plain Java value, or that of a library whose text form is JSON (JSON-P, Jackson).
 *
 * @author David CABILLIC
 */
public sealed interface OrganizationClaim {

    /** The token does not carry the claim. */
    record Absent() implements OrganizationClaim {
    }

    /**
     * The claim names something.
     *
     * @param name the text of the claim, or of the only value of a list, trimmed and never empty; not checked further, see {@link #identifier()}
     */
    record Named(String name) implements OrganizationClaim {
    }

    /** The token carries the claim and its value does not name exactly one organization: to be refused, never read as absent. */
    record Unusable() implements OrganizationClaim {
    }

    /**
     * Reads the claim. Its presence is decided by the claim names, never by the value: a JWT library answers an absent claim with a standard name
     * ({@code groups}) by an empty set, and a claim that is null in the token by nothing at all.
     *
     * @param names  the names of the claims of the token ({@code jwt.getClaimNames()}, or the keys of the identity's attributes); null when they are not known,
     *               which makes any value a present one
     * @param values gives the value of a claim ({@code jwt::getClaim})
     * @param claim  the name of the claim
     * @return its state
     */
    static OrganizationClaim of(final Collection<String> names, final Function<String, Object> values, final String claim) {

        if (names != null && !names.contains(claim)) {
            return new Absent();
        }
        final Object value = values.apply(claim);
        if (names == null && value == null) {
            return new Absent();
        }
        final String name = text(value, true);
        return name.isEmpty() ? new Unusable() : new Named(name);
    }

    /**
     * The same claim, unusable when its text is not an organization identifier ({@link Organizations#isValid}).
     *
     * @return this claim, or {@link Unusable}
     */
    default OrganizationClaim identifier() {

        return this instanceof final Named named && !Organizations.isValid(named.name()) ? new Unusable() : this;
    }

    /** The trimmed text of a value, or of the only value of a list when lists are allowed; empty when it is not a text. */
    private static String text(final Object value, final boolean lists) {

        if (value instanceof final CharSequence text) {
            return text.toString().strip();
        }
        if (value instanceof final Collection<?> list) {
            return lists && list.size() == 1 ? text(list.iterator().next(), false) : "";
        }
        final String json = String.valueOf(value);
        if (!json.startsWith("\"") && !json.startsWith("[")) {
            return ""; // null, a number, a boolean, an object
        }
        try {
            return text(Json.parse(json), lists);
        }
        catch (final IllegalArgumentException e) {
            return ""; // the text form of something else than JSON
        }
    }
}
