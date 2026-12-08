package lv.lumii.obis.schema.services.extractor.v2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryExecution;
import org.apache.jena.query.QueryExecutionFactory;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.ResultSetFormatter;
import org.apache.jena.rdf.model.Model;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * A SPARQL endpoint (SPARQL protocol, GET and POST form requests) on a free local port, answering from an in-memory Jena model.
 * Selected queries can be made to fail (HTTP 500) or to return a fixed SPARQL JSON response; the decision is made by the query text,
 * so a retried query fails again. The endpoint health check query is always answered. ASK queries are answered too.
 * Selected queries can get an HTTP 200 response with an empty body (Content-Length 0 or chunked) or their answer without Content-Length (chunked).
 */
public class InMemorySparqlEndpoint implements AutoCloseable {

    private static final String HEALTH_CHECK_QUERY = "SELECT * WHERE {?a ?b ?c} LIMIT 1";
    private static final Pattern HEALTH_CHECK_QUERY_WITH_TOKEN = Pattern.compile("SELECT \\(\"[^\"]*\" AS \\?probe\\) WHERE \\{\\?a \\?b \\?c\\} LIMIT 1");

    private final Model model;
    private final HttpServer server;
    private final List<Predicate<String>> failingQueries = new ArrayList<>();
    private final Map<Predicate<String>, String> fixedResponses = new LinkedHashMap<>();
    private final List<String> executedQueries = Collections.synchronizedList(new ArrayList<>());
    private final Map<Predicate<String>, Long> delays = new LinkedHashMap<>();
    private final List<Predicate<String>> failingOnceQueries = new ArrayList<>();
    // the queries answered with an empty HTTP 200 body: the Content-Type (null: none) and whether the response is chunked
    private final Map<Predicate<String>, Map.Entry<String, Boolean>> emptyBodies = new LinkedHashMap<>();
    private final List<Predicate<String>> chunkedQueries = new ArrayList<>();
    private final Map<Predicate<String>, List<Long>> successiveDelays = new LinkedHashMap<>();
    private final List<String> healthCheckQueries = Collections.synchronizedList(new ArrayList<>());
    // the Cache-Control request header of every request ("-" if none), with "health " or "query " in front
    private final List<String> cacheControlHeaders = Collections.synchronizedList(new ArrayList<>());

    public InMemorySparqlEndpoint(Model model) throws IOException {
        this.model = model;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/sparql", this::handle);
        this.server.start();
    }

