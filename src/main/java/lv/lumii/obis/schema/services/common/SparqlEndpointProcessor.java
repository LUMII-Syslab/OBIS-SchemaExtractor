package lv.lumii.obis.schema.services.common;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import lombok.extern.slf4j.Slf4j;
import lv.lumii.obis.schema.services.SchemaUtil;
import lv.lumii.obis.schema.services.SparqlEndpointException;
import lv.lumii.obis.schema.services.common.dto.*;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.http.HttpEnv;
import org.apache.jena.query.*;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.out.NodeFmtLib;

import org.apache.jena.sparql.engine.http.QueryExceptionHTTP;
import org.apache.jena.sparql.exec.http.QueryExecutionHTTP;
import org.apache.jena.sparql.exec.http.QueryExecutionHTTPBuilder;
import org.apache.jena.sparql.exec.http.QuerySendMode;
import org.apache.jena.sparql.syntax.ElementGroup;
import org.apache.jena.sparql.syntax.ElementSubQuery;
import org.springframework.stereotype.Service;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import static lv.lumii.obis.schema.services.extractor.v2.SchemaExtractorQueries.*;
import static lv.lumii.obis.schema.services.extractor.v2.SchemaExtractorQueries.QueryType;

@Slf4j
@Service
public class SparqlEndpointProcessor {

    private static final int RETRY_COUNT = 2;
    private static final int FAST_QUERY_RETRY_SECONDS = 15;
    private static final long FAST_QUERY_RETRY_NANOS = Duration.ofSeconds(FAST_QUERY_RETRY_SECONDS).toNanos();
    private static final int INSTANCE_BATCH_BLOCK_SIZE = 1000;
    private static final int INSTANCE_BATCH_MIN_POSITIVE_COUNTS = 100;
    private static final Set<String> INSTANCE_PROPERTY_BATCH_QUERIES = Set.of(
            FIND_INSTANCE_OUTGOING_PROPERTIES.name(), FIND_INSTANCE_OUTGOING_PROPERTIES_DISTINCT.name(),
            FIND_INSTANCE_INCOMING_PROPERTIES.name(), FIND_INSTANCE_INCOMING_PROPERTIES_DISTINCT.name());
    private static final long HEALTH_CHECK_TIMEOUT_SECONDS = 120L;
    private static final Set<Integer> GET_REJECTION_STATUS_CODES = Set.of(403, 405, 414, 431);
    private static final AtomicLong HEALTH_CHECK_SEQUENCE = new AtomicLong();

    private static final String[] FALLBACK_ACCEPT_HEADERS = {
            "application/sparql-results+json",
            "application/sparql-results+xml",
            "text/tab-separated-values",
            "text/csv",
            "application/json",
            "application/xml"
    };

