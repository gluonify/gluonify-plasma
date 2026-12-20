package io.gluonify.plasma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.gluonify.plasma.ws.Msg;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The application identity in the agent messages (round 77): the identity the agent starts in {@link Msg.TokensRequest#identities()} and
 * {@link Msg.ServiceTokensRequest#identities()}, the identity a Top change was meant for in {@link Msg.Redeploy#identities()}, and the identity the agent
 * actually read, echoed in {@link Msg.Logs#identity()}, {@link Msg.LogsChunk#identity()} and {@link Msg.InstanceReport#identity()}; features
 * {@link Msg#AGENT_FEATURE_IDENTITY_ECHO} and {@link Msg#FEATURE_IDENTITY_ECHO}. Fixtures {@code ws/*-identity.json} of the six messages; additive both ways,
 * tolerant on read, strict on write.
 *
 * @author David CABILLIC
 */
class IdentityEchoContractTest {

    private static final String SHOP_UUID = "0b6f7c1e-0000-4000-8000-000000000001";

    private static final String ADMIN_UUID = "0b6f7c1e-0000-4000-8000-000000000002";

    private static final String SHOP = "shop";

    private static final String BLOG = "blog";

    private static final String TOP = "top";

    private static final String SHOP_ADMIN = "shop-admin";

    private static final String TOP_IDENTITY = Instance.PLATFORM_PREFIX + TOP;

    private static final String LINES = "line 1\nline 2\n";

    private static final String BAD = "Bad/Identity";

    private static final String TOKENS = "tokens-request";

    private static final String SERVICE_TOKENS = "service-tokens-request";

    private static final String REDEPLOY = "redeploy";

    private static final String LOGS = "logs";

    private static final String LOGS_CHUNK = "logs-chunk";

    private static final String INSTANCE_REPORT = "instance-report";

    /** Same reading rule as the agent's and the control-plane's channel (Quarkus' mapper): unknown properties are ignored. */
    private static final JsonMapper LENIENT = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private final JsonMapper json = JsonMapper.builder().build();

    private static String fixture(final String name) throws IOException {

        try (InputStream in = IdentityEchoContractTest.class.getResourceAsStream("/ws/" + name + "-identity.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The fixture as an older peer writes it: without the identity fields. */
    private static String older(final String text) {

        return text.replaceFirst(",\"identities\":\\{[^}]*}", "").replaceFirst(",\"identity\":\"[^\"]*\"", "");
    }

    private static Map<String, String> ordered(final String... pairs) {

        final Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    private static Msg.InstanceReport report(final String identity) {

        return new Msg.InstanceReport(23, 200, null, "shop-0", "stopped", 1734600000000L, false, 12.5, 1024.0, true, 1734599990000L, null, 2,
                List.of("line 1", "line 2"), 1734600005000L, identity);
    }

    /** The identity part of one of the six messages: a map for the requests, a string (or null) for the echoes. */
    private static Object identityPart(final Msg msg) {

        // the SDK is built for Java 17: no pattern in a switch
        if (msg instanceof Msg.TokensRequest m) {
            return m.identities();
        }
        if (msg instanceof Msg.ServiceTokensRequest m) {
            return m.identities();
        }
        if (msg instanceof Msg.Redeploy m) {
            return m.identities();
        }
        if (msg instanceof Msg.Logs m) {
            return m.identity();
        }
        if (msg instanceof Msg.LogsChunk m) {
            return m.identity();
        }
        return assertInstanceOf(Msg.InstanceReport.class, msg).identity();
    }

    @ParameterizedTest
    @ValueSource(strings = {TOKENS, SERVICE_TOKENS, REDEPLOY, LOGS, LOGS_CHUNK, INSTANCE_REPORT})
    void theFixtureIsWrittenBackByteForByte(final String name) throws IOException {

        final String text = fixture(name);
        assertEquals(text, json.writeValueAsString(json.readValue(text, Msg.class)) + "\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {TOKENS, SERVICE_TOKENS, REDEPLOY, LOGS, LOGS_CHUNK, INSTANCE_REPORT})
    void anOlderAgentsMessageReadsWithoutIdentityAndWritesBackUnchanged(final String name) throws IOException {

        final String text = older(fixture(name));
        assertFalse(text.contains("\"identit"), text);
        final Object part = identityPart(json.readValue(text, Msg.class));
        assertTrue(part == null || Map.of().equals(part), "absent reads as unknown: " + part);
        assertEquals(text, json.writeValueAsString(json.readValue(text, Msg.class)) + "\n", "an older agent's message reads and writes as before");
    }

    @Test
    void theFixturesHoldWhatTheWritersBuild() throws IOException {

        assertEquals(new Msg.TokensRequest(7, List.of(SHOP, BLOG)).withIdentities(Map.of(SHOP, SHOP_UUID)), json.readValue(fixture(TOKENS), Msg.class));
        assertEquals(new Msg.ServiceTokensRequest(8, List.of(SHOP, TOP)).withIdentities(ordered(SHOP, SHOP_UUID, TOP, TOP_IDENTITY)),
                json.readValue(fixture(SERVICE_TOKENS), Msg.class));
        assertEquals(new Msg.Redeploy(SHOP, 12).withIdentities(ordered(SHOP, SHOP_UUID, SHOP_ADMIN, ADMIN_UUID)), json.readValue(fixture(REDEPLOY), Msg.class));
        assertEquals(new Msg.Logs(21, 200, LINES).withIdentity(SHOP_UUID), json.readValue(fixture(LOGS), Msg.class));
        assertEquals(new Msg.LogsChunk(22, 200, "line 3\n", false).withIdentity(SHOP_UUID), json.readValue(fixture(LOGS_CHUNK), Msg.class));
        assertEquals(report(null).withIdentity(SHOP_UUID), json.readValue(fixture(INSTANCE_REPORT), Msg.class));
    }

    @Test
    void anOlderControlPlaneReadsTheMessagesAndIgnoresTheIdentities() throws IOException {

        assertEquals(new PreviousMsg.TokensRequest(7, List.of(SHOP, BLOG)), LENIENT.readValue(fixture(TOKENS), PreviousMsg.class));
        assertEquals(new PreviousMsg.ServiceTokensRequest(8, List.of(SHOP, TOP)), LENIENT.readValue(fixture(SERVICE_TOKENS), PreviousMsg.class));
        assertEquals(new PreviousMsg.Redeploy(SHOP, 12), LENIENT.readValue(fixture(REDEPLOY), PreviousMsg.class));
        assertEquals(new PreviousMsg.Logs(21, 200, LINES), LENIENT.readValue(fixture(LOGS), PreviousMsg.class));
        assertEquals(new PreviousMsg.LogsChunk(22, 200, "line 3\n", false), LENIENT.readValue(fixture(LOGS_CHUNK), PreviousMsg.class));
        final PreviousMsg.InstanceReport report = assertInstanceOf(PreviousMsg.InstanceReport.class, LENIENT.readValue(fixture(INSTANCE_REPORT), PreviousMsg.class));
        assertEquals(new PreviousMsg.InstanceReport(23, 200, "shop-0", "stopped", List.of("line 1", "line 2"), 1734600005000L), report);
    }

    @Test
    void theCompatibilityConstructorsAreKeptAndWriteNoIdentity() {

        assertEquals(new Msg.TokensRequest(7, List.of(SHOP), null), new Msg.TokensRequest(7, List.of(SHOP)));
        assertEquals(new Msg.ServiceTokensRequest(8, List.of(SHOP), Map.of()), new Msg.ServiceTokensRequest(8, List.of(SHOP)));
        assertEquals(new Msg.Redeploy(SHOP, 12, null), new Msg.Redeploy(SHOP, 12));
        assertEquals(new Msg.Logs(21, 404, null, null), new Msg.Logs(21, 404, null));
        assertEquals(new Msg.LogsChunk(22, 200, LINES, true, null), new Msg.LogsChunk(22, 200, LINES, true));
        final Msg.InstanceReport plain = new Msg.InstanceReport(23, 200, null, "shop-0", "stopped", 1734600000000L, false, 12.5, 1024.0, true, 1734599990000L, null, 2,
                List.of("line 1", "line 2"), 1734600005000L);
        assertEquals(report(null), plain);
        assertEquals("{\"t\":\"tokens-request\",\"id\":7,\"apps\":[\"shop\"]}", json.writeValueAsString(new Msg.TokensRequest(7, List.of(SHOP))), "the form an older agent writes");
        assertEquals("{\"t\":\"redeploy\",\"ns\":\"shop\",\"rev\":12}", json.writeValueAsString(new Msg.Redeploy(SHOP, 12)));
        assertEquals("{\"t\":\"logs\",\"id\":21,\"status\":404,\"text\":null}", json.writeValueAsString(new Msg.Logs(21, 404, null)));
        assertFalse(json.writeValueAsString(plain).contains("identity"));
        assertFalse(json.writeValueAsString(new Msg.LogsChunk(22, 200, LINES, true)).contains("identity"));
        assertFalse(json.writeValueAsString(new Msg.ServiceTokensRequest(8, List.of(SHOP))).contains("identities"));
    }

    @Test
    void aBlankOrMalformedEchoReadsAsAbsent() {

        for (final String bad : new String[] {" ", "", BAD, "Shop", Instance.LEGACY_MARK, Instance.LEGACY_MARK + "-1734600000", "x".repeat(Instance.STATE_IDENTITY_MAX_LENGTH + 1)}) {
            assertNull(new Msg.Logs(21, 200, LINES, bad).identity(), bad);
            assertNull(new Msg.LogsChunk(22, 200, LINES, false, bad).identity(), bad);
            assertNull(report(bad).identity(), bad);
        }
        assertEquals(TOP_IDENTITY, new Msg.Logs(21, 200, LINES, TOP_IDENTITY).identity(), "a platform identity is an identity");
    }

    @Test
    void oneBadEntryNeverDropsTheRequest() {

        final String text = "{\"t\":\"tokens-request\",\"id\":7,\"apps\":[\"shop\",\"blog\",\"top\",\"gdown\"],\"identities\":{\"blog\":\"" + BAD + "\",\"top\":\"" + TOP_IDENTITY
                + "\",\"gdown\":\"\",\"x\":null,\"shop\":\"" + SHOP_UUID + "\"}}";
        final Msg.TokensRequest read = assertInstanceOf(Msg.TokensRequest.class, json.readValue(text, Msg.class));
        assertEquals(List.of(TOP, SHOP), List.copyOf(read.identities().keySet()), "the well-formed entries, in the received order");
        assertEquals(Map.of(TOP, TOP_IDENTITY, SHOP, SHOP_UUID), read.identities());
        assertEquals(List.of(SHOP, BLOG, TOP, "gdown"), read.apps(), "the rest of the request is intact");
        final Map<String, String> nullKey = new HashMap<>();
        nullKey.put(null, SHOP_UUID);
        nullKey.put(SHOP_ADMIN, BAD);
        assertEquals(Map.of(), new Msg.Redeploy(SHOP, 12, nullKey).identities(), "nothing well-formed: empty, never null");
        assertEquals(Map.of(), new Msg.ServiceTokensRequest(8, List.of(SHOP), Map.of()).identities());
    }

    @Test
    void theIdentitiesCannotBeChanged() {

        final Msg.Redeploy redeploy = new Msg.Redeploy(SHOP, 12, ordered(SHOP, SHOP_UUID));
        final Map<String, String> identities = redeploy.identities();
        assertThrows(UnsupportedOperationException.class, () -> identities.put(SHOP_ADMIN, ADMIN_UUID));
        final Map<String, String> source = ordered(SHOP, SHOP_UUID);
        final Msg.TokensRequest request = new Msg.TokensRequest(7, List.of(SHOP), source);
        source.put(SHOP, ADMIN_UUID);
        assertEquals(SHOP_UUID, request.identities().get(SHOP), "a copy, not a view of the caller's map");
    }

    @Test
    void theWritersKeepTheGivenOrderAndLeaveUnknownIdentitiesOut() {

        final Msg.ServiceTokensRequest request = new Msg.ServiceTokensRequest(8, List.of(SHOP, TOP, BLOG)).withIdentities(ordered(TOP, TOP_IDENTITY, BLOG, " ", SHOP, SHOP_UUID));
        assertEquals("{\"t\":\"service-tokens-request\",\"id\":8,\"apps\":[\"shop\",\"top\",\"blog\"],\"identities\":{\"top\":\"" + TOP_IDENTITY + "\",\"shop\":\"" + SHOP_UUID + "\"}}",
                json.writeValueAsString(request));
        assertEquals(Map.of(), new Msg.TokensRequest(7, List.of(SHOP)).withIdentities(ordered(SHOP, null)).identities(), "null is unknown");
        assertEquals(Map.of(), new Msg.Redeploy(SHOP, 12).withIdentities(null).identities());
        assertEquals(new Msg.Redeploy(SHOP, 12), new Msg.Redeploy(SHOP, 12).withIdentities(Map.of()), "an empty map is no identity");
        assertNull(new Msg.Logs(21, 200, LINES).withIdentity(" ").identity(), "blank is unknown");
        assertNull(new Msg.LogsChunk(22, 200, LINES, false).withIdentity(null).identity());
        assertNull(report(null).withIdentity("").identity());
    }

    @Test
    void theWritersRefuseAMalformedIdentity() {

        final Msg.Logs logs = new Msg.Logs(21, 200, LINES);
        assertThrows(IllegalArgumentException.class, () -> logs.withIdentity(BAD));
        final Msg.LogsChunk chunk = new Msg.LogsChunk(22, 200, LINES, false);
        assertThrows(IllegalArgumentException.class, () -> chunk.withIdentity(Instance.LEGACY_MARK));
        final Msg.InstanceReport report = report(null);
        assertThrows(IllegalArgumentException.class, () -> report.withIdentity("a/b"));
        final Map<String, String> badShop = Map.of(SHOP, BAD);
        final Msg.TokensRequest tokens = new Msg.TokensRequest(7, List.of(SHOP));
        assertThrows(IllegalArgumentException.class, () -> tokens.withIdentities(badShop));
        final Msg.Redeploy redeploy = new Msg.Redeploy(SHOP, 12);
        assertThrows(IllegalArgumentException.class, () -> redeploy.withIdentities(badShop));
    }

    @Test
    void theWritersRefuseAnIdentityForAnApplicationTheMessageDoesNotName() {

        final Map<String, String> blog = Map.of(BLOG, SHOP_UUID);
        final Msg.TokensRequest tokens = new Msg.TokensRequest(7, List.of(SHOP));
        assertThrows(IllegalArgumentException.class, () -> tokens.withIdentities(blog), "not requested");
        final Msg.ServiceTokensRequest service = new Msg.ServiceTokensRequest(8, null);
        assertThrows(IllegalArgumentException.class, () -> service.withIdentities(blog), "a request without applications names none");
        final Map<String, String> notAName = Map.of("Shop_Admin", SHOP_UUID);
        final Msg.Redeploy redeploy = new Msg.Redeploy(SHOP, 12);
        assertThrows(IllegalArgumentException.class, () -> redeploy.withIdentities(notAName), "not an application name");
    }

    @Test
    void theAgentAnnouncesTheFeature() {

        assertEquals("identity-echo", Msg.AGENT_FEATURE_IDENTITY_ECHO);
        assertTrue(new Msg.Hello("n-1", "s", List.of(Msg.AGENT_FEATURE_APP_IDENTITY, Msg.AGENT_FEATURE_IDENTITY_ECHO)).supports(Msg.AGENT_FEATURE_IDENTITY_ECHO));
        assertTrue(new Msg.Enroll("t", "", 1024, "amd64", null, List.of(Msg.AGENT_FEATURE_IDENTITY_ECHO)).supports(Msg.AGENT_FEATURE_IDENTITY_ECHO));
        assertFalse(new Msg.Hello("n-1", "s", List.of(Msg.AGENT_FEATURE_APP_IDENTITY)).supports(Msg.AGENT_FEATURE_IDENTITY_ECHO), "app-identity alone is not the echo");
    }

    @Test
    void theControlPlaneAnnouncesTheFeature() {

        assertEquals("identity-echo", Msg.FEATURE_IDENTITY_ECHO);
        assertTrue(new Msg.Welcome("n-1", List.of(Msg.FEATURE_IDENTITY_ECHO)).features().contains(Msg.FEATURE_IDENTITY_ECHO));
        assertTrue(new Msg.Enrolled("n-1", "s", List.of(Msg.FEATURE_IDENTITY_ECHO)).features().contains(Msg.FEATURE_IDENTITY_ECHO));
        assertFalse(new Msg.Welcome("n-1").features().contains(Msg.FEATURE_IDENTITY_ECHO), "an older control-plane announces nothing");
    }

    /** The six messages as a peer built before round 77 reads them (the instance report reduced). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = PreviousMsg.TokensRequest.class, name = TOKENS),
            @JsonSubTypes.Type(value = PreviousMsg.ServiceTokensRequest.class, name = SERVICE_TOKENS),
            @JsonSubTypes.Type(value = PreviousMsg.Redeploy.class, name = REDEPLOY),
            @JsonSubTypes.Type(value = PreviousMsg.Logs.class, name = LOGS),
            @JsonSubTypes.Type(value = PreviousMsg.LogsChunk.class, name = LOGS_CHUNK),
            @JsonSubTypes.Type(value = PreviousMsg.InstanceReport.class, name = INSTANCE_REPORT)})
    sealed interface PreviousMsg {

        /**
         * The former token request.
         *
         * @param id   request identifier
         * @param apps application names
         */
        record TokensRequest(long id, List<String> apps) implements PreviousMsg {
        }

        /**
         * The former service token request.
         *
         * @param id   request identifier
         * @param apps application names
         */
        record ServiceTokensRequest(long id, List<String> apps) implements PreviousMsg {
        }

        /**
         * The former redeploy order.
         *
         * @param ns  Top namespace
         * @param rev revision
         */
        record Redeploy(String ns, long rev) implements PreviousMsg {
        }

        /**
         * The former logs reply.
         *
         * @param id     request identifier
         * @param status status
         * @param text   lines
         */
        record Logs(long id, int status, String text) implements PreviousMsg {
        }

        /**
         * The former logs chunk.
         *
         * @param id     follow identifier
         * @param status status
         * @param text   lines
         * @param end    last chunk
         */
        record LogsChunk(long id, int status, String text, boolean end) implements PreviousMsg {
        }

        /**
         * The former instance report, reduced.
         *
         * @param id       request identifier
         * @param status   status
         * @param instance instance name
         * @param state    state
         * @param logs     log tail
         * @param at       reply time
         */
        record InstanceReport(long id, int status, String instance, String state, List<String> logs, long at) implements PreviousMsg {
        }
    }
}
