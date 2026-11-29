package lv.lumii.obis.schema.services.common;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.http.HttpEnv;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

import javax.annotation.Nonnull;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Adds extra trusted root certificates (CAs) to the HTTPS client used for all SPARQL endpoint requests.
 * <p>
 * Some endpoints use certificate chains that end in a root CA missing from the trust store of some JDK distributions.
 * For example, https://www.foodie-cloud.org/sparql is issued via "GEANT TLS RSA 1" by "HARICA TLS RSA Root CA 2021", which is trusted
 * by Mozilla (and therefore Eclipse Temurin), but not by Oracle JDK 25. Such endpoints fail with
 * {@code SSLHandshakeException: PKIX path building failed}.
 * <p>
 * Certificates are taken from:
 * <ul>
 *     <li>the JDK default trust store ({@code cacerts}, or {@code -Djavax.net.ssl.trustStore} if set) - always kept;</li>
 *     <li>all {@code *.pem}, {@code *.crt}, {@code *.cer} files (PEM or DER) in the folder given by the {@code schema-extractor.trusted-certs-dir}
 *     property - by default {@code ./certs} in the working folder (the {@code build/certs} folder of the repository is shipped with the
 *     application); set the property to empty to use the JDK default trust store only.</li>
 * </ul>
 * Add ROOT CA certificates (not endpoint/leaf certificates - they are renewed often, e.g. yearly).
 * <p>
 * The combined trust store is set on Jena's shared default HTTP client ({@link HttpEnv#setDftHttpClient}), which is built with
 * Jena's own defaults ({@link HttpEnv#httpClientBuilder()}), so only the trusted certificates change. If anything goes wrong,
 * Jena's default client is left unchanged and the application still starts.
 */
@Slf4j
@Component
public class TrustedCertificatesConfig {

    static final String DEFAULT_TRUSTED_CERTS_DIR = "./certs";

    private static final List<String> CERT_FILE_EXTENSIONS = List.of(".pem", ".crt", ".cer");

    @Value("${schema-extractor.trusted-certs-dir:" + DEFAULT_TRUSTED_CERTS_DIR + "}")
    private String trustedCertsDir;

    @PostConstruct
    public void configureJenaHttpClient() {
        if (StringUtils.isBlank(trustedCertsDir)) {
            log.info("No trusted certificates folder is set (schema-extractor.trusted-certs-dir) - HTTPS trust store for SPARQL endpoints: JDK default certificates only");
            return;
        }
        try {
            SSLContext sslContext = buildSslContext(trustedCertsDir.trim());
            HttpEnv.setDftHttpClient(HttpEnv.httpClientBuilder().sslContext(sslContext).build());
        } catch (Exception e) {
            log.error("Failed to configure extra trusted certificates - using JDK default trust store only. Cause: {}", e.toString(), e);
        }
    }

    @Nonnull
    static SSLContext buildSslContext(@Nonnull String extraCertsDir) throws GeneralSecurityException, IOException {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);

        // X509Certificate equality is based on the encoded form, so the same certificate is added only once
        Set<X509Certificate> trustedCerts = new HashSet<>();
        int jdkCount = 0;
        for (X509Certificate cert : getJdkDefaultTrustedCerts()) {
            if (trustedCerts.add(cert)) {
                trustStore.setCertificateEntry("jdk-" + jdkCount++, cert);
            }
        }

        int extraCount = 0;
        for (X509Certificate cert : loadCertsFromDir(Paths.get(extraCertsDir), DEFAULT_TRUSTED_CERTS_DIR.equals(extraCertsDir))) {
            if (!trustedCerts.add(cert)) {
                log.info("Extra trusted certificate is already trusted: {}", cert.getSubjectX500Principal().getName());
                continue;
            }
            trustStore.setCertificateEntry("extra-" + extraCount++, cert);
            log.info("Added extra trusted certificate: {} (valid until {})", cert.getSubjectX500Principal().getName(), cert.getNotAfter());
        }
        log.info("HTTPS trust store for SPARQL endpoints: {} JDK default certificates + {} extra certificates from the folder [{}]",
                jdkCount, extraCount, Paths.get(extraCertsDir).toAbsolutePath().normalize());

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, tmf.getTrustManagers(), null);
        return sslContext;
    }

    @Nonnull
    private static List<X509Certificate> getJdkDefaultTrustedCerts() throws GeneralSecurityException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        List<X509Certificate> certs = new ArrayList<>();
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x509TrustManager) {
                certs.addAll(List.of(x509TrustManager.getAcceptedIssuers()));
            }
        }
        if (certs.isEmpty()) {
            // never replace the JDK trust store with only the extra certificates
            throw new GeneralSecurityException("JDK default trust store contains no certificates");
        }
        return certs;
    }

    @Nonnull
    private static List<X509Certificate> loadCertsFromDir(@Nonnull Path dir, boolean isDefaultDir) throws IOException {
        if (!Files.isDirectory(dir)) {
            // the default folder is optional; a folder set explicitly by the user is expected to exist
            String message = "Trusted certificates folder [{}] does not exist or is not a folder - ignored";
            if (isDefaultDir) {
                log.info(message, dir.toAbsolutePath().normalize());
            } else {
                log.warn(message, dir.toAbsolutePath().normalize());
            }
            return List.of();
        }
        List<X509Certificate> certs = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(TrustedCertificatesConfig::isCertFile).sorted().toList()) {
                try (InputStream in = Files.newInputStream(file)) {
                    certs.addAll(parseCerts(in));
                } catch (Exception e) {
                    log.warn("Skipped trusted certificate file [{}]: {}", file.toAbsolutePath().normalize(), e.toString());
                }
            }
        }
        return certs;
    }

    private static boolean isCertFile(@Nonnull Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return Files.isRegularFile(file) && CERT_FILE_EXTENSIONS.stream().anyMatch(name::endsWith);
    }

    /** Parses one or more certificates, PEM (possibly several in one file) or DER. */
    @Nonnull
    private static List<X509Certificate> parseCerts(@Nonnull InputStream in) throws GeneralSecurityException {
        Collection<? extends Certificate> parsed = CertificateFactory.getInstance("X.509").generateCertificates(in);
        if (parsed.isEmpty()) {
            throw new GeneralSecurityException("no certificates found");
        }
        List<X509Certificate> certs = new ArrayList<>();
        for (Certificate cert : parsed) {
            certs.add((X509Certificate) cert);
        }
        return certs;
    }
}
