package io.gluonify.plasma.access;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.gluonify.plasma.access.OrganizationClaim.Absent;
import io.gluonify.plasma.access.OrganizationClaim.Named;
import io.gluonify.plasma.access.OrganizationClaim.Unusable;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The three states of an organization claim: only a claim whose NAME is missing is absent, and a value that does not name exactly one organization is never read as absent.
 *
 * @author David CABILLIC
 */
class OrganizationClaimTest {

    private static final String CLAIM = "org";

    /** A value of a JSON library: only its text form tells what it is. */
    private record Node(String json) {

        @Override
        public String toString() {

            return json;
        }
    }

    private static OrganizationClaim read(final Object value) {

        final Map<String, Object> claims = new HashMap<>();
        claims.put(CLAIM, value);
        return OrganizationClaim.of(claims.keySet(), claims::get, CLAIM);
    }

    @Test
    void aClaimWhoseNameIsMissingIsAbsentWhateverTheLibraryAnswers() {

        assertEquals(new Absent(), OrganizationClaim.of(Set.of("sub"), name -> null, CLAIM));
        assertEquals(new Absent(), OrganizationClaim.of(Set.of("sub"), name -> Set.of(), "groups"), "an absent standard claim is answered by an empty set");
    }

    static Stream<Object> named() {

        return Stream.of("acme", "  acme ", new StringBuilder("acme"), List.of("acme"), Set.of("acme"),
                new Node("\"acme\""), new Node("\" acme\\u0020\""), List.of(new Node("\"acme\"")), new Node("[\"acme\"]"));
    }

    @ParameterizedTest
    @MethodSource("named")
    void aTextOrAListOfOneTextNamesTheOrganization(final Object value) {

        assertEquals(new Named("acme"), read(value));
    }

    static Stream<Object> unusable() {

        return Stream.of("", "  ", 12, 1.5, true, Map.of("id", "acme"), List.of(), Set.of(), List.of(List.of("acme")), List.of(12, "acme"), List.of(" "),
                Collections.singletonList(null), new Node("null"), new Node("12"), new Node("true"), new Node("{\"id\":\"acme\"}"),
                new Node("[]"), new Node("[[\"acme\"]]"), new Node("[null,\"acme\"]"), new Node("\"\""), new Node("\"cut"), List.of(new Node("null")),
                List.of(new Node("[\"acme\"]")), List.of("acme", "other"), new LinkedHashSet<>(List.of("acme", "other")), List.of("acme", "acme"),
                Arrays.asList("acme", null), new Node("[\"acme\",12]"), new Node("[\"acme\",\"other\"]"));
    }

    @ParameterizedTest
    @MethodSource("unusable")
    void aValueThatDoesNotNameExactlyOneIsPresentAndUnusable(final Object value) {

        assertEquals(new Unusable(), read(value));
    }

    @Test
    void aNullValueUnderAPresentNameIsUnusableToo() {

        assertEquals(new Unusable(), read(null));
    }

    @Test
    void withoutTheNamesAnyValueIsPresent() {

        assertEquals(new Absent(), OrganizationClaim.of(null, name -> null, CLAIM));
        assertEquals(new Unusable(), OrganizationClaim.of(null, name -> Set.of(), CLAIM));
        assertEquals(new Named("acme"), OrganizationClaim.of(null, name -> "acme", CLAIM));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Acme", "a b", "../x", "_unassigned", "\"acme\""})
    void aTextThatIsNoIdentifierIsUnusableForAServiceThatAsks(final String value) {

        assertEquals(new Named(value), read(value));
        assertEquals(new Unusable(), read(value).identifier());
    }

    @Test
    void theOtherStatesAreTheirOwnIdentifier() {

        assertEquals(new Named("acme"), read("acme").identifier());
        assertEquals(new Absent(), new Absent().identifier());
        assertEquals(new Unusable(), new Unusable().identifier());
    }
}
