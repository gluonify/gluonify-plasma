package io.gluonify.plasma.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.access.AppRoles.Grant;
import io.gluonify.plasma.access.AppRoles.Legacy;
import io.gluonify.plasma.access.AppRoles.LegacyKind;
import io.gluonify.plasma.access.AppRoles.Right;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Identity roles: round trip, strict reading, the retired name-scoped forms, and no ambiguity between them.
 *
 * @author David CABILLIC
 */
class AppRolesTest {

    private static final String UUID = "0f8c4d2e-5b6a-4c3d-9e8f-1a2b3c4d5e6f";
    private static final String OTHER_UUID = "1a2b3c4d-0000-4000-8000-000000000001";
    private static final String ORG_40 = "a" + "b".repeat(38) + "c";

    @Test
    void roundTripOfEveryRight() {

        final Map<Right, String> expected = Map.of(Right.READ, "gluonify:higgs:appid:acme:" + UUID + ":read",
                Right.WRITE, "gluonify:higgs:appid:acme:" + UUID + ":write",
                Right.DEPLOY, "gluonify:higgs:appid:acme:" + UUID + ":deploy",
                Right.LOGS, "gluonify:higgs:appid:acme:" + UUID + ":logs",
                Right.METRICS, "gluonify:higgs:appid:acme:" + UUID + ":metrics",
                Right.ALERTS, "gluonify:calorimeter:alerts:appid:acme:" + UUID);
        for (Right r : Right.values()) {
            final String role = AppRoles.of("acme", UUID, r);
            assertEquals(expected.get(r), role);
            assertEquals(Optional.of(new Grant("acme", UUID, r)), AppRoles.parse(role));
            assertEquals(role, AppRoles.parse(role).map(Grant::role).orElseThrow());
            assertEquals(r != Right.ALERTS, r.higgs());
            assertTrue(AppRoles.legacy(role).isEmpty(), "an identity role is not a retired role: " + role);
        }
        assertEquals(AppRoles.of("acme", UUID, Right.ALERTS), AppRoles.calorimeterAlerts("acme", UUID));
    }

    @Test
    void noOrganization() {

        final String role = AppRoles.of(null, UUID, Right.READ);
        assertEquals("gluonify:higgs:appid:-:" + UUID + ":read", role);
        assertEquals(role, AppRoles.of(AppRoles.NO_ORGANIZATION, UUID, Right.READ));
        final Grant g = AppRoles.parse(role).orElseThrow();
        assertEquals(AppRoles.NO_ORGANIZATION, g.organization());
        assertNull(g.organizationOrNull());
        assertEquals("acme", new Grant("acme", UUID, Right.READ).organizationOrNull());
        assertEquals("gluonify:calorimeter:alerts:appid:-:" + UUID, AppRoles.calorimeterAlerts(null, UUID));
    }

    @Test
    void appliesOnlyToTheSameUuidAndOrganization() {

        final Grant acme = new Grant("acme", UUID, Right.WRITE);
        assertTrue(acme.appliesTo("acme", UUID));
        assertFalse(acme.appliesTo("other", UUID), "organization reassigned");
        assertFalse(acme.appliesTo(null, UUID), "organization removed");
        assertFalse(acme.appliesTo("acme", OTHER_UUID), "name recreated");
        assertFalse(acme.appliesTo("acme", null), "no application under the name");
        final Grant none = new Grant(AppRoles.NO_ORGANIZATION, UUID, Right.READ);
        assertTrue(none.appliesTo(null, UUID));
        assertFalse(none.appliesTo("acme", UUID));
    }

    @Test
    void strictReading() {

        final String ok = AppRoles.of("acme", UUID, Right.READ);
        for (String bad : new String[] {null, "", "gluonify:higgs:apps:read", "gluonify:higgs:appid:", "gluonify:higgs:appid:acme:" + UUID,
            "gluonify:higgs:appid:acme:" + UUID + ":alerts", "gluonify:higgs:appid:acme:" + UUID + ":admin", ok.replace(UUID, UUID.toUpperCase(java.util.Locale.ROOT)),
            ok.replace(UUID, UUID.replace("-", "")), ok.replace("acme", "Acme"), ok.replace("acme", "_unassigned"), ok.replace("acme", ""),
            ok.replace("acme", "acme:x"), ok.replace("acme:", ""), ok + " ", " " + ok, ok.replace(":read", ":READ"), ok.replace("acme", "-acme"),
            "gluonify:calorimeter:alerts:appid:acme:" + UUID + ":read", "gluonify:calorimeter:alerts:appid:acme", "gluonify:charm:appid:acme:" + UUID + ":read",
            UUID + ":developer", "x".repeat(AppRoles.MAX_LENGTH + 1), AppRoles.calorimeterAlerts("acme", UUID) + "\n",
            AppRoles.calorimeterAlerts("acme", UUID) + "\u0000", ok + "\n", ok.replace("acme", "acme\u0000"), ok.replace("acme", "acm\u00e9"),
            ok.replace("acme", "\u0430cme"), ok.replace("acme", "acme\n"), ok.replace(UUID, UUID + "\n")}) {
            assertTrue(AppRoles.parse(bad).isEmpty(), String.valueOf(bad));
        }
    }

