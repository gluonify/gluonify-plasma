package io.gluonify.plasma.services.http;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.List;
import java.util.Optional;

/**
 * Which addresses a platform service may fetch on a customer's request (a remote image, a client document): the public ones only. The table follows the IANA
 * special-purpose address registries for IPv4 and IPv6 (RFC 6890 and its updates). In IPv6 only the global unicast space 2000::/3 can be public, less the
 * ranges below: everything outside (loopback, unspecified, IPv4-compatible and IPv4-mapped forms, NAT64, unique local, link local, site local, multicast,
 * segment routing, space not assigned) is refused without having to be listed.
 *
 * <p>This checks an ADDRESS and nothing else. A client that is then given the NAME resolves it again and may reach another address (DNS rebinding), and each
 * redirection leads to a host that was not checked: {@link CheckedHost} closes both. Another program (git, curl) must be given the address that was checked, never
 * the text it was read from: 0177.0.0.1 is 177.0.0.1 for the JDK and 127.0.0.1 for them.
 *
 * @author David CABILLIC
 */
public final class PublicAddress {

    private static final Range GLOBAL_UNICAST = new Range("global unicast", 3, 0x20);

    private static final List<Range> REFUSED_IPV4 = List.of(
            new Range("this network, unspecified (0.0.0.0/8)", 8, 0),
            new Range("private (10.0.0.0/8)", 8, 10),
            new Range("carrier-grade NAT (100.64.0.0/10)", 10, 100, 64),
            new Range("loopback (127.0.0.0/8)", 8, 127),
            new Range("link local (169.254.0.0/16)", 16, 169, 254),
            new Range("private (172.16.0.0/12)", 12, 172, 16),
            new Range("IETF protocol assignments (192.0.0.0/24)", 24, 192, 0, 0),
            new Range("documentation (192.0.2.0/24)", 24, 192, 0, 2),
            new Range("6to4 relays (192.88.99.0/24)", 24, 192, 88, 99),
            new Range("private (192.168.0.0/16)", 16, 192, 168),
            new Range("benchmarking (198.18.0.0/15)", 15, 198, 18),
            new Range("documentation (198.51.100.0/24)", 24, 198, 51, 100),
            new Range("documentation (203.0.113.0/24)", 24, 203, 0, 113),
            new Range("multicast (224.0.0.0/4)", 4, 224),
            new Range("reserved, broadcast (240.0.0.0/4)", 4, 240));

    /** Inside {@link #GLOBAL_UNICAST}. */
    private static final List<Range> REFUSED_IPV6 = List.of(
            new Range("IETF protocol assignments, Teredo, benchmarking, ORCHID (2001::/23)", 23, 0x20, 0x01, 0, 0),
            new Range("documentation (2001:db8::/32)", 32, 0x20, 0x01, 0x0d, 0xb8),
            new Range("6to4 (2002::/16)", 16, 0x20, 0x02),
            new Range("documentation (3fff::/20)", 20, 0x3f, 0xff, 0));

    private PublicAddress() {

        // static methods only
    }

    /**
     * Whether an address is public.
     *
     * @param address the address
     * @return true when a service may connect to it for a customer
     */
    public static boolean isPublic(final InetAddress address) {

        return refusal(address).isEmpty();
    }

    /**
     * Why an address is refused, for the service's own log: an answer to the customer should not tell it, it would describe the internal network.
     *
     * @param address the address
     * @return the range it belongs to, empty for a public address
     */
    public static Optional<String> refusal(final InetAddress address) {

        final byte[] bytes = address.getAddress();
        if (address instanceof final Inet6Address v6) {
            if (v6.getScopeId() != 0) {
                return Optional.of("address with a zone identifier");
            }
            if (!GLOBAL_UNICAST.contains(bytes)) {
                return Optional.of("outside the global unicast space (2000::/3)");
            }
            return first(REFUSED_IPV6, bytes);
        }
        return first(REFUSED_IPV4, bytes);
    }

    private static Optional<String> first(final List<Range> ranges, final byte[] address) {

        return ranges.stream().filter(r -> r.contains(address)).map(Range::name).findFirst();
    }

    /** A range: its name, the length of its prefix in bits, and the bytes the prefix covers. */
    private record Range(String name, int bits, List<Integer> prefix) {

        Range(final String name, final int bits, final Integer... prefix) {

            this(name, bits, List.of(prefix));
        }

        boolean contains(final byte[] address) {

            for (int i = 0; i < prefix.size(); i++) {
                final int kept = Math.min(8, bits - 8 * i);
                final int mask = 0xff << 8 - kept & 0xff;
                if ((address[i] & mask) != prefix.get(i)) {
                    return false;
                }
            }
            return true;
        }
    }
}
