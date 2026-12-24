package io.gluonify.plasma.access;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.gluonify.plasma.access.OrganizationClaim.Named;
import io.gluonify.plasma.access.OrganizationClaim.Unusable;
import jakarta.json.Json;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;
import java.io.StringReader;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link OrganizationClaim} on the values the JWT library of the services really gives: JSON-P. Here because the SDK itself has no JSON-P on its classpath.
 *
 * @author David CABILLIC
 */
class OrganizationClaimJsonTest {

    private static OrganizationClaim read(final String json) {

        try (JsonReader reader = Json.createReader(new StringReader("[" + json + "]"))) {
            final JsonValue value = reader.readArray().get(0);
            return OrganizationClaim.of(Set.of("org"), name -> value, "org");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"acme\"", "[\"acme\"]", "\"\\u0061cme\""})
    void aJsonTextOrAListOfOneTextNamesTheOrganization(final String json) {

        assertEquals(new Named("acme"), read(json));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"\"", "\" \"", "12", "true", "{\"id\": \"acme\"}", "[]", "[[\"acme\"]]", "[null, \"acme\"]", "[12]", "[\"acme\", 12]", "[\"acme\", \"other\"]"})
    void anyOtherJsonValueIsPresentAndUnusable(final String json) {

        assertEquals(new Unusable(), read(json));
    }
}