    @Test
    void lengthBound() {

        final String longest = AppRoles.calorimeterAlerts(ORG_40, UUID);
        assertEquals(AppRoles.MAX_LENGTH, longest.length());
        assertEquals(111, AppRoles.MAX_LENGTH);
        assertTrue(AppRoles.parse(longest).isPresent());
        final String higgs = AppRoles.of(ORG_40, UUID, Right.METRICS);
        assertEquals(106, higgs.length(), "longest Higgs identity role; above Charm's test-token bound of 100");
        assertTrue(AppRoles.parse(higgs).isPresent());
    }

    @Test
    void invalidArgumentsRefused() {

        assertThrows(IllegalArgumentException.class, () -> AppRoles.of("Acme", UUID, Right.READ));
        final String upper = UUID.toUpperCase(java.util.Locale.ROOT);
        assertThrows(IllegalArgumentException.class, () -> AppRoles.of("acme", upper, Right.READ));
        assertThrows(IllegalArgumentException.class, () -> AppRoles.of("acme", null, Right.READ));
        assertThrows(IllegalArgumentException.class, () -> AppRoles.of("acme", UUID, null));
        assertThrows(IllegalArgumentException.class, () -> AppRoles.calorimeterAlerts("acme", "shop"));
        assertThrows(IllegalArgumentException.class, () -> new Grant(null, UUID, Right.READ));
    }

    @Test
    void everyRetiredForm() {

        final Map<String, Legacy> forms = Map.of("gluonify:higgs:apps:shop:read", new Legacy(LegacyKind.APPS_READ, "shop"),
                "gluonify:higgs:apps:shop:write", new Legacy(LegacyKind.APPS_WRITE, "shop"),
                "gluonify:higgs:deploy:shop:write", new Legacy(LegacyKind.DEPLOY, "shop"),
                "gluonify:higgs:logs:app:shop", new Legacy(LegacyKind.LOGS, "shop"),
                "gluonify:higgs:metrics:app:shop", new Legacy(LegacyKind.METRICS, "shop"),
                "gluonify:calorimeter:alerts:app:shop", new Legacy(LegacyKind.ALERTS, "shop"),
                "gluonify:higgs:store:ns:media:read", new Legacy(LegacyKind.STORE_NS_READ, "media"),
                "gluonify:higgs:store:ns:media:write", new Legacy(LegacyKind.STORE_NS_WRITE, "media"));
        assertEquals(LegacyKind.values().length, forms.size());
        forms.forEach((role, legacy) -> {
            assertEquals(Optional.of(legacy), AppRoles.legacy(role), role);
            assertEquals(role, legacy.role());
            assertTrue(AppRoles.parse(role).isEmpty(), "a retired role is not an identity role: " + role);
        });
    }

    @Test
    void replacementOfARetiredRole() {

        assertEquals(Optional.of("gluonify:higgs:appid:acme:" + UUID + ":read"),
                new Legacy(LegacyKind.APPS_READ, "shop").identityRole("acme", UUID));
        assertEquals(Optional.of("gluonify:higgs:appid:-:" + UUID + ":deploy"), new Legacy(LegacyKind.DEPLOY, "shop").identityRole(null, UUID));
        assertEquals(Optional.of("gluonify:calorimeter:alerts:appid:acme:" + UUID), new Legacy(LegacyKind.ALERTS, "shop").identityRole("acme", UUID));
        assertEquals(Optional.of(Right.METRICS), LegacyKind.METRICS.replacement());
        assertTrue(new Legacy(LegacyKind.STORE_NS_WRITE, "media").identityRole("acme", UUID).isEmpty(), "namespace roles stay (D6)");
        assertTrue(LegacyKind.STORE_NS_READ.replacement().isEmpty());
        final Legacy shop = new Legacy(LegacyKind.LOGS, "shop");
        assertThrows(IllegalArgumentException.class, () -> shop.identityRole("acme", "shop"));
    }

