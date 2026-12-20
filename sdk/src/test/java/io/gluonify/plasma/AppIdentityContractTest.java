package io.gluonify.plasma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.gluonify.plasma.ws.Msg;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The application identity contract between the control-plane and the agent (round 69): {@link Instance#stateIdentity()} and {@link Instance#nameReused()},
 * {@link Msg.Desired#purge()} with {@link Msg.Purge}, {@link Msg.State#purged()}, {@link Msg#AGENT_FEATURE_APP_IDENTITY} and {@link AppSpec#withUuid(String)}.
 * Fixtures {@code ws/instance-identity.json}, {@code ws/desired-purge.json} and {@code ws/state-purged.json}; additive both ways.
 *
 * @author David CABILLIC
 */
class AppIdentityContractTest {

    private static final String SHOP_UUID = "0b6f7c1e-0000-4000-8000-000000000001";

    private static final String BLOG_UUID = "7d1e2a3b-0000-4000-8000-000000000002";

    private static final String OLD_SHOP_UUID = "3f2b8c1e-0000-4000-8000-000000000003";

    private static final String PLATFORM_GDOWN = "platform:gdown";

    private static final String STATE_IDENTITY = "stateIdentity";

    private static final String NAME_REUSED = "nameReused";

    private static final String SHOP = "shop";

    /** Same reading rule as the agent's and the control-plane's channel (Quarkus' mapper): unknown properties are ignored. */
    private static final JsonMapper LENIENT = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private final JsonMapper json = JsonMapper.builder().build();

    private static String fixture(final String name) throws IOException {

        try (InputStream in = AppIdentityContractTest.class.getResourceAsStream("/ws/" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Instance replica() {

        return new Instance(SHOP, 0, "registry.example.org/shop:1.0", 8080, 20000, 64, null, 3L, 0, false, null, null, null, null, null, null, null, null, "acme",
                SHOP_UUID);
    }

    private static Msg.Desired desired(final List<Msg.Purge> purge) {

        return new Msg.Desired(List.of(replica()), List.of(), "lab", Map.of(), Map.of(), null, List.of(), null, List.of(), null, Map.of(), Map.of(), null, purge);
    }

    private static Msg.State state(final List<String> purged) {

        return new Msg.State(List.of(), List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), Map.of(), Map.of(), purged);
    }

    @Test
    void theInstanceFixtureIsWrittenBackByteForByte() throws IOException {

        final String text = fixture("instance-identity");
        final Instance read = json.readValue(text, Instance.class);
        assertEquals(SHOP_UUID, read.stateIdentity());
        assertEquals(Boolean.TRUE, read.nameReused());
        assertEquals(replica().withState(true, false).withIdentity(SHOP_UUID, true), read);
        assertEquals(text, json.writeValueAsString(read) + "\n");
    }

    @Test
    void theCopiesKeepTheIdentity() {

        final Instance marked = replica().withIdentity(SHOP_UUID, true);
        final Instance first = marked.withState(true, true).withFreshState("gdown-2-2");
        assertEquals(SHOP_UUID, first.stateIdentity(), "withState and withFreshState keep the identity");
        assertEquals(Boolean.TRUE, first.nameReused());
        assertEquals("gdown-2-2", first.freshState());
        assertEquals(first, first.withState(true, true).withFreshState("gdown-2-2"));
        assertEquals(SHOP_UUID, marked.withState(false, false).stateIdentity());
        assertEquals(SHOP_UUID, marked.withFreshState(null).stateIdentity());
        assertEquals(Boolean.TRUE, marked.withFreshState(null).nameReused());
        assertEquals("gdown-2-2", first.withIdentity(PLATFORM_GDOWN, false).freshState(), "withIdentity keeps the rest");
    }

    @Test
    void blankFalseAndAbsentAreOneValue() {

        assertEquals(replica(), replica().withIdentity(" ", false), "stable equality of the desired state");
        assertNull(replica().withIdentity("", true).stateIdentity());
        assertNull(replica().withIdentity(null, false).nameReused(), "false is stored as absent");
        assertEquals(Boolean.TRUE, replica().withIdentity(null, true).nameReused(), "the name mark does not depend on the identity");
        assertNull(replica().stateIdentity(), "compatibility constructor: no identity");
        assertNull(replica().nameReused());
    }

    @Test
    void aMalformedIdentityIsRefused() {

        final Instance plain = replica();
        assertThrows(IllegalArgumentException.class, () -> plain.withIdentity("a/b", false), "a path separator");
        assertThrows(IllegalArgumentException.class, () -> plain.withIdentity(" " + SHOP_UUID, false), "not stripped: refused");
        assertThrows(IllegalArgumentException.class, () -> plain.withIdentity("shop@old", false), "the agent's retired-uid separator");
        final String tooLong = "x".repeat(Instance.STATE_IDENTITY_MAX_LENGTH + 1);
        assertThrows(IllegalArgumentException.class, () -> plain.withIdentity(tooLong, false), "too long");
        assertEquals(64, Instance.STATE_IDENTITY_MAX_LENGTH);
        assertEquals("x".repeat(64), plain.withIdentity("x".repeat(64), false).stateIdentity());
        assertEquals(PLATFORM_GDOWN, plain.withIdentity(PLATFORM_GDOWN, false).stateIdentity());
        assertEquals("a-z_0.9:", plain.withIdentity("a-z_0.9:", false).stateIdentity());
        assertFalse(Instance.isStateIdentity(null));
        assertFalse(Instance.isStateIdentity(""));
        assertFalse(Instance.isStateIdentity("é"));
    }

    @Test
    void theAgentsOwnMarksAndPathShapesAreNotIdentities() {

        assertEquals("legacy", Instance.LEGACY_MARK);
        assertEquals("platform:", Instance.PLATFORM_PREFIX);
        assertFalse(Instance.isStateIdentity(Instance.LEGACY_MARK), "the mark of pre-upgrade state");
        assertFalse(Instance.isStateIdentity("legacy-1734600000"), "the name of a retired pre-upgrade uid");
        assertTrue(Instance.isStateIdentity("legacyx"), "only the mark and legacy-*");
        assertFalse(Instance.isStateIdentity("Shop"), "lowercase only (case-insensitive host file systems)");
        assertFalse(Instance.isStateIdentity(".."));
        assertFalse(Instance.isStateIdentity("."));
        assertFalse(Instance.isStateIdentity("-x"), "starts with a letter or a digit");
        assertTrue(Instance.isStateIdentity(Instance.PLATFORM_PREFIX + "gdown"));
        final Instance plain = replica();
        assertThrows(IllegalArgumentException.class, () -> plain.withIdentity(Instance.LEGACY_MARK, false));
        assertFalse(json.readValue(json.writeValueAsString(plain).replaceFirst("}$", ",\"stateIdentity\":\"legacy\"}"), Instance.class).identityValid());
    }

    @Test
    void aMalformedIdentityIsReadAndMarkedInvalid() {

        final Instance read = json.readValue(json.writeValueAsString(replica()).replaceFirst("}$", ",\"stateIdentity\":\"../x\"}"), Instance.class);
        assertEquals("../x", read.stateIdentity(), "kept as received: never read as absent");
        assertFalse(read.identityValid(), "the agent holds this replica alone");
        assertTrue(replica().identityValid(), "absent is valid");
        assertTrue(replica().withIdentity(SHOP_UUID, false).identityValid());
        assertEquals("a b", new Instance(SHOP, 0, null, 8080, 20000, 64, null, 0L, 0, false, null, null, null, null, null, null, null, null, null, null, null, null, null,
                "a b", null).stateIdentity(), "the canonical constructor never refuses");
    }

    @Test
    void aDesiredStateWithOneBadEntryStillReads() {

        final Instance good = replica().withIdentity(SHOP_UUID, false);
        final String goodText = json.writeValueAsString(good);
        final String badText = goodText.replace("\"app\":\"shop\"", "\"app\":\"blog\"").replace(SHOP_UUID + "\"}", "Bad/Identity\"}");
        final String text = "{\"t\":\"desired\",\"desired\":[" + goodText + "," + badText + "],\"controlPlanes\":[],\"purge\":["
                + "{\"app\":\"../etc\",\"identity\":\"" + OLD_SHOP_UUID + "\",\"dryRun\":false},"
                + "{\"app\":\"shop\",\"identity\":\"a/b\",\"dryRun\":false},"
                + "{\"app\":\"shop\",\"identity\":\"" + OLD_SHOP_UUID + "\",\"dryRun\":false}]}";
        final Msg.Desired read = assertInstanceOf(Msg.Desired.class, json.readValue(text, Msg.class));
        assertEquals(List.of(good, read.desired().get(1)), read.desired(), "the good replica is intact");
        assertEquals("blog", read.desired().get(1).app());
        assertFalse(read.desired().get(1).identityValid());
        assertEquals(List.of(false, false, true), read.purge().stream().map(Msg.Purge::valid).toList());
        assertEquals(Msg.Purge.of(SHOP, OLD_SHOP_UUID, true), read.purge().get(2), "the good entry is intact");
    }

    @Test
    void theControlPlaneAnnouncesTheFeature() {

        assertEquals("app-identity", Msg.FEATURE_APP_IDENTITY);
        assertTrue(new Msg.Welcome("n-1", List.of(Msg.FEATURE_APP_IDENTITY)).features().contains(Msg.FEATURE_APP_IDENTITY));
        assertTrue(new Msg.Enrolled("n-1", "s", List.of(Msg.FEATURE_APP_IDENTITY)).features().contains(Msg.FEATURE_APP_IDENTITY));
        assertFalse(new Msg.Welcome("n-1").features().contains(Msg.FEATURE_APP_IDENTITY), "an older control-plane announces nothing");
    }

    @Test
    void theConstructorOfTwentyThreeComponentsIsKept() {

        final Instance marked = new Instance(SHOP, 0, "registry.example.org/shop:1.0", 8080, 20000, 64, null, 3L, 0, false, null, null, null, null, null, null, null, null,
                "acme", SHOP_UUID, true, true, "id-1");
        assertEquals(replica().withState(true, true).withFreshState("id-1"), marked);
        assertNull(marked.stateIdentity(), "compatibility constructor of 23 components: no identity");
        assertNull(marked.nameReused());
    }

    @Test
    void anAbsentIdentityIsNotWritten() {

        final String plain = json.writeValueAsString(replica());
        assertFalse(plain.contains(STATE_IDENTITY), plain);
        assertFalse(plain.contains(NAME_REUSED), plain);
        final String strictRead = json.writeValueAsString(json.readValue(plain, Instance.class));
        assertEquals(plain, strictRead, "a replica of an older control-plane reads and writes as before");
    }

    @Test
    void anOlderAgentIgnoresTheIdentity() throws IOException {

        final PreviousInstance older = LENIENT.readValue(fixture("instance-identity"), PreviousInstance.class);
        assertEquals(new PreviousInstance(SHOP, 0, SHOP_UUID, true, null, null), older, "an older agent reads the rest");
    }

    @Test
    void theAgentAnnouncesTheFeature() {

        assertEquals("app-identity", Msg.AGENT_FEATURE_APP_IDENTITY);
        assertTrue(new Msg.Hello("n-1", "s", List.of(Msg.AGENT_FEATURE_APP_IDENTITY)).supports(Msg.AGENT_FEATURE_APP_IDENTITY));
        assertTrue(new Msg.Enroll("t", "", 1024, "amd64", null, List.of(Msg.AGENT_FEATURE_APP_IDENTITY)).supports(Msg.AGENT_FEATURE_APP_IDENTITY));
        assertFalse(new Msg.Hello("n-1", "s").supports(Msg.AGENT_FEATURE_APP_IDENTITY), "an older agent announces nothing");
    }

    @Test
    void theDesiredFixtureIsWrittenBackByteForByte() throws IOException {

        final String text = fixture("desired-purge");
        final Msg.Desired read = assertInstanceOf(Msg.Desired.class, json.readValue(text, Msg.class));
        assertEquals(List.of(new Msg.Purge("blog", BLOG_UUID, true), new Msg.Purge(SHOP, OLD_SHOP_UUID, false)), read.purge());
        assertEquals(SHOP_UUID, read.desired().get(0).stateIdentity());
        assertEquals(text, json.writeValueAsString(read) + "\n");
    }

    @Test
    void onlyAnExplicitFalseErases() {

        assertTrue(new Msg.Purge(SHOP, OLD_SHOP_UUID, false).erases());
        assertFalse(new Msg.Purge(SHOP, OLD_SHOP_UUID, true).erases());
        assertEquals(Boolean.TRUE, new Msg.Purge(SHOP, OLD_SHOP_UUID, null).dryRun(), "absent reads as a dry run");
        final Msg.Purge absent = json.readValue("{\"app\":\"shop\",\"identity\":\"" + OLD_SHOP_UUID + "\"}", Msg.Purge.class);
        assertFalse(absent.erases(), "a reader that lost the field never erases");
        final Msg.Purge nulled = json.readValue("{\"app\":\"shop\",\"identity\":\"" + OLD_SHOP_UUID + "\",\"dryRun\":null}", Msg.Purge.class);
        assertFalse(nulled.erases());
        assertFalse(json.writeValueAsString(nulled).contains("erases"), "the helper is not on the wire");
    }

    @Test
    void anExplicitFalseIsWrittenWhateverTheDefaultInclusion() {

        final JsonMapper nonDefault = JsonMapper.builder()
                .changeDefaultPropertyInclusion(incl -> JsonInclude.Value.construct(JsonInclude.Include.NON_DEFAULT, JsonInclude.Include.NON_DEFAULT)).build();
        final String text = nonDefault.writeValueAsString(desired(List.of(Msg.Purge.of(SHOP, OLD_SHOP_UUID, true))));
        assertTrue(text.contains("\"dryRun\":false"), text);
        final String entry = nonDefault.writeValueAsString(Msg.Purge.of(SHOP, OLD_SHOP_UUID, true));
        assertTrue(nonDefault.readValue(entry, Msg.Purge.class).erases(), entry);
    }

    @Test
    void aMalformedPurgeEntryIsInvalidAndRefusedToWriters() {

        assertFalse(new Msg.Purge(null, OLD_SHOP_UUID, true).valid());
        assertFalse(new Msg.Purge("../etc", OLD_SHOP_UUID, true).valid(), "the agent builds paths from the name");
        assertFalse(new Msg.Purge("Shop", OLD_SHOP_UUID, true).valid());
        assertFalse(new Msg.Purge(SHOP, null, true).valid(), "an identity is required");
        assertFalse(new Msg.Purge(SHOP, " ", true).valid());
        assertFalse(new Msg.Purge(SHOP, "a/b", false).valid());
        assertTrue(new Msg.Purge(SHOP, OLD_SHOP_UUID, false).valid());
        assertFalse(new Msg.Purge("gdown", PLATFORM_GDOWN, false).valid(), "platform state is never purged");
        assertFalse(new Msg.Purge(SHOP, "legacy-1734600000", false).valid(), "pre-upgrade state is never purged");
        assertThrows(IllegalArgumentException.class, () -> Msg.Purge.of("gdown", PLATFORM_GDOWN, false));
        assertThrows(IllegalArgumentException.class, () -> Msg.Purge.of("../etc", OLD_SHOP_UUID, true));
        assertThrows(IllegalArgumentException.class, () -> Msg.Purge.of(SHOP, "a/b", true));
        assertEquals(new Msg.Purge(SHOP, OLD_SHOP_UUID, false), Msg.Purge.of(SHOP, OLD_SHOP_UUID, true), "of(erase = true) is dryRun false");
        assertEquals(Boolean.TRUE, Msg.Purge.of(SHOP, OLD_SHOP_UUID, false).dryRun());
    }

    @Test
    void thePurgeListIsNeverNullAndCannotBeChanged() {

        final List<Msg.Purge> source = new ArrayList<>(List.of(new Msg.Purge(SHOP, OLD_SHOP_UUID, true)));
        final Msg.Desired d = desired(source);
        source.clear();
        assertEquals(1, d.purge().size());
        final List<Msg.Purge> purge = d.purge();
        assertThrows(UnsupportedOperationException.class, purge::clear);
        assertTrue(desired(null).purge().isEmpty());
        assertTrue(assertInstanceOf(Msg.Desired.class, json.readValue("{\"t\":\"desired\",\"desired\":[],\"controlPlanes\":[],\"purge\":null}", Msg.class)).purge().isEmpty());
    }

    @Test
    void theDesiredConstructorOfThirteenComponentsIsKept() {

        final Msg.Desired old = new Msg.Desired(List.of(replica()), List.of(), "lab", Map.of(), Map.of(), null, List.of(), null, List.of(), null, Map.of(), Map.of(), null);
        assertTrue(old.purge().isEmpty());
        assertEquals(desired(List.of()), old);
        assertTrue(new Msg.Desired(List.of(), List.of()).purge().isEmpty(), "and the older ones");
    }

    @Test
    void anEmptyPurgeListIsNotWritten() {

        final String text = json.writeValueAsString(desired(List.of()));
        assertFalse(text.contains("\"purge\""), text);
        assertFalse(json.writeValueAsString(state(null)).contains("\"purged\""));
    }

    @Test
    void anOlderAgentReadsTheDesiredStateAndIgnoresPurge() throws IOException {

        final PreviousMsg.Desired older = assertInstanceOf(PreviousMsg.Desired.class, LENIENT.readValue(fixture("desired-purge"), PreviousMsg.class));
        assertEquals("lab", older.envName());
        assertEquals(1, older.desired().size());
        assertEquals(List.of("10.0.0.2"), older.nodes());
    }

    @Test
    void theStateFixtureIsWrittenBackByteForByte() throws IOException {

        final String text = fixture("state-purged");
        final Msg.State read = assertInstanceOf(Msg.State.class, json.readValue(text, Msg.class));
        assertEquals(List.of(BLOG_UUID), read.purged());
        assertEquals(Map.of("conf-0", Msg.HELD_EXIT_78), read.held());
        assertEquals(text, json.writeValueAsString(read) + "\n");
    }

    @Test
    void theOldStateFixturesAreUnchanged() throws IOException {

        final String held = fixture("state-held");
        assertEquals(held, json.writeValueAsString(json.readValue(held, Msg.class)) + "\n");
        assertTrue(assertInstanceOf(Msg.State.class, json.readValue(fixture("state-previous"), Msg.class)).purged().isEmpty(), "an older agent purged nothing");
        assertEquals(fixture("state-purged").replace(",\"purged\":[\"" + BLOG_UUID + "\"]", ""), held, "the new fixture only adds purged");
    }

    @Test
    void thePurgedListIsNeverNullAndCannotBeChanged() {

        final List<String> source = new ArrayList<>(List.of(BLOG_UUID));
        final Msg.State s = state(source);
        source.clear();
        assertEquals(List.of(BLOG_UUID), s.purged());
        final List<String> purged = s.purged();
        assertThrows(UnsupportedOperationException.class, purged::clear);
        final Msg.State old = new Msg.State(List.of(), List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), Map.of(), Map.of());
        assertTrue(old.purged().isEmpty(), "the constructor of nine components is kept");
        assertEquals(state(null), old);
    }

    @Test
    void thePurgedIdentitiesAreNotValidated() {

        final Msg.State read = assertInstanceOf(Msg.State.class, json.readValue("{\"t\":\"state\",\"running\":[],\"ready\":[],\"purged\":[\"Bad/Id\",\"legacy\"]}", Msg.class));
        assertEquals(List.of("Bad/Id", Instance.LEGACY_MARK), read.purged(), "the heartbeat stays readable");
    }

    @Test
    void anOlderControlPlaneReadsTheStateAndIgnoresPurged() throws IOException {

        final PreviousMsg.State older = assertInstanceOf(PreviousMsg.State.class, LENIENT.readValue(fixture("state-purged"), PreviousMsg.class));
        assertEquals(List.of("shop-0"), older.running());
        assertEquals(Map.of("conf-0", Msg.HELD_EXIT_78), older.held());
    }

    @Test
    void theControlPlaneKeepsAnApplicationsFirstUuid() {

        final AppSpec spec = new AppSpec(SHOP, "registry.example.org/shop:1.0", 1, 8080, 64, null, null, OLD_SHOP_UUID).withOrganization("acme");
        final AppSpec kept = spec.withUuid(SHOP_UUID);
        assertEquals(SHOP_UUID, kept.uuid());
        assertEquals(spec, kept.withUuid(OLD_SHOP_UUID), "nothing else changes");
        assertNull(spec.withUuid(null).uuid());
        assertThrows(IllegalArgumentException.class, () -> spec.withUuid("not-a-uuid"));
    }

    @Test
    void anApplicationNameIsADnsLabel() {

        assertTrue(AppSpec.isName(SHOP));
        assertTrue(AppSpec.isName("a-" + "b".repeat(40)), "42 characters");
        assertFalse(AppSpec.isName("a" + "b".repeat(42)), "43 characters");
        assertFalse(AppSpec.isName(null));
        assertFalse(AppSpec.isName("-shop"));
        assertFalse(AppSpec.isName("shop-"));
        assertFalse(AppSpec.isName("../etc"));
        assertTrue(AppSpec.isName("api"), "the shape only: a specification refuses the reserved names");
        assertThrows(IllegalArgumentException.class, () -> new AppSpec("api", "registry.example.org/api:1.0", 1, 8080, 64, null));
    }

    /**
     * A replica as an agent built before the identity reads it.
     *
     * @param app        application
     * @param index      replica index
     * @param uuid       application uuid
     * @param stateful   stateful mark
     * @param initialize first-start mark
     * @param freshState fresh-state identity
     * @author David CABILLIC
     */
    record PreviousInstance(String app, int index, String uuid, Boolean stateful, Boolean initialize, String freshState) {
    }

    /** The agent protocol as an agent or a control-plane built before round 69 reads it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes({@JsonSubTypes.Type(value = PreviousMsg.Desired.class, name = "desired"), @JsonSubTypes.Type(value = PreviousMsg.State.class, name = "state")})
    sealed interface PreviousMsg {

        /**
         * The former desired state, with its thirteen components.
         *
         * @param desired              instances
         * @param controlPlanes        control-planes
         * @param envName              environment
         * @param services             services
         * @param secrets              secrets
         * @param nodeAddress          node address
         * @param nodes                nodes
         * @param wireguard            mesh
         * @param overlayControlPlanes control-planes in the mesh
         * @param store                storage nodes
         * @param sleeping             sleep states
         * @param pins                 image digests
         * @param tokenPolicy          token policy digest
         */
        record Desired(List<PreviousInstance> desired, List<String> controlPlanes, String envName, Map<String, String> services, Map<String, String> secrets, String nodeAddress,
                       List<String> nodes, Msg.Wg wireguard, List<String> overlayControlPlanes, Msg.Store store, Map<String, String> sleeping, Map<String, Msg.ImagePin> pins,
                       String tokenPolicy) implements PreviousMsg {
        }

        /**
         * The former state, with its nine components.
         *
         * @param running     running instances
         * @param ready       ready instances
         * @param generations generations
         * @param metrics     measurements
         * @param failures    failure texts
         * @param host        host
         * @param startups    startup times
         * @param pins        image digests
         * @param held        held instances
         */
        record State(List<String> running, List<String> ready, Map<String, Long> generations, Map<String, Double> metrics, Map<String, String> failures, Msg.Host host,
                     Map<String, Msg.Startup> startups, Map<String, Msg.ImagePin> pins, Map<String, String> held) implements PreviousMsg {
        }
    }
}
