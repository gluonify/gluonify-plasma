package io.gluonify.plasma.services.http;

import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * The trust of a client that connects to an address in the name of a host. On top of what the JDK verifies, the certificate must be the host's: when a
 * connection is made to an address, the JDK also accepts a certificate of that ADDRESS, whatever the name asked. Whoever answers a name with its own address,
 * and holds a certificate for it, would pass for the host. This class only ever refuses more than the JDK.
 *
 * @author David CABILLIC
 */
final class NamedTrust extends X509ExtendedTrustManager {

    /** The type of a DNS name among the subject alternative names (RFC 5280). */
    private static final int DNS_NAME = 2;

    private final X509ExtendedTrustManager jdk;
    private final String host;

    NamedTrust(final X509ExtendedTrustManager jdk, final String host) {

        this.jdk = jdk;
        this.host = host;
    }

    @Override
    public void checkServerTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) throws CertificateException {

        jdk.checkServerTrusted(chain, authType, engine);
        checkName(chain[0]);
    }

    @Override
    public void checkServerTrusted(final X509Certificate[] chain, final String authType, final Socket socket) throws CertificateException {

        jdk.checkServerTrusted(chain, authType, socket);
        checkName(chain[0]);
    }

    @Override
    public void checkServerTrusted(final X509Certificate[] chain, final String authType) throws CertificateException {

        jdk.checkServerTrusted(chain, authType);
        checkName(chain[0]);
    }

    @Override
    public void checkClientTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) throws CertificateException {

        jdk.checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkClientTrusted(final X509Certificate[] chain, final String authType, final Socket socket) throws CertificateException {

        jdk.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(final X509Certificate[] chain, final String authType) throws CertificateException {

        jdk.checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {

        return jdk.getAcceptedIssuers();
    }

    private void checkName(final X509Certificate certificate) throws CertificateException {

        if (!names(certificate, host)) {
            throw new CertificateException("the certificate is not the one of the host asked");
        }
    }

    /** Whether a certificate has a DNS name that covers a host: the name itself, or {@code *.} in place of its first label. */
    private static boolean names(final X509Certificate certificate, final String host) throws CertificateParsingException {

        final Collection<List<?>> names = certificate.getSubjectAlternativeNames();
        final int dot = host.indexOf('.');
        final String wildcard = dot < 0 ? host : "*" + host.substring(dot);
        return names != null && names.stream().filter(n -> Integer.valueOf(DNS_NAME).equals(n.get(0)))
                .map(n -> String.valueOf(n.get(1)).toLowerCase(Locale.ROOT)).anyMatch(n -> n.equals(host) || n.equals(wildcard));
    }
}