    @Test
    void noAmbiguityWithAnApplicationNamedLikeAUuid() {

        assertEquals(Optional.of(new Legacy(LegacyKind.APPS_READ, UUID)), AppRoles.legacy("gluonify:higgs:apps:" + UUID + ":read"));
        assertTrue(AppRoles.parse("gluonify:higgs:apps:" + UUID + ":read").isEmpty());
        assertEquals(Optional.of(new Legacy(LegacyKind.APPS_WRITE, "appid")), AppRoles.legacy("gluonify:higgs:apps:appid:write"),
                "an application named appid is still a name");
        assertTrue(AppRoles.legacy("gluonify:higgs:appid:acme:" + UUID + ":write").isEmpty());
        assertTrue(AppRoles.parse("gluonify:higgs:apps:appid:write").isEmpty());
    }

    @Test
    void globalAndMalformedRolesAreNotRetiredRoles() {

        for (String other : new String[] {null, "", "gluonify:higgs:apps:read", "gluonify:higgs:apps:write", "gluonify:higgs:deploy:write",
            "gluonify:higgs:deploy:binary", "gluonify:higgs:metrics:read", "gluonify:higgs:logs:app:", "gluonify:higgs:metrics:app:*",
            "gluonify:higgs:apps:Shop:read", "gluonify:higgs:apps:sh:op:read", "gluonify:higgs:apps:-shop:read", "gluonify:higgs:store:ns:media",
            "gluonify:higgs:apps:" + "a".repeat(43) + ":read", "gluonify:calorimeter:alerts:app:", "org:developer",
            "gluonify:higgs:logs:app:" + "x".repeat(100)}) {
            assertTrue(AppRoles.legacy(other).isEmpty(), String.valueOf(other));
        }
        assertTrue(AppRoles.legacy("gluonify:higgs:apps:" + "a".repeat(42) + ":read").isPresent(), "longest name");
    }

    @Test
    void invalidRetiredRoleRefused() {

        assertThrows(IllegalArgumentException.class, () -> new Legacy(null, "shop"));
        assertThrows(IllegalArgumentException.class, () -> new Legacy(LegacyKind.LOGS, null));
        assertThrows(IllegalArgumentException.class, () -> new Legacy(LegacyKind.LOGS, "Shop"));
    }

    @Test
    void segmentAndOrganizationValidity() {

        assertEquals("-", AppRoles.organizationSegment(null));
        assertEquals("acme", AppRoles.organizationSegment("acme"));
        assertTrue(AppRoles.validOrganization("-"));
        assertTrue(AppRoles.validOrganization(ORG_40));
        assertFalse(AppRoles.validOrganization(ORG_40 + "d"));
        assertFalse(AppRoles.validOrganization(null));
        assertFalse(AppRoles.validOrganization("--"));
        assertNull(AppRoles.between("abc", "abcd", ""));
    }

    @Test
    void identityHeaders() {

        assertEquals("X-Gluonify-App-Uuid", AppIdentityHeaders.UUID);
        assertEquals("X-Gluonify-App-Organization", AppIdentityHeaders.ORGANIZATION);
        assertEquals("X-Gluonify-App-Created-At", AppIdentityHeaders.CREATED_AT);
        assertEquals("X-Gluonify-App-Name-Reused", AppIdentityHeaders.NAME_REUSED);
        assertTrue(AppIdentityHeaders.nameReused(AppIdentityHeaders.NAME_REUSED_VALUE));
        assertTrue(AppIdentityHeaders.nameReused("TRUE"), "fail closed: any value present reads as reused");
        assertFalse(AppIdentityHeaders.nameReused(null));
    }

    @Test
    void theGlobalPeerReadRoleIsNotARetiredNameRole() {
        assertTrue(AppRoles.legacy("gluonify:higgs:apps:versions:read").isEmpty(), "versions is a reserved application name in Higgs");
        assertTrue(AppRoles.legacy("gluonify:higgs:logs:app:versions").isEmpty());
        assertTrue(AppRoles.legacy("gluonify:higgs:apps:shop:read").isPresent());
    }
}