    /**
     * Actual methods for SchemaExtractor V2
     */
    @Nonnull
    // Retain a successful retry's method in this extraction request while keeping transport availability internal.
    public QueryResponse read(@Nonnull SchemaExtractorRequestDto request, @Nonnull SparqlQueryBuilder queryBuilder) {
        Long timeout = calculateTimeout(request, queryBuilder);
        SparqlEndpointConfig config = new SparqlEndpointConfig(request.getCorrelationId(), request.getEndpointUrl(), request.getGraphName(), request.getEnableLogging(),
                request.getPostMethod(), request.getAcceptHeaderForSparqlResults(), timeout, request.getDelayOnFailure(), request.getWaitingTimeForEndpoint());
        config.setGetMethodAvailable(request.getGetMethodAvailable());
        config.setPostMethodAvailable(request.getPostMethodAvailable());
        QueryResponse response = read(config, queryBuilder, true);
        if (!response.hasErrors() && request.getPostMethod() != config.isPostRequest()) {
            log.info("{} - regular query method changed from {} to {} after successful retry of {} at [ {} ]",
                    request.getCorrelationId(), request.getPostMethod() ? "POST" : "GET", config.isPostRequest() ? "POST" : "GET",
                    queryBuilder.getQueryName(), SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName()));
            request.setPostMethod(config.isPostRequest());
        }
        return response;
    }

    public boolean checkEndpointHealthAndStopExecutionOnError(@Nonnull SparqlEndpointConfig request, boolean applyWaiting) {
        boolean endpointIsHealthyWithoutRetries = true;
        AtomicBoolean isEndpointHealthy = new AtomicBoolean(checkEndpointHealthQuery(request));
        if (applyWaiting) {
            if (!isEndpointHealthy.get()) {
                endpointIsHealthyWithoutRetries = false;
                // wait 1 minute
                waitForEndpoint(request, 60 * 1000L);
                isEndpointHealthy.set(checkEndpointHealthQuery(request));
                if (!isEndpointHealthy.get()) {
                    // wait 15 minutes periods for the time <= request.getWaitingTimeForEndpoint()
                    // if getWaitingTimeForEndpoint == 0 then wait forever
                    long waitingIterations = (request.getWaitingTimeForEndpoint() != null && request.getWaitingTimeForEndpoint() > 15)
                            ? request.getWaitingTimeForEndpoint() / 15 : 1;
                    boolean waitForever = request.getWaitingTimeForEndpoint() == null || request.getWaitingTimeForEndpoint() <= 0;
                    while (waitingIterations > 0 || waitForever) {
                        if (!waitForever) waitingIterations--;
                        waitForEndpoint(request, 15 * 60 * 1000L);
                        isEndpointHealthy.set(checkEndpointHealthQuery(request));
                        if (isEndpointHealthy.get()) break;
                    }
                }
            }
        }
        if (isEndpointHealthy.get()) {
            if (request.getDelayOnFailure() != null && request.getDelayOnFailure() > 0L) {
                log.info(String.format("The endpoint [ %s ] is available and in working state - schema extractor execution [ %s ] will be resumed in %d seconds",
                        SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName()), request.getCorrelationId(), request.getDelayOnFailure()));
                try {
                    Thread.sleep(request.getDelayOnFailure() * 1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            } else {
                log.info(String.format("The endpoint [ %s ] is available and in working state - schema extractor execution [ %s ] is in progress",
                        SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName()), request.getCorrelationId()));
            }
        } else {
            String stoppingError = String.format("The endpoint [ %s ] is not available, stopping the schema extraction for the request [ %s ]",
                    SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName()), request.getCorrelationId());
            log.error(stoppingError);
            throw new SparqlEndpointException(stoppingError);
        }
        return endpointIsHealthyWithoutRetries;
    }

    // Honor explicit initial probes while preferring known-available POST for later health checks without changing regular-query selection.
    public boolean checkEndpointHealthQuery(@Nonnull SchemaExtractorRequestDto request) {
        return isHealthy(checkEndpointHealth(request));
    }

    // Retain the probe result so an initial TLS certificate failure can be reported to the caller.
    @Nonnull
    public QueryResponse checkEndpointHealth(@Nonnull SchemaExtractorRequestDto request) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(ENDPOINT_HEALTH_CHECK.getSparqlQuery(), ENDPOINT_HEALTH_CHECK);
        SparqlEndpointConfig config = new SparqlEndpointConfig(request.getCorrelationId(), request.getEndpointUrl(), request.getGraphName(), request.getEnableLogging(),
                request.getPostMethodAvailable() == null ? request.getPostMethod() : request.getPostMethodAvailable(),
                request.getAcceptHeaderForSparqlResults(), healthCheckTimeout(null), null, null);

        QueryResponse response = read(config, queryBuilder, false);

        if (isNotAcceptable(response)) {
            log.error("The endpoint does not support multi-value Accept headers");
            for (String acceptHeader : FALLBACK_ACCEPT_HEADERS) {
                log.info("Checking endpoint availability with Accept header = " + acceptHeader);
                config.setAcceptHeaderForSparqlResults(acceptHeader);
                response = read(config, queryBuilder, false);
                if (!isNotAcceptable(response)) {
                    break;
                }
            }
        }

        if (!response.hasErrors() && StringUtils.isNotEmpty(config.getAcceptHeaderForSparqlResults())) {
            request.setAcceptHeaderForSparqlResults(config.getAcceptHeaderForSparqlResults());
            log.info("The endpoint is using Accept header = " + request.getAcceptHeaderForSparqlResults());
        }

        return response;
    }

    public static boolean isHealthy(@Nonnull QueryResponse response) {
        return !response.hasErrors() && !response.getResults().isEmpty();
    }

    private boolean isNotAcceptable(QueryResponse response) {
        return response.hasErrors()
                && response.getQueryResponseError() != null
                && response.getQueryResponseError().getErrorStatusCode() == QueryResponseError.NOT_ACCEPTABLE_CODE
                && QueryResponseError.NOT_ACCEPTABLE_MSG.equals(response.getQueryResponseError().getResponseMessage());
    }

    // Prefer available POST for retry health checks and cap their timeout independently of the regular query.
    private boolean checkEndpointHealthQuery(@Nonnull SparqlEndpointConfig config) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(ENDPOINT_HEALTH_CHECK.getSparqlQuery(), ENDPOINT_HEALTH_CHECK);
        SparqlEndpointConfig healthConfig = new SparqlEndpointConfig(config.getCorrelationId(), config.getEndpointUrl(), config.getGraphName(), config.isEnableLogging(),
                config.getPostMethodAvailable() == null ? config.isPostRequest() : config.getPostMethodAvailable(),
                config.getAcceptHeaderForSparqlResults(), healthCheckTimeout(config.getTimeout()), config.getDelayOnFailure(), config.getWaitingTimeForEndpoint());
        return isHealthy(read(healthConfig, queryBuilder, false));
    }

    private static long healthCheckTimeout(@Nullable Long queryTimeout) {
        return queryTimeout != null && queryTimeout > 0L
                ? Math.min(queryTimeout, HEALTH_CHECK_TIMEOUT_SECONDS) : HEALTH_CHECK_TIMEOUT_SECONDS;
    }

    private void waitForEndpoint(@Nonnull SparqlEndpointConfig request, @Nonnull Long sleepTime) {
        log.error(String.format("The endpoint is not healthy - [ %s ]. Stopping the execution [ %s ] and will retry after %d %s.",
                SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName()),
                request.getCorrelationId(), sleepTime / 1000 / 60, (sleepTime / 1000 / 60) == 1 ? "minute" : "minutes"));
        try {
            Thread.sleep(sleepTime);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    @Nonnull
    // Execute the full query while routing normal server diagnostics through the builder's abbreviated instance representation.
    private QueryResponse read(@Nonnull SparqlEndpointConfig request, @Nonnull SparqlQueryBuilder queryBuilder, boolean withRetry) {

        // Refresh each health request, including format fallbacks, without changing the response acceptance rules.
        if (ENDPOINT_HEALTH_CHECK.name().equals(queryBuilder.getQueryName())) {
            queryBuilder.withContextParam("<healthCheckToken>", Instant.now() + "-" + HEALTH_CHECK_SEQUENCE.incrementAndGet());
        }
        String query = queryBuilder.build();
        if (query == null) {
            QueryResponse response = new QueryResponse();
            response.setHasErrors(true);
            return response;
        }

        if (request.isEnableLogging()) {
            log.info(queryBuilder.getQueryName() + (request.getTimeout() != null ? " (timeout: " + request.getTimeout() + "s)" : "") + "\n" + queryBuilder.getQueryStringForLogging());
        }

        return requestData(request, queryBuilder.getQueryName(), queryBuilder.getQueryString(), queryBuilder.getQueryStringForLogging(), queryBuilder.getQueryType(), request.getTimeout(), 1, withRetry, false);
    }

    @Nonnull
    // Discard incomplete result streams on failure and keep error and retry logs on the same abbreviated query representation.
    private QueryResponse requestData(@Nonnull SparqlEndpointConfig request, @Nonnull String queryName, @Nonnull String sparqlQuery, String loggedQuery, @Nullable QueryType queryType,
                                      @Nullable Long timeout, int attempt, boolean withRetry, boolean emptyResponseSeen) {
        LocalDateTime startTime = LocalDateTime.now();
        // Track failed-attempt durations separately so health checks and waiting cannot affect cardinality estimates.
        long attemptStartNanos = System.nanoTime();
        QueryResponse response = new QueryResponse();
        List<QueryResult> queryResults = null;
        ResultSet resultSet;
        boolean healthCheck = ENDPOINT_HEALTH_CHECK.name().equals(queryName);
        SparqlResponseHttpClient httpClient = new SparqlResponseHttpClient(HttpEnv.getHttpClient(request.getEndpointUrl(), null));
        QueryExecutionHTTP queryExecutor = getQueryExecutor(request.getEndpointUrl(), request.getGraphName(), sparqlQuery, request.isPostRequest(),
                request.getAcceptHeaderForSparqlResults(), timeout, healthCheck, httpClient);
        try {
            resultSet = queryExecutor.execSelect();
            if (attempt > 1) {
                log.info(String.format("SPARQL Endpoint returned a valid response after an attempt number %d", attempt));
            }
            queryResults = new ArrayList<>();
            if (resultSet != null) {
                List<String> resultVariables = resultSet.getResultVars();
                boolean checkBatchRows = INSTANCE_PROPERTY_BATCH_QUERIES.contains(queryName);
                int blockRows = 0;
                int positiveCounts = 0;
                while (resultSet.hasNext()) {
                    QuerySolution row = resultSet.next();
                    if (checkBatchRows) {
                        if (hasPositivePropertyCount(row)) positiveCounts++;
                        if (++blockRows == INSTANCE_BATCH_BLOCK_SIZE) {
                            if (positiveCounts < INSTANCE_BATCH_MIN_POSITIVE_COUNTS) {
                                throw new InstanceBatchResponseException(positiveCounts);
                            }
                            blockRows = 0;
                            positiveCounts = 0;
                        }
                    }
                    buildQueryResultObject(queryResults, resultVariables, row);
                }
            }
        } catch (Exception e) {
            long failedAttemptDurationNanos = System.nanoTime() - attemptStartNanos;
            // Keep retry and estimate timing tied to the SELECT attempt, before any ASK or health check.
            long failedAttemptSeconds = Duration.between(startTime, LocalDateTime.now()).getSeconds();
            boolean batchRejected = e instanceof InstanceBatchResponseException;
            if (batchRejected) {
                try { httpClient.closeResponseBody(); }
                catch (IOException closingFailure) { e.addSuppressed(closingFailure); }
            }
            boolean emptyHttp200 = SparqlResponseHttpClient.isEmptyHttp200Body(e);
            if (emptyHttp200 && !emptyResponseSeen && confirmEmptySelectResponse(request, queryName, sparqlQuery, timeout, healthCheck)) {
                response.setExecutionTime(Duration.between(startTime, LocalDateTime.now()).getSeconds());
                response.setResults(new ArrayList<>());
                return response;
            }
            if (!batchRejected) response.setShortestFailedAttemptDurationNanos(failedAttemptDurationNanos);
            queryResults = null;
            int httpStatus = 0;
            if (emptyHttp200) {
                httpStatus = 200;
                response.setQueryResponseError(new QueryResponseError(httpStatus, "Empty SELECT response body"));
            } else if (e instanceof QueryExceptionHTTP httpException) {
                httpStatus = httpException.getStatusCode();
                response.setQueryResponseError(new QueryResponseError(httpStatus, httpException.getResponseMessage()));
            } else {
                response.setQueryResponseError(new QueryResponseError(500, e.getMessage()));
            }
            String certificateError = CertificateErrors.describe(e, request.getEndpointUrl(), request.getGraphName());
            if (certificateError != null) {
                response.getQueryResponseError().setCertificateError(certificateError);
                if (withRetry) log.error("{}", certificateError);
            }
            String failureStatus = httpStatus > 0 ? "HTTP " + httpStatus : "no HTTP status, " + e.getClass().getSimpleName();
            String loggedError = emptyHttp200 ? "Empty SELECT response body"
                    : batchRejected || sparqlQuery.equals(loggedQuery) ? e.getMessage() : failureStatus;
            String method = request.isPostRequest() ? "POST" : "GET";
            if (withRetry) {
                log.error("SPARQL Endpoint Exception [{}] via {}: '{}'. This was attempt number {} for the query {}",
                        failureStatus, method, loggedError, attempt, queryName);
                log.error("\n" + loggedQuery);
                // A rejected batch goes straight to the caller's smaller-batch fallback.
                if (attempt < RETRY_COUNT && !batchRejected) {
                    // A GET rejection warrants an immediate POST attempt regardless of the initial query duration.
                    boolean immediatePostRetry = !healthCheck && !request.isPostRequest()
                            && Boolean.TRUE.equals(request.getPostMethodAvailable()) && GET_REJECTION_STATUS_CODES.contains(httpStatus);
                    boolean canRetry = immediatePostRetry;
                    if (!immediatePostRetry) {
                        log.warn(String.format("SPARQL queries encountered errors, running validation queries to check the endpoint availability - [ %s ]",
                                SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName())));
                        boolean endpointIsHealthyWithoutRetries = checkEndpointHealthAndStopExecutionOnError(request, true);
                        canRetry = !endpointIsHealthyWithoutRetries || !QueryType.SMALL.equals(queryType) || failedAttemptSeconds < FAST_QUERY_RETRY_SECONDS;
                    }
                    if (canRetry) {
                        boolean originalPostMethod = request.isPostRequest();
                        boolean fastMethodSwitch = !healthCheck && failedAttemptSeconds < FAST_QUERY_RETRY_SECONDS
                                && Boolean.TRUE.equals(request.getGetMethodAvailable()) && Boolean.TRUE.equals(request.getPostMethodAvailable());
                        if (immediatePostRetry || fastMethodSwitch) {
                            request.setPostRequest(!originalPostMethod);
                            log.info("Retrying SPARQL query {} with {} after {} via {}", queryName,
                                    request.isPostRequest() ? "POST" : "GET", failureStatus, method);
                        }
                        QueryResponse retried = requestData(request, queryName, sparqlQuery, loggedQuery, queryType, timeout,
                                attempt + 1, withRetry, emptyResponseSeen || emptyHttp200);
                        Long retriedFailureDurationNanos = retried.getShortestFailedAttemptDurationNanos();
                        if (retriedFailureDurationNanos != null) {
                            // Preserve whether both endpoint failures were fast before retaining only the shorter duration.
                            retried.setBothAttemptsFailedFast(retried.hasErrors()
                                    && failedAttemptDurationNanos < FAST_QUERY_RETRY_NANOS
                                    && retriedFailureDurationNanos < FAST_QUERY_RETRY_NANOS);
                            retried.setShortestFailedAttemptDurationNanos(Math.min(failedAttemptDurationNanos, retriedFailureDurationNanos));
                        } else if (!retried.hasErrors()) {
                            retried.setShortestFailedAttemptDurationNanos(failedAttemptDurationNanos);
                        }
                        if (retried.hasErrors()) request.setPostRequest(originalPostMethod);
                        return retried;
                    }
                }
            } else {
                log.error("SPARQL Endpoint Exception [{}] via {}: '{}' for the query {}", failureStatus, method, loggedError, queryName);
                log.error("\n" + loggedQuery);
            }
        } finally {
            queryExecutor.close();
        }

        LocalDateTime endTime = LocalDateTime.now();
        long executionTimeInSeconds = Duration.between(startTime, endTime).getSeconds();
        response.setExecutionTime(executionTimeInSeconds);

        if (queryResults != null) {
            response.setHasErrors(false);
            response.setResults(queryResults);
        } else {
            response.setHasErrors(true);
            response.setResults(new ArrayList<>());
        }

        return response;
    }

    private boolean hasPositivePropertyCount(QuerySolution row) {
        if (!row.contains("property") || !(row.get("instances") instanceof Literal count)) return false;
        try {
            return Long.parseLong(count.getString()) > 0;
        } catch (NumberFormatException failure) {
            return false;
        }
    }

    private static final class InstanceBatchResponseException extends RuntimeException {
        InstanceBatchResponseException(int positiveCounts) {
            super("Instance batch result block had %d positive property counts in %d rows (minimum %d)"
                    .formatted(positiveCounts, INSTANCE_BATCH_BLOCK_SIZE, INSTANCE_BATCH_MIN_POSITIVE_COUNTS));
        }
    }

    // An ASK can confirm that the SELECT had no rows but cannot recover an omitted result row.
    private boolean confirmEmptySelectResponse(SparqlEndpointConfig request, String queryName, String sparqlQuery,
                                              Long timeout, boolean healthCheck) {
        try {
            Query select = QueryFactory.create(sparqlQuery);
            if (!select.isSelectType() || select.getAggregators().stream()
                    .anyMatch(aggregate -> "COUNT".equals(aggregate.getAggregator().getName()))) return false;

            Query ask = new Query(select.getPrologue());
            if (select.explicitlySetBaseURI()) ask.setBaseURI(select.getBaseURI());
            ask.setQueryAskType();
            select.getGraphURIs().forEach(ask::addGraphURI);
            select.getNamedGraphURIs().forEach(ask::addNamedGraphURI);
            // The prologue and dataset clauses belong to the outer ASK.
            select.setBaseURI(null);
            select.getPrefixMapping().clearNsPrefixMap();
            select.getGraphURIs().clear();
            select.getNamedGraphURIs().clear();
            if (select.getLimit() == 1) select.setLimit(Query.NOLIMIT);
            ElementGroup pattern = new ElementGroup();
            pattern.addElement(new ElementSubQuery(select));
            ask.setQueryPattern(pattern);

            SparqlResponseHttpClient httpClient = new SparqlResponseHttpClient(HttpEnv.getHttpClient(request.getEndpointUrl(), null));
            try (QueryExecutionHTTP executor = getQueryExecutor(request.getEndpointUrl(), request.getGraphName(), ask.serialize(),
                    request.isPostRequest(), request.getAcceptHeaderForSparqlResults(), timeout, healthCheck, httpClient)) {
                if (executor.execAsk()) {
                    log.debug("ASK found rows for {} after an empty HTTP 200 response", queryName);
                    return false;
                }
                log.debug("ASK confirmed no rows for {} after an empty HTTP 200 response", queryName);
                return true;
            }
        } catch (Exception failure) {
            log.debug("ASK could not confirm the empty HTTP 200 response for {}: {}", queryName, failure.getClass().getSimpleName());
            return false;
        }
    }

    private void buildQueryResultObject(@Nonnull List<QueryResult> queryResults, List<String> resultVariables, QuerySolution resultItem) {
        if (resultItem == null || resultVariables == null || resultVariables.isEmpty()) {
            return;
        }
        QueryResult queryResult = new QueryResult();
        for (String key : resultVariables) {
            RDFNode value = resultItem.get(key);
            if (value == null) {
                continue;
            }
            QueryResultObject queryResultObject = new QueryResultObject();
            if (value instanceof Resource) {
                Resource uriValue = value.asResource();
                queryResultObject.setValue(uriValue.getURI());
                queryResultObject.setFullName(uriValue.getURI());
                queryResultObject.setLocalName(uriValue.getLocalName());
                queryResultObject.setNamespace(uriValue.getNameSpace());
                queryResultObject.setIsLiteral(false);
            } else if (value instanceof Literal) {
                Literal literal = value.asLiteral();
                queryResultObject.setValue(literal.getString());
                queryResultObject.setFullName(literal.getString());
                queryResultObject.setLocalName(literal.getString());
                queryResultObject.setDataType(literal.getDatatypeURI());
                queryResultObject.setIsLiteral(true);
                String language = literal.getLanguage();
                if (StringUtils.isNotEmpty(language)) {
                    queryResultObject.setLanguage(language);
                    queryResultObject.setFullName(NodeFmtLib.strNT(literal.asNode()));
                } else if (StringUtils.isNotEmpty(queryResultObject.getDataType())) {
                    queryResultObject.setFullName("\"" + queryResultObject.getLocalName() + "\"^^<" + queryResultObject.getDataType() + ">");
                }
            } else {
                queryResultObject.setValue(value.toString().split("\\^\\^")[0]);
            }
            queryResult.addResultObject(key, queryResultObject);
        }
        queryResults.add(queryResult);
    }

    // Recover missing or unusable result types while retaining Jena's client, connection pool and content negotiation.
    private QueryExecutionHTTP getQueryExecutor(@Nonnull String endpointUrl, @Nullable String graphName, @Nonnull String query, boolean isPostMethod,
                                                @Nullable String acceptHeaderForSparqlResults, @Nullable Long timeout, boolean healthCheck,
                                                SparqlResponseHttpClient httpClient) {

        QueryExecutionHTTPBuilder builder = QueryExecutionHTTP.create().endpoint(endpointUrl).queryString(query)
                .httpClient(httpClient);

        // Apply HTTP cache controls only to health requests while preserving the shared client and regular-query headers.
        if (healthCheck) builder.httpHeader("Cache-Control", "no-cache, no-store");

        // If no MIME type is configured, leave the Accept header unset so the SPARQL client uses its default content negotiation.
        if (StringUtils.isNotEmpty(acceptHeaderForSparqlResults)) {
            builder = builder.acceptHeader(acceptHeaderForSparqlResults);
        }
        if (StringUtils.isNotEmpty(graphName)) {
            builder = builder.addDefaultGraphURI(graphName);
        }
        if (isPostMethod) {
            builder = builder.sendMode(QuerySendMode.asPostForm);
        } else {
            builder = builder.sendMode(QuerySendMode.asGetAlways);
        }
        if (timeout != null) {
            builder.timeout(timeout * 1000);
        }
        return builder.build();
    }

    @Nullable
    private Long calculateTimeout(@Nonnull SchemaExtractorRequestDto request, @Nonnull SparqlQueryBuilder queryBuilder) {
        QueryType queryType = queryBuilder.getQueryType();
        if (QueryType.LARGE.equals(queryType) && request.getLargeQueryTimeout() > 0L) {
            return request.getLargeQueryTimeout();
        }
        if (QueryType.SMALL.equals(queryType) && request.getSmallQueryTimeout() > 0L) {
            return request.getSmallQueryTimeout();
        }
        return null;
    }

    /**
     * Deprecated methods for SchemaExtractor V1
     */

    @Nonnull
    public List<QueryResult> read(@Nonnull SchemaExtractorRequestDto request, @Nonnull lv.lumii.obis.schema.services.extractor.v1.SchemaExtractorQueries queryItem) {
        return read(request, queryItem.name(), queryItem.getSparqlQuery());
    }

    @Nonnull
    public List<QueryResult> read(@Nonnull SchemaExtractorRequestDto request, @Nonnull String queryName, @Nonnull String sparqlQuery) {
        SparqlEndpointConfig config = new SparqlEndpointConfig(request.getCorrelationId(), request.getEndpointUrl(), request.getGraphName(), request.getEnableLogging(), request.getPostMethod(), null);
        config.setAcceptHeaderForSparqlResults(request.getAcceptHeaderForSparqlResults());
        return read(config, queryName, sparqlQuery);
    }

    @Nonnull
    public List<QueryResult> read(@Nonnull SparqlEndpointConfig request, @Nonnull String queryName, @Nonnull String sparqlQuery) {
        return read(request, queryName, sparqlQuery, true).getResults();
    }

    @Nonnull
    private QueryResponse read(@Nonnull SparqlEndpointConfig request, @Nonnull String queryName, @Nonnull String sparqlQuery, boolean withRetry) {

        Query query;
        try {
            query = QueryFactory.create(sparqlQuery);
        } catch (Exception e) {
            log.error(String.format("SPARQL query syntax or formatting exception for the query %s", queryName));
            log.error("\n" + sparqlQuery);
            QueryResponse response = new QueryResponse();
            response.setHasErrors(true);
            return response;
        }

        if (request.isEnableLogging()) {
            log.info(queryName + "\n" + sparqlQuery);
        }

        // Preserve legacy callers by using their unchanged query for both execution and diagnostics.
        return requestData(request, queryName, sparqlQuery, sparqlQuery, null, null, 1, true, false);
    }

}
