package io.gluonify.plasma.release;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * CLOSED catalogue of the tasks a node accepts from the control-plane (see gluonify-codex/docs/BOOTSTRAP.md). A type absent from here is refused; each parameter has a strict
 * pattern, and no unknown parameter is tolerated. A parameter is NEVER a command or a path: only a name, an address (a host, or the origin of a control-plane, never with a path), a
 * version, a boolean, a token or a certificate.
 * The same catalogue serves the control-plane (before sending) and the node (before executing): the node does not trust the sender.
 */
public final class TaskCatalogue {
    private static final String KEY_VERSION = "version";
    private static final String KEY_COMPONENT = "component";
    private static final String KEY_SEED = "seed";
    private static final String KEY_SEED_CA = "seedCa";
    private static final String HTTPS = "https://";
    private TaskCatalogue() {}

    public static final String BOOTSTRAP = "bootstrap";
    public static final String AGENT = "agent";

    /** @param secret true: the value is never written to logs or events. */
    public record Param(String name, Pattern pattern, boolean required, boolean secret) {}

    /** @param modes "bootstrap" (installation agent) and/or "agent" (installed node). */
    public record Type(String name, Set<String> modes, List<Param> params, int timeoutSec) {
        public Param param(final String n) {
            return params.stream().filter(p -> p.name().equals(n)).findFirst().orElse(null);
        }
    }

    public static final class Invalid extends RuntimeException {
        public Invalid(final String message) {
            super(message);
        }
    }

    public static final int MAX_PARAMS = 16;
    /** Longest value of any parameter. Every pattern has its own, lower bound; the longest is {@code seedCa} (1002 characters). */
    public static final int MAX_VALUE = 1024;
    /** Longest sum of the values of one task: above the longest valid {@code install-higgs} (3038 characters with its {@code seedCa}). */
    public static final int MAX_TOTAL = 4096;
    private static final int MAX_PORT = 65_535;
    /** Most characters of an unknown key repeated in a refusal. */
    private static final int MAX_KEY_SHOWN = 64;

