package lv.lumii.obis.schema.services.common;

import lv.lumii.obis.schema.services.SchemaUtil;
import org.apache.commons.lang3.StringUtils;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Recognizes HTTPS certificate validation failures of SPARQL endpoints and explains them to the user: what is wrong and how to proceed
 * (trusted certificates folder or {@code skipCertificateValidation=true}).
 * <p>
 * Only certificate problems are recognized ({@code java.security.cert} exceptions in the cause chain). Other TLS handshake failures
 * (e.g. no common protocol or cipher suite) are not certificate problems - neither of the suggested remedies would help.
 */
public final class CertificateErrors {

    enum Problem {
        UNTRUSTED_ISSUER, EXPIRED, NOT_YET_VALID, HOST_NAME_MISMATCH, OTHER
    }

    private static final String TRUSTED_CERTS_HINT = "put the endpoint's root CA certificate (or the endpoint's own certificate, if it is self-signed) " +
            "as a .pem, .crt or .cer file into the trusted certificates folder (by default the certs folder in the working folder of the schema extractor, " +
            "or the folder set with --schema-extractor.trusted-certs-dir=<folder>) and restart the schema extractor";
    private static final String SKIP_VALIDATION_HINT = "set skipCertificateValidation=true in the request to skip the certificate validation for this endpoint " +
            "(only if you trust this endpoint)";

    private CertificateErrors() {
    }

    /**
     * @return a user-friendly description of the certificate problem with the remedies, or null if the failure is not a certificate problem
     */
    @Nullable
    public static String describe(@Nonnull Throwable failure, @Nullable String endpointUrl, @Nullable String graphName) {
        Throwable certificateFailure = findCertificateFailure(failure);
        if (certificateFailure == null) {
            return null;
        }
        Problem problem = classify(failure);
        String reason = switch (problem) {
            case UNTRUSTED_ISSUER -> "the certificate is issued by a certificate authority (CA) that this Java installation does not trust " +
                    "(a root CA missing from the Java trust store, a self-signed certificate or a missing intermediate certificate)";
            case EXPIRED -> "the certificate has expired";
            case NOT_YET_VALID -> "the certificate is not valid yet (check also the date and time of this computer)";
            case HOST_NAME_MISMATCH -> "the certificate is issued for a different host name than the one in the endpoint URL";
            case OTHER -> "the certificate is not valid";
        };
        String remedy = switch (problem) {
            case UNTRUSTED_ISSUER, OTHER -> "To proceed, either " + TRUSTED_CERTS_HINT + ", or " + SKIP_VALIDATION_HINT + ".";
            case EXPIRED, NOT_YET_VALID -> "This has to be fixed by the endpoint owner. To proceed meanwhile, " + SKIP_VALIDATION_HINT + ".";
            case HOST_NAME_MISMATCH -> "To proceed, use the host name the certificate is issued for in the endpoint URL, or " + SKIP_VALIDATION_HINT + ".";
        };
        return String.format("The HTTPS certificate of the endpoint [ %s ] could not be verified: %s. %s Details: %s",
                SchemaUtil.getEndpointLinkText(endpointUrl, graphName), reason, remedy, StringUtils.defaultIfBlank(certificateFailure.getMessage(),
                        certificateFailure.getClass().getSimpleName()));
    }

    @Nonnull
    static Problem classify(@Nonnull Throwable failure) {
        Problem problem = Problem.OTHER;
        for (Throwable t : causeChain(failure)) {
            if (t instanceof CertificateExpiredException) {
                return Problem.EXPIRED;
            }
            if (t instanceof CertificateNotYetValidException) {
                return Problem.NOT_YET_VALID;
            }
            if (t instanceof CertPathValidatorException validatorException) {
                if (validatorException.getReason() == CertPathValidatorException.BasicReason.EXPIRED) {
                    return Problem.EXPIRED;
                }
                if (validatorException.getReason() == CertPathValidatorException.BasicReason.NOT_YET_VALID) {
                    return Problem.NOT_YET_VALID;
                }
            }
            if (t instanceof CertificateException && isHostNameMismatch(t.getMessage())) {
                return Problem.HOST_NAME_MISMATCH;
            }
            if (t instanceof CertPathBuilderException) {
                // no path to a trusted root CA; keep looking for a more specific reason further down the chain
                problem = Problem.UNTRUSTED_ISSUER;
            }
        }
        return problem;
    }

    // JDK host name check messages: "No subject alternative DNS name matching x found", "No subject alternative names matching IP address x found",
    // "No name matching x found"
    private static boolean isHostNameMismatch(@Nullable String message) {
        return message != null && (message.startsWith("No subject alternative") || message.startsWith("No name matching"));
    }

    /** The deepest {@code java.security.cert} exception in the cause chain (it has the most specific message), or null. */
    @Nullable
    private static Throwable findCertificateFailure(@Nonnull Throwable failure) {
        Throwable found = null;
        for (Throwable t : causeChain(failure)) {
            if (t instanceof CertificateException || t instanceof CertPathBuilderException || t instanceof CertPathValidatorException) {
                found = t;
            }
        }
        return found;
    }

    @Nonnull
    private static List<Throwable> causeChain(@Nonnull Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Throwable> chain = new ArrayList<>();
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            chain.add(t);
        }
        return chain;
    }
}
