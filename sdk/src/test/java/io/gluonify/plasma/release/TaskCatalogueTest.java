package io.gluonify.plasma.release;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class TaskCatalogueTest {
    static final String B = TaskCatalogue.BOOTSTRAP, A = TaskCatalogue.AGENT;

    static Map<String, String> higgs() {
        return new HashMap<>(Map.of("version", "1.2.3", "zone", "apps.example.org", "publicIp", "203.0.113.10,2001:db8::1", "httpUrl", "https://cp2.example.org:8081",
                "nodeId", "cp2", "advertise", "cp2.example.org", "seed", "cp1.example.org:8081", "seedToken", "0123456789abcdef"));
    }

    @Test void validTasks() {
        assertEquals(Map.of(), TaskCatalogue.validate("report-status", Map.of(), B));
        TaskCatalogue.validate("install-strange", Map.of("version", "1.2.3", "role", "worker", "runtime", "process", "address", "10.0.0.5", "wireguard", "true"), B);
        TaskCatalogue.validate("install-higgs", higgs(), B);
        TaskCatalogue.validate("update", Map.of("component", "strange", "version", "1.3.0"), A);
        TaskCatalogue.validate("rollback", Map.of("component", "higgs"), A);
        TaskCatalogue.validate("uninstall", Map.of("component", "all", "purge", "false"), A);
    }

    @Test void unknownOrAbsentTypeRefused() {
        for (String t : new String[]{"exec", "shell", "install-strange ", "INSTALL-STRANGE", "", null, "../report-status", "report-status;id"})
            assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate(t, Map.of(), B), String.valueOf(t));
    }

    @Test void outOfModeTaskRefused() {
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-higgs", higgs(), A));
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("update", Map.of("component", "strange", "version", "1.3.0"), B));
    }

    @Test void invalidParametersRefused() {
        var base = Map.of("version", "1.2.3", "role", "worker");
        for (String[] bad : new String[][]{{"version", "1.2"}, {"version", "1.2.3; rm -rf /"}, {"version", "$(id)"}, {"role", "root"}, {"role", "worker --token x"}, {"runtime", "docker"},
                {"address", "-x"}, {"address", "a b"}, {"address", "a;b"}, {"address", "`id`"}, {"address", "../x"}, {"wireguard", "yes"}, {"version", "1.2.3\n"}}) {
            var p = new HashMap<>(base);
            p.put(bad[0], bad[1]);
            assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-strange", p, B), bad[0] + "=" + bad[1]);
        }
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-strange", Map.of("version", "1.2.3"), B)); // role obligatoire
        var extra = new HashMap<>(base);
        extra.put("command", "id");
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-strange", extra, B)); // unknown parameter
        var long1 = new HashMap<>(base);
        long1.put("address", "a".repeat(600));
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-strange", long1, B));
        var nul = new HashMap<String, String>(base);
        nul.put("address", null);
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-strange", nul, B));
    }

    @Test void pathOrUrlParametersRefused() {
        for (String v : List.of("/etc/passwd", "../../x", "file:///etc/x", "http://evil/x.sh", "a/b"))
            assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("update", Map.of("component", v, "version", "1.0.0"), A), v);
        var h = higgs();
        h.put("httpUrl", "https://cp2.example.org/../x");
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-higgs", h, B));
    }

    @Test void raftTlsIsAnOptionalBoolean() {
        var h = higgs();
        h.put("raftTls", "true");
        assertEquals("true", TaskCatalogue.validate("install-higgs", h, B).get("raftTls"));
        for (String v : List.of("on", "yes", "TRUE", "true --x", "")) {
            var bad = higgs();
            bad.put("raftTls", v);
            assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-higgs", bad, B), v);
        }
        var strange = new HashMap<>(Map.of("version", "1.2.3", "role", "worker", "raftTls", "true"));
        assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-strange", strange, B)); // only a control-plane takes it
    }

    private static final String CA = "MIIB+/09".repeat(75);

    private static void accepted(final String seed, final String ca) {
        final var p = higgs();
        p.put("seed", seed);
        if (ca != null) p.put("seedCa", ca);
        assertEquals(p, TaskCatalogue.validate("install-higgs", p, B));
    }

    private static void refused(final String seed, final String ca, final String message) {
        final var p = higgs();
        p.put("seed", seed);
        if (ca != null) p.put("seedCa", ca);
        final var e = assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-higgs", p, B), seed + " / " + ca);
        assertEquals(message, e.getMessage());
    }

    @Test void seedIsAHostPortOrAnHttpsOrigin() {
        final String longest = "a".repeat(253);
        for (final String seed : List.of("cp1.example.org:8081", "10.0.0.5:8081", "https:8081", longest + ":65535", "https://cp1.example.org", "https://cp1.example.org:8444",
                "https://10.0.0.5:8444", "https://cp1", "https://" + longest + ":65535")) {
            accepted(seed, null);
        }
    }

    @Test void anyOtherSeedIsRefused() {
        final String tooLong = "a".repeat(254);
        for (final String seed : List.of("", "cp1.example.org", "http://cp1.example.org:8081", "http://cp1.example.org", "HTTPS://cp1.example.org", "ftp://cp1.example.org",
                "https://", "https://:8444", "https:///etc", "https:/cp1.example.org", "//cp1.example.org:8444", "https://https://cp1.example.org",
                "https://cp1.example.org/", "https://cp1.example.org:8444/join", "https://cp1.example.org/../x", "cp1.example.org:8081/x",
                "https://cp1.example.org?a=b", "https://cp1.example.org#x", "https://cp1.example.org:8444?a", "https://cp1.example.org:8444#x",
                "https://user@cp1.example.org", "https://user:secret@cp1.example.org:8444", "https://cp1.example.org@evil.example",
                "https://cp1.example.org:", "https://cp1.example.org:port", "https://cp1.example.org:123456", "https://cp1.example.org:-1", "https://-x.example.org",
                "https://CP1.example.org", "https://[2001:db8::1]:8444", "https://cp1.example.org\\x", "https://cp1_a.example.org",
                "https://" + tooLong, "https://" + tooLong + ":8444", tooLong + ":8081", "https://" + "a".repeat(2000))) {
            refused(seed, null, "invalid value for \"seed\"");
        }
    }

    @Test void theSeedPortIsBetween1And65535WithoutALeadingZero() {
        for (final String origin : List.of("cp1.example.org", "https", "https://cp1.example.org")) {
            for (final String port : List.of("1", "443", "9999", "10000", "65535")) {
                accepted(origin + ":" + port, null);
            }
            for (final String port : List.of("0", "00000", "00443", "0443", "65536", "99999")) {
                refused(origin + ":" + port, null, "invalid value for \"seed\"");
            }
        }
    }

    @Test void theLongestInstallHiggsFitsInTheTotal() {
        final String host = "a".repeat(253);
        final String address = "0".repeat(45);
        final var p = new HashMap<String, String>();
        p.put("version", "1234.1234.1234-" + "a".repeat(16));
        p.put("zone", host);
        p.put("publicIp", String.join(",", Collections.nCopies(8, address)));
        p.put("httpUrl", "https://" + host + ":65535");
        p.put("nodeId", "a".repeat(42));
        p.put("advertise", host);
        p.put("seed", "https://" + host + ":65535");
        p.put("seedToken", "a".repeat(256));
        p.put("seedCa", "A".repeat(1000) + "==");
        p.put("mode", "ingress-only");
        p.put("dnsMode", "authoritative");
        p.put("acmeEmail", "a".repeat(64) + "@" + "a".repeat(200));
        p.put("wireguard", "false");
        p.put("raftTls", "false");
        assertEquals(TaskCatalogue.TYPES.get("install-higgs").params().stream().map(TaskCatalogue.Param::name).collect(Collectors.toSet()), p.keySet());
        assertEquals(p, TaskCatalogue.validate("install-higgs", p, B));
        final int total = p.values().stream().mapToInt(String::length).sum();
        assertTrue(total > 2048 && total < TaskCatalogue.MAX_TOTAL, "total " + total);
    }

    @Test void anUnknownKeyIsCleanedAndBoundedInTheRefusal() {
        final var expected = new LinkedHashMap<String, String>();
        expected.put("command", "command");
        expected.put("x\n2026-12-23 INFO forged", "x?2026-12-23?INFO?forged");
        expected.put("a\r\u001b[31m\u2028\u202e\u007f\u00e9", "a??[31m????");
        expected.put("", "");
        expected.put("k".repeat(64), "k".repeat(64));
        expected.put("k".repeat(5000), "k".repeat(64) + "...");
        expected.put(null, "null");
        expected.forEach((key, shown) -> {
            final var p = higgs();
            p.put(key, "x");
            final var e = assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-higgs", p, B));
            assertEquals("unknown parameter: " + shown, e.getMessage());
        });
    }

    @Test void nothingAShellReadsPassesInASeedOrItsAuthority() {
        for (final String bad : List.of(" ", "\t", "\n", "\r", "\r\n", "\0", "\u001b", "\u007f", "\u0085", "\u00a0", "\u2028", "\"", "'", "`", "$", "$(id)", "${HOME}", ";", "&", "|",
                "<", ">", "*", "\\", " --admin-token x", "\u0661", "\u00e9")) {
            for (final String seed : List.of("https://cp1.example.org" + bad, bad + "https://cp1.example.org", "https://cp1" + bad + ".example.org", "https://cp1.example.org:8444" + bad,
                    "cp1.example.org:8081" + bad, bad + "cp1.example.org:8081")) {
                refused(seed, null, "invalid value for \"seed\"");
            }
            for (final String ca : List.of(CA + bad, bad + CA, CA + bad + CA.substring(0, 100))) {
                refused("https://cp1.example.org:8444", ca, "invalid value for \"seedCa\"");
            }
        }
    }

    @Test void seedCaIsOneLineOfStandardBase64() {
        final String seed = "https://cp1.example.org:8444";
        for (final String ca : List.of(CA, CA + "=", CA + "==", "A".repeat(100), "A".repeat(1000), "A".repeat(1000) + "==")) {
            accepted(seed, ca);
        }
        for (final String ca : List.of("", "==", "A".repeat(99), "A".repeat(99) + "==", "A".repeat(1001), "A".repeat(1001) + "=", "A".repeat(1000) + "===", "A".repeat(5000), CA + "===",
                CA + "==" + CA.substring(0, 100), CA + "=A", "=" + CA, CA + "-_", "-----BEGIN CERTIFICATE-----" + CA, "/etc/ssl/ca.pem")) {
            refused(seed, ca, "invalid value for \"seedCa\"");
        }
    }

    @Test void seedCaNeedsAnHttpsSeed() {
        accepted("https://cp1.example.org", CA);
        for (final String seed : List.of("cp1.example.org:8081", "https:8081")) {
            refused(seed, CA, "\"seedCa\" needs an https \"seed\"");
        }
        final var noSeed = higgs();
        noSeed.remove("seed");
        noSeed.put("seedCa", CA);
        final var e = assertThrows(TaskCatalogue.Invalid.class, () -> TaskCatalogue.validate("install-higgs", noSeed, B));
        assertEquals("missing mandatory parameter: seed", e.getMessage());
    }

    @Test void seedCaIsPublicAndOnlyForAControlPlane() {
        final var p = higgs();
        p.put("seed", "https://cp1.example.org:8444");
        p.put("seedCa", CA);
        final var masked = TaskCatalogue.masked("install-higgs", p);
        assertEquals(CA, masked.get("seedCa"));
        assertEquals("***", masked.get("seedToken"));
        final var spec = TaskCatalogue.TYPES.get("install-higgs").param("seedCa");
        assertFalse(spec.required());
        assertFalse(spec.secret());
        for (final var t : TaskCatalogue.TYPES.values()) {
            if (!t.name().equals("install-higgs")) assertNull(t.param("seedCa"), t.name());
        }
    }

    @Test void theOtherTasksAndParametersAreUnchanged() {
        final String version = TaskCatalogue.VERSION.pattern();
        final var expected = new LinkedHashMap<String, String>();
        expected.put("report-status", "[agent, bootstrap] 30");
        expected.put("install-wireguard", "[agent, bootstrap] 600 version!=" + version);
        expected.put("install-containerd", "[agent, bootstrap] 900 version!=" + version);
        expected.put("install-strange", "[bootstrap] 900 version!=" + version + " role!=worker|storage runtime=process|containerd"
                + " address=([A-Za-z0-9][A-Za-z0-9.-]{0,251}|[0-9A-Fa-f:]{2,45}) wireguard=true|false");
        expected.put("install-higgs", "[bootstrap] 900 version!=" + version + " zone!=[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?"
                + " publicIp!=[0-9A-Fa-f:.]{2,45}(,[0-9A-Fa-f:.]{2,45}){0,7} httpUrl!=https?://[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?(:\\d{1,5})?"
                + " nodeId!=[a-z0-9]([-a-z0-9]{0,40}[a-z0-9])? advertise!=[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])? seedToken!*=[A-Za-z0-9._~-]{8,256}"
                + " mode=full|ingress-only|management dnsMode=authoritative|cloudflare|external acmeEmail=[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,200}"
                + " wireguard=true|false raftTls=true|false");
        expected.put("rotate-release-key", "[agent, bootstrap] 120 version!=" + version + " finalize=true|false");
        expected.put("update", "[agent] 900 component!=strange|higgs version!=" + version);
        expected.put("rollback", "[agent] 300 component!=strange|higgs");
        expected.put("uninstall", "[agent] 300 component!=strange|higgs|all purge=true|false");
        final var actual = new LinkedHashMap<String, String>();
        TaskCatalogue.TYPES.forEach((name, type) -> actual.put(name, described(type)));
        assertEquals(expected, actual);
        assertEquals(16, TaskCatalogue.MAX_PARAMS);
        assertEquals(4096, TaskCatalogue.MAX_TOTAL);
    }

    /** A task type on one line, without the two parameters of the seed's address ("!": mandatory, "*": secret). */
    private static String described(final TaskCatalogue.Type type) {
        final var line = new StringBuilder(new TreeSet<>(type.modes()) + " " + type.timeoutSec());
        for (final var p : type.params()) {
            if (!Set.of("seed", "seedCa").contains(p.name())) {
                line.append(' ').append(p.name()).append(p.required() ? "!" : "").append(p.secret() ? "*" : "").append('=').append(p.pattern().pattern());
            }
        }
        return line.toString();
    }

    @Test void maskedSecrets() {
        var m = TaskCatalogue.masked("install-higgs", higgs());
        assertEquals("***", m.get("seedToken"));
        assertEquals("cp2", m.get("nodeId"));
    }
}
