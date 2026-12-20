package io.gluonify.plasma.ws;

import io.gluonify.plasma.Instance;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Reading and writing rules of the application identities the agent messages carry (round 77): an identity is an {@link Instance#stateIdentity()}; on
 * read, a blank, {@code null} or malformed value is absent (one bad value never makes a message unreadable); on write, a present malformed value is refused.
 * Absent means unknown, never empty.
 *
 * @author David CABILLIC
 */
final class AppIdentities {

    private static final String SHAPE = ": invalid state identity (at most " + Instance.STATE_IDENTITY_MAX_LENGTH
            + " characters among a-z, 0-9, ':', '.', '_' and '-', starting with a-z or 0-9, other than legacy and legacy-*)";

    private AppIdentities() {

        // static rules only
    }

    /**
     * An identity as received: kept when well-formed, otherwise absent.
     *
     * @param identity the received value, or null
     * @return the identity, or null when blank, null or malformed
     */
    static String received(final String identity) {

        return Instance.isStateIdentity(identity) ? identity : null;
    }

    /**
     * Identities per application as received: entries with a well-formed identity, in the received order; never null, cannot be changed.
     *
     * @param identities application name -> identity, or null
     * @return the well-formed entries; empty when none
     */
    static Map<String, String> receivedMap(final Map<String, String> identities) {

        if (identities == null || identities.isEmpty()) {
            return Map.of();
        }
        final Map<String, String> kept = new LinkedHashMap<>();
        identities.forEach((app, identity) -> {
            if (app != null && Instance.isStateIdentity(identity)) {
                kept.put(app, identity);
            }
        });
        return kept.isEmpty() ? Map.of() : Collections.unmodifiableMap(kept);
    }

    /**
     * An identity to write, checked.
     *
     * @param identity the identity, or null
     * @param message name of the message, for the refusal
     * @return the identity, or null when null or blank (absent)
     * @throws IllegalArgumentException when the identity is present and malformed
     */
    static String checked(final String identity, final String message) {

        if (identity == null || identity.isBlank()) {
            return null;
        }
        if (!Instance.isStateIdentity(identity)) {
            throw new IllegalArgumentException(message + SHAPE);
        }
        return identity;
    }

    /**
     * Which application names a request may give an identity for: those it lists.
     *
     * @param apps the application names of the request, or null
     * @return true for a listed name
     */
    static Predicate<String> listedIn(final List<String> apps) {

        return app -> apps != null && apps.contains(app);
    }

    /**
     * Identities per application to write, checked: a null or blank identity is left out (unknown), any other must be well-formed and its application known.
     *
     * @param identities application name -> identity, or null
     * @param known which application names the message may name
     * @param message name of the message, for the refusal
     * @return the entries kept, in the given order; never null, cannot be changed
     * @throws IllegalArgumentException when an identity is malformed or its application is not one the message may name
     */
    static Map<String, String> checkedMap(final Map<String, String> identities, final Predicate<String> known, final String message) {

        if (identities == null || identities.isEmpty()) {
            return Map.of();
        }
        final Map<String, String> kept = new LinkedHashMap<>();
        identities.forEach((app, identity) -> {
            final String value = checked(identity, message);
            if (value == null) {
                return;
            }
            if (!known.test(app)) {
                throw new IllegalArgumentException(message + ": identity of an application the message does not name");
            }
            kept.put(app, value);
        });
        return kept.isEmpty() ? Map.of() : Collections.unmodifiableMap(kept);
    }
}