    public String getUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/sparql";
    }

    public InMemorySparqlEndpoint failWhen(Predicate<String> query) {
        failingQueries.add(query);
        return this;
    }

    // the first matching query fails, the next ones are answered
    public InMemorySparqlEndpoint failOnceWhen(Predicate<String> query) {
        failingOnceQueries.add(query);
        return this;
    }

    // the matching queries are answered (or fail) after the given time
    public InMemorySparqlEndpoint delayWhen(Predicate<String> query, long millis) {
        delays.put(query, millis);
        return this;
    }

    // successive matching queries are answered (or fail) after the successive given times; the last time stays for the further ones
    public InMemorySparqlEndpoint delaysWhen(Predicate<String> query, long... millis) {
        List<Long> times = new ArrayList<>();
        for (long time : millis) {
            times.add(time);
        }
        successiveDelays.put(query, times);
        return this;
    }

    // the matching queries get an HTTP 200 response with an empty body: with Content-Length 0, or chunked (without Content-Length)
    public InMemorySparqlEndpoint emptyBodyWhen(Predicate<String> query, String contentType, boolean chunked) {
        emptyBodies.put(query, Map.entry(contentType == null ? "" : contentType, chunked));
        return this;
    }

    // the matching queries get their answer chunked (without Content-Length)
    public InMemorySparqlEndpoint chunkedWhen(Predicate<String> query) {
        chunkedQueries.add(query);
        return this;
    }

    public InMemorySparqlEndpoint respondWhen(Predicate<String> query, String sparqlJsonResponse) {
        fixedResponses.put(query, sparqlJsonResponse);
        return this;
    }

    // all received queries except the health checks
    public List<String> getExecutedQueries() {
        return new ArrayList<>(executedQueries);
    }

    public List<String> getHealthCheckQueries() {
        return new ArrayList<>(healthCheckQueries);
    }

    public List<String> getCacheControlHeaders() {
        return new ArrayList<>(cacheControlHeaders);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String query = readQuery(exchange);
            if (query == null) {
                send(exchange, 400, "text/plain", "no query");
                return;
            }
            boolean healthCheck = HEALTH_CHECK_QUERY.equals(query.trim()) || HEALTH_CHECK_QUERY_WITH_TOKEN.matcher(query.trim()).matches();
            String cacheControl = exchange.getRequestHeaders().getFirst("Cache-Control");
            cacheControlHeaders.add((healthCheck ? "health " : "query ") + (cacheControl == null ? "-" : cacheControl));
            if (healthCheck) {
                healthCheckQueries.add(query);
            } else {
                executedQueries.add(query);
                for (Map.Entry<Predicate<String>, Long> delay : delays.entrySet()) {
                    if (delay.getKey().test(query)) {
                        Thread.sleep(delay.getValue());
                    }
                }
                for (Map.Entry<Predicate<String>, List<Long>> delay : successiveDelays.entrySet()) {
                    if (delay.getKey().test(query)) {
                        List<Long> times = delay.getValue();
                        Thread.sleep(times.size() > 1 ? times.remove(0) : times.get(0));
                    }
                }
                Predicate<String> failingOnce = failingOnceQueries.stream().filter(rule -> rule.test(query)).findFirst().orElse(null);
                if (failingOnce != null) {
                    failingOnceQueries.remove(failingOnce);
                    send(exchange, 500, "text/plain", "query failure simulated by the test");
                    return;
                }
                if (failingQueries.stream().anyMatch(rule -> rule.test(query))) {
                    send(exchange, 500, "text/plain", "query failure simulated by the test");
                    return;
                }
                for (Map.Entry<Predicate<String>, Map.Entry<String, Boolean>> emptyBody : emptyBodies.entrySet()) {
                    if (emptyBody.getKey().test(query)) {
                        if (!emptyBody.getValue().getKey().isEmpty()) {
                            exchange.getResponseHeaders().set("Content-Type", emptyBody.getValue().getKey());
                        }
                        // 0: chunked, any length; -1: no body, Content-Length 0
                        exchange.sendResponseHeaders(200, emptyBody.getValue().getValue() ? 0 : -1);
                        exchange.getResponseBody().close();
                        return;
                    }
                }
                for (Map.Entry<Predicate<String>, String> fixedResponse : fixedResponses.entrySet()) {
                    if (fixedResponse.getKey().test(query)) {
                        send(exchange, 200, "application/sparql-results+json", fixedResponse.getValue());
                        return;
                    }
                }
            }
            Query parsedQuery = QueryFactory.create(query);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            synchronized (model) {
                try (QueryExecution execution = QueryExecutionFactory.create(parsedQuery, model)) {
                    if (parsedQuery.isAskType()) {
                        ResultSetFormatter.outputAsJSON(body, execution.execAsk());
                    } else {
                        ResultSetFormatter.outputAsJSON(body, execution.execSelect());
                    }
                }
            }
            boolean chunked = !healthCheck && chunkedQueries.stream().anyMatch(rule -> rule.test(query));
            send(exchange, 200, "application/sparql-results+json", body.toString(StandardCharsets.UTF_8), chunked);
        } catch (Exception e) {
            send(exchange, 500, "text/plain", String.valueOf(e.getMessage()));
        }
    }

    private static String readQuery(HttpExchange exchange) throws IOException {
        String parameters = "POST".equalsIgnoreCase(exchange.getRequestMethod())
                ? new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                : exchange.getRequestURI().getRawQuery();
        if (parameters == null) {
            return null;
        }
        for (String parameter : parameters.split("&")) {
            if (parameter.startsWith("query=")) {
                return URLDecoder.decode(parameter.substring("query=".length()), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        send(exchange, status, contentType, body, false);
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body, boolean chunked) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, chunked ? 0 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
