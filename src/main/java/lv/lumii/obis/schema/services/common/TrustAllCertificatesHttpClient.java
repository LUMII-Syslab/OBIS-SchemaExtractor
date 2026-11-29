package lv.lumii.obis.schema.services.common;

import org.apache.jena.http.HttpEnv;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.net.http.HttpClient;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;

/**
 * Shared HTTP client that accepts any HTTPS certificate: untrusted issuer, self-signed, expired or issued for another host name.
 * Used only for the extraction requests with {@code skipCertificateValidation=true}; all other requests use Jena's default client.
 * <p>
 * The trust manager is an {@link X509ExtendedTrustManager}, so JSSE does not wrap it with its own host name check.
 * The client is built with Jena's defaults ({@link HttpEnv#httpClientBuilder()}) and created once, because every SPARQL query
 * builds a new query executor and a client per query would leak its threads and connections.
 */
final class TrustAllCertificatesHttpClient {

    private TrustAllCertificatesHttpClient() {
    }

    static HttpClient get() {
        return Holder.CLIENT;
    }

    private static final class Holder {
        private static final HttpClient CLIENT = HttpEnv.httpClientBuilder().sslContext(trustAllSslContext()).build();
    }

    private static SSLContext trustAllSslContext() {
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{new TrustAllTrustManager()}, null);
            return sslContext;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to create SSL context without certificate validation", e);
        }
    }

    private static final class TrustAllTrustManager extends X509ExtendedTrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) { }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) { }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
