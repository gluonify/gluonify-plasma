package io.gluonify.plasma.services.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The table of the addresses a service may fetch for a customer: the first and the last address of every refused range, and their neighbours.
 *
 * @author David CABILLIC
 */
class PublicAddressTest {

    /** The first and last addresses of each range, then what its reason contains. */
    @ParameterizedTest
    @CsvSource({
        "0.0.0.0, 0.255.255.255, 0.0.0.0/8",
        "10.0.0.0, 10.255.255.255, 10.0.0.0/8",
        "100.64.0.0, 100.127.255.255, 100.64.0.0/10",
        "127.0.0.0, 127.255.255.255, 127.0.0.0/8",
        "169.254.0.0, 169.254.255.255, 169.254.0.0/16",
        "172.16.0.0, 172.31.255.255, 172.16.0.0/12",
        "192.0.0.0, 192.0.0.255, 192.0.0.0/24",
        "192.0.2.0, 192.0.2.255, 192.0.2.0/24",
        "192.88.99.0, 192.88.99.255, 192.88.99.0/24",
        "192.168.0.0, 192.168.255.255, 192.168.0.0/16",
        "198.18.0.0, 198.19.255.255, 198.18.0.0/15",
        "198.51.100.0, 198.51.100.255, 198.51.100.0/24",
        "203.0.113.0, 203.0.113.255, 203.0.113.0/24",
        "224.0.0.0, 239.255.255.255, 224.0.0.0/4",
        "240.0.0.0, 255.255.255.255, 240.0.0.0/4",
        "::, ::1, 2000::/3",
        "::7f00:1, ::ffff, 2000::/3",
        "64:ff9b::, 64:ff9b::ffff:ffff, 2000::/3",
        "64:ff9b:1::, 64:ff9b:1:ffff:ffff:ffff:ffff:ffff, 2000::/3",
        "100::, 100::ffff:ffff:ffff:ffff, 2000::/3",
        "5f00::, 5f00:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2000::/3",
        "fc00::, fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2000::/3",
        "fe80::, febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2000::/3",
        "fec0::, feff:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2000::/3",
        "ff00::, ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2000::/3",
        "2001::, 2001:0:ffff:ffff:ffff:ffff:ffff:ffff, 2001::/23",
        "2001:2::, 2001:1ff:ffff:ffff:ffff:ffff:ffff:ffff, 2001::/23",
        "2001:db8::, 2001:db8:ffff:ffff:ffff:ffff:ffff:ffff, 2001:db8::/32",
        "2002::, 2002:ffff:ffff:ffff:ffff:ffff:ffff:ffff, 2002::/16",
        "3fff::, 3fff:fff:ffff:ffff:ffff:ffff:ffff:ffff, 3fff::/20"})
    void aSpecialPurposeRangeIsRefusedFromItsFirstToItsLastAddress(final String first, final String last, final String range) throws UnknownHostException {

        assertTrue(PublicAddress.refusal(InetAddress.getByName(first)).orElse("public").contains(range), first);
        assertTrue(PublicAddress.refusal(InetAddress.getByName(last)).orElse("public").contains(range), last);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0.0.0", "9.255.255.255", "11.0.0.0", "100.63.255.255", "100.128.0.0", "126.255.255.255", "128.0.0.0", "169.253.255.255",
        "169.255.0.0", "172.15.255.255", "172.32.0.0", "192.0.1.0", "192.0.3.0", "192.88.98.255", "192.88.100.0", "192.167.255.255", "192.169.0.0",
        "198.17.255.255", "198.20.0.0", "198.51.99.255", "198.51.101.0", "203.0.112.255", "203.0.114.0", "223.255.255.255",
        "2000::", "2001:200::", "2001:db7:ffff::", "2001:db9::", "2003::", "2606:4700::1111", "3ffe:ffff::", "3fff:1000::"})
    void theNeighboursOfTheRangesArePublic(final String address) throws UnknownHostException {

        assertTrue(PublicAddress.isPublic(InetAddress.getByName(address)), address);
    }

    @Test
    void anIpv4MappedAddressIsJudgedAsItsIpv4AddressAndItsRawFormIsRefused() throws UnknownHostException {

        assertFalse(PublicAddress.isPublic(InetAddress.getByName("::ffff:10.0.0.1")));
        assertTrue(PublicAddress.isPublic(InetAddress.getByName("::ffff:8.8.8.8")), "the JDK gives the IPv4 address itself");
        final byte[] mapped = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 8, 8, 8, 8};
        assertFalse(PublicAddress.isPublic(Inet6Address.getByAddress("raw", mapped, 0)), "an IPv6 socket address that is IPv4 inside");
    }

    @Test
    void aZoneIdentifierIsRefusedEvenOnAPublicAddress() throws UnknownHostException {

        final byte[] global = InetAddress.getByName("2606:4700::1111").getAddress();
        assertEquals("address with a zone identifier", PublicAddress.refusal(Inet6Address.getByAddress(null, global, 3)).orElseThrow());
        assertTrue(PublicAddress.isPublic(Inet6Address.getByAddress(null, global, -1)));
    }
}
