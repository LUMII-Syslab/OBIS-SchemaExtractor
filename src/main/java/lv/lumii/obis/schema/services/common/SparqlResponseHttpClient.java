package lv.lumii.obis.schema.services.common;

import org.apache.jena.riot.Lang;
import org.apache.jena.riot.WebContent;
import org.apache.jena.riot.resultset.ResultSetReaderRegistry;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

// Detect missing result types and JSON mislabeled with an unreadable type; Jena still parses the complete results.
final class SparqlResponseHttpClient extends HttpClient {
    private static final int PREFIX_LIMIT = 4096;
    private final HttpClient delegate;
    private InputStream responseBody;

    SparqlResponseHttpClient(HttpClient delegate) {
        this.delegate = delegate;
    }

    // Close the stream exposed to Jena before it probes the body during cleanup.
    void closeResponseBody() throws IOException {
        if (responseBody != null) responseBody.close();
    }

    private static final class EmptyHttp200BodyException extends IOException {
        EmptyHttp200BodyException() {
            super("HTTP 200 response body is empty");
        }
    }

    // Jena wraps transport exceptions while preserving their causes.
    static boolean isEmptyHttp200Body(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof EmptyHttp200BodyException) return true;
        }
        return false;
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        return detectContentType(delegate.send(request, handler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        return detectContentType(delegate.sendAsync(request, handler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                                          HttpResponse.PushPromiseHandler<T> pushHandler) {
        return detectContentType(delegate.sendAsync(request, handler, pushHandler));
    }

    private <T> CompletableFuture<HttpResponse<T>> detectContentType(CompletableFuture<HttpResponse<T>> response) {
        return response.thenApplyAsync(value -> {
            try { return detectContentType(value); }
            catch (IOException failure) { throw new CompletionException(failure); }
        });
    }

    @SuppressWarnings("unchecked")
    private <T> HttpResponse<T> detectContentType(HttpResponse<T> response) throws IOException {
        if (response.statusCode() < 200 || response.statusCode() >= 300
                || !(response.body() instanceof InputStream body)) return response;

        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String mediaType = contentType.split(";", 2)[0].trim();
        Lang declaredFormat = WebContent.contentTypeToLangResultSet(mediaType);
        boolean declaredReadable = declaredFormat != null && ResultSetReaderRegistry.isRegistered(declaredFormat);
        boolean couldBeEmpty = response.statusCode() == 200
                && response.headers().firstValueAsLong("Content-Length").orElse(0L) == 0L;
        responseBody = body;
        if (declaredReadable && !couldBeEmpty) return response;

        int prefixLimit = declaredReadable ? 1 : PREFIX_LIMIT;
        BufferedInputStream input = new BufferedInputStream(body, prefixLimit);
        responseBody = input;
        String type;
        try {
            input.mark(prefixLimit);
            int first = input.read();
            if (couldBeEmpty && first == -1) throw new EmptyHttp200BodyException();
            if (declaredReadable) {
                input.reset();
                return new Response<>(response, (T) input, response.headers());
            }
            int examined = 1;
            if (first == 0xef) {
                if (input.read() == 0xbb && input.read() == 0xbf) {
                    first = input.read();
                    examined = 4;
                }
            }
            while (examined < PREFIX_LIMIT && (first == ' ' || first == '\t' || first == '\r' || first == '\n')) {
                first = input.read();
                examined++;
            }
            input.reset();
            type = first == '{' ? "application/sparql-results+json"
                    : contentType.isBlank() && first == '<' ? "application/sparql-results+xml" : null;
        } catch (IOException failure) {
            try { input.close(); }
            catch (IOException closingFailure) { failure.addSuppressed(closingFailure); }
            throw failure;
        }

        HttpHeaders headers = response.headers();
        if (type != null) {
            Map<String, List<String>> values = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            values.putAll(headers.map());
            values.put("Content-Type", List.of(type));
            headers = HttpHeaders.of(values, (name, value) -> true);
        }
        return new Response<>(response, (T) input, headers);
    }

    private record Response<T>(HttpResponse<T> original, T body, HttpHeaders headers) implements HttpResponse<T> {
        @Override public int statusCode() { return original.statusCode(); }
        @Override public HttpRequest request() { return original.request(); }
        @Override public Optional<HttpResponse<T>> previousResponse() { return original.previousResponse(); }
        @Override public Optional<SSLSession> sslSession() { return original.sslSession(); }
        @Override public URI uri() { return original.uri(); }
        @Override public Version version() { return original.version(); }
    }

    @Override public Optional<CookieHandler> cookieHandler() { return delegate.cookieHandler(); }
    @Override public Optional<Duration> connectTimeout() { return delegate.connectTimeout(); }
    @Override public Redirect followRedirects() { return delegate.followRedirects(); }
    @Override public Optional<ProxySelector> proxy() { return delegate.proxy(); }
    @Override public SSLContext sslContext() { return delegate.sslContext(); }
    @Override public SSLParameters sslParameters() { return delegate.sslParameters(); }
    @Override public Optional<Authenticator> authenticator() { return delegate.authenticator(); }
    @Override public Version version() { return delegate.version(); }
    @Override public Optional<Executor> executor() { return delegate.executor(); }
}