    static final Pattern VERSION = ReleaseManifest.VERSION_PATTERN;
    static final Pattern BOOL = Pattern.compile("true|false");
    static final Pattern NAME = Pattern.compile("[a-z0-9]([-a-z0-9]{0,40}[a-z0-9])?");
    static final Pattern HOST = Pattern.compile("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?");
    static final Pattern ADDRESS = Pattern.compile("([A-Za-z0-9][A-Za-z0-9.-]{0,251}|[0-9A-Fa-f:]{2,45})");
    static final Pattern IPS = Pattern.compile("[0-9A-Fa-f:.]{2,45}(,[0-9A-Fa-f:.]{2,45}){0,7}");
    static final Pattern HOSTPORT = Pattern.compile("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?:\\d{1,5}");
    /** The control-plane to join: {@code host:port} (plain), or its https origin. Matched whole ({@code matches()}); only the second form holds a slash. */
    static final Pattern SEED = Pattern.compile(HOSTPORT.pattern() + "|" + HTTPS + HOST.pattern() + "(:\\d{1,5})?");
    /** A certificate: standard base64 of its DER, on one line. */
    static final Pattern CERTIFICATE = Pattern.compile("[A-Za-z0-9+/]{100,1000}={0,2}");
    static final Pattern URL = Pattern.compile("https?://[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?(:\\d{1,5})?");
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~-]{8,256}");
    static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,200}");
    static final Pattern ROLE = Pattern.compile("worker|storage");
    static final Pattern RUNTIME = Pattern.compile("process|containerd");
    static final Pattern CP_MODE = Pattern.compile("full|ingress-only|management");
    static final Pattern DNS_MODE = Pattern.compile("authoritative|cloudflare|external");
    static final Pattern COMPONENT = Pattern.compile("strange|higgs");
    static final Pattern UNINSTALL = Pattern.compile("strange|higgs|all");

    private static Param req(final String n, final Pattern p) { return new Param(n, p, true, false); }
    private static Param opt(final String n, final Pattern p) { return new Param(n, p, false, false); }

    public static final Map<String, Type> TYPES;

    static {
        Set<String> both = Set.of(BOOTSTRAP, AGENT);
        Set<String> boot = Set.of(BOOTSTRAP);
        Set<String> agent = Set.of(AGENT);
        Map<String, Type> t = new LinkedHashMap<>();
        t.put("report-status", new Type("report-status", both, List.of(), 30));
        t.put("install-wireguard", new Type("install-wireguard", both, List.of(req(KEY_VERSION, VERSION)), 600));
        t.put("install-containerd", new Type("install-containerd", both, List.of(req(KEY_VERSION, VERSION)), 900));
        t.put("install-strange", new Type("install-strange", boot, List.of(req(KEY_VERSION, VERSION), req("role", ROLE), opt("runtime", RUNTIME),
                opt("address", ADDRESS), opt("wireguard", BOOL)), 900));
        t.put("install-higgs", new Type("install-higgs", boot, List.of(req(KEY_VERSION, VERSION), req("zone", HOST), req("publicIp", IPS), req("httpUrl", URL),
                req("nodeId", NAME), req("advertise", HOST), req(KEY_SEED, SEED), new Param("seedToken", TOKEN, true, true),
                // the authority of an https seed that no public root signs: public data, added by the control-plane at send time
                opt(KEY_SEED_CA, CERTIFICATE), opt("mode", CP_MODE),
                opt("dnsMode", DNS_MODE), opt("acmeEmail", EMAIL), opt("wireguard", BOOL),
                // mutual TLS on the control-planes' Raft: the cluster's own setting, added by the control-plane at send time (every member has the same value)
                opt("raftTls", BOOL)), 900));
        // the new key comes from the version's signed announcement (rollover.json), NEVER from a parameter: only the version to read and "finalize"
        t.put("rotate-release-key", new Type("rotate-release-key", both, List.of(req(KEY_VERSION, VERSION), opt("finalize", BOOL)), 120));
        t.put("update", new Type("update", agent, List.of(req(KEY_COMPONENT, COMPONENT), req(KEY_VERSION, VERSION)), 900));
        t.put("rollback", new Type("rollback", agent, List.of(req(KEY_COMPONENT, COMPONENT)), 300));
        t.put("uninstall", new Type("uninstall", agent, List.of(req(KEY_COMPONENT, UNINSTALL), opt("purge", BOOL)), 300));
        TYPES = java.util.Collections.unmodifiableMap(t);
    }

    /**
     * Validates a task for an execution mode; returns the parameters (copy). Rejects: unknown type or type not allowed in this mode, unknown or missing parameter, too long
     * or outside the pattern, too many parameters, a seed whose port is not
     * in 1..65535, an authority ({@code seedCa}) for a seed that is not https.
     */
    public static Map<String, String> validate(final String type, final Map<String, String> params, final String mode) {
        Type t = type == null ? null : TYPES.get(type);
        if (t == null) throw new Invalid("unknown task type");
        if (!t.modes().contains(mode)) throw new Invalid("task \"" + type + "\" not allowed in mode " + mode);
        Map<String, String> p = params == null ? Map.of() : params;
        if (p.size() > MAX_PARAMS) throw new Invalid("too many parameters");
        int total = 0;
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : p.entrySet()) {
            total += checkedLength(t, e.getKey(), e.getValue());
            out.put(e.getKey(), e.getValue());
        }
        if (total > MAX_TOTAL) throw new Invalid("parameters too large");
        for (Param spec : t.params()) if (spec.required() && !out.containsKey(spec.name())) throw new Invalid("missing mandatory parameter: " + spec.name());
        checkSeed(out);
        return out;
    }

    /**
     * What the pattern of {@code seed} does not say: its port, when given, is in 1..65535 without a leading zero; and an authority only makes sense for an https seed (with a
     * plain one it would be ignored, and the operator would believe the connection verified).
     */
    private static void checkSeed(final Map<String, String> params) {
        final String seed = params.get(KEY_SEED);
        if (seed == null) return; // a task without a seed: no other task takes seedCa
        final boolean https = seed.startsWith(HTTPS);
        final String address = https ? seed.substring(HTTPS.length()) : seed;
        final int colon = address.indexOf(':');
        if (colon >= 0 && !validPort(address.substring(colon + 1))) throw invalidValue(KEY_SEED);
        if (!https && params.containsKey(KEY_SEED_CA)) throw new Invalid("\"" + KEY_SEED_CA + "\" needs an https \"" + KEY_SEED + "\"");
    }

    /** Whether one to five digits (the pattern's guarantee) are a port, written without a leading zero. */
    private static boolean validPort(final String digits) {
        return digits.charAt(0) != '0' && Integer.parseInt(digits) <= MAX_PORT;
    }

    private static Invalid invalidValue(final String key) {
        return new Invalid("invalid value for \"" + key + "\"");
    }

    /** An unknown key as a refusal may show it (it ends in logs): bounded, and "?" for anything that is not visible ASCII. */
    private static String shown(final String key) {
        if (key == null) return "null";
        final var out = new StringBuilder();
        key.chars().limit(MAX_KEY_SHOWN).forEach(c -> out.append(c > ' ' && c < 0x7f ? (char) c : '?'));
        return key.length() > MAX_KEY_SHOWN ? out.append("...").toString() : out.toString();
    }

    /** The length of a parameter value, once the parameter is known and the value inside its limits and pattern. */
    private static int checkedLength(final Type t, final String key, final String v) {
        Param spec = t.param(key);
        if (spec == null) throw new Invalid("unknown parameter: " + shown(key));
        if (v == null || v.length() > MAX_VALUE || !spec.pattern().matcher(v).matches()) throw invalidValue(key);
        return v.length();
    }

    /** Parameters without the secret values (log, events, results). */
    public static Map<String, String> masked(final String type, final Map<String, String> params) {
        Type t = TYPES.get(type);
        Map<String, String> out = new LinkedHashMap<>();
        if (params == null) return out;
        params.forEach((k, v) -> out.put(k, t != null && t.param(k) != null && t.param(k).secret() ? "***" : v));
        return out;
    }
}
