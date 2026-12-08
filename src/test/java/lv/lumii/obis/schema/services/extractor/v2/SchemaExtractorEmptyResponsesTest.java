package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.common.SparqlQueryBuilder;
import lv.lumii.obis.schema.services.common.dto.QueryResponse;
import lv.lumii.obis.schema.services.common.dto.QueryResponseError;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * An HTTP 200 response with an empty body: an ASK { <the SELECT> } decides whether it is an empty answer (the ASK answers false) or a
 * failure (the ASK finds rows, fails, or the query is a COUNT query, which always has a row); the failure has the status 200 and the
 * message "Empty SELECT response body", it is retried as other failures, without a second ASK. A cardinality estimate after such a
 * failure has its own text.
 * Data (as SchemaExtractorCardinalityTest): A (a1..a3) -p-> B (b1, b2), every a has one p and b1 has two p subjects; a1 -q-> b1, b2.
 * With -Dempty.dump.dir=folder every scenario writes its executed queries, cardinalities and messages to a file, so that two builds can be compared.
 */
class SchemaExtractorEmptyResponsesTest {

    private static final String NS = "http://example.org/card#";
    private static final String ESTIMATE_TEXT = "The cardinality has been set on the basis of the query failure";
    private static final String EMPTY_ESTIMATE_TEXT = "Cardinality estimate introduced on the basis of a failed empty response.";
    private static final String JSON = "application/sparql-results+json";

    private InMemorySparqlEndpoint endpoint;

    @BeforeEach
    void startEndpoint() throws Exception {
        endpoint = new InMemorySparqlEndpoint(buildData());
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.close();
    }

    // the fixture: Content-Length 0, or chunked without Content-Length; both with an empty body
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fixtureSendsAnEmptyBodyWithOrWithoutContentLength(boolean chunked) throws Exception {
        endpoint.emptyBodyWhen(query -> query.contains("EMPTY"), JSON, chunked);
        String url = endpoint.getUrl() + "?query=" + URLEncoder.encode("SELECT ?x WHERE { FILTER(\"EMPTY\" != \"\") ?x ?p ?y }", StandardCharsets.UTF_8);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofByteArray());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().firstValue("Content-Length")).isEqualTo(chunked ? Optional.empty() : Optional.of("0"));
        assertThat(response.headers().firstValue("Transfer-Encoding").isPresent()).isEqualTo(chunked);
    }

    static Stream<Arguments> emptyBodies() {
        return Stream.of(Arguments.of(JSON, false), Arguments.of(JSON, true), Arguments.of(null, false), Arguments.of("text/html", true));
    }

    // no rows: the ASK answers false, the empty body is an empty answer (no retry, no health check, no failure duration)
    @ParameterizedTest
    @MethodSource("emptyBodies")
    void emptyBodyConfirmedByTheAskIsAnEmptyAnswer(String contentType, boolean chunked) {
        endpoint.emptyBodyWhen(query -> query.contains("EMPTY") && !isAsk(query), contentType, chunked);
        String select = "SELECT ?x WHERE { FILTER(\"EMPTY\" != \"\") ?x <" + NS + "none> ?y } LIMIT 1";

        QueryResponse response = new SparqlEndpointProcessor().read(request(false), query(select));

        assertThat(response.hasErrors()).isFalse();
        assertThat(response.getResults()).isEmpty();
        assertThat(response.getQueryResponseError()).isNull();
        assertThat(response.getShortestFailedAttemptDurationNanos()).isNull();
        // the ASK has the SELECT as its subquery, without LIMIT 1
        assertThat(endpoint.getExecutedQueries()).hasSize(2);
        assertThat(endpoint.getExecutedQueries().get(0)).isEqualTo(select);
        assertThat(endpoint.getExecutedQueries().get(1)).startsWith("ASK").contains("SELECT", "EMPTY", NS + "none").doesNotContain("LIMIT");
        assertThat(endpoint.getHealthCheckQueries()).isEmpty();
        dump("confirmed-" + (contentType == null ? "none" : contentType.replaceAll("[^a-z]", "_")) + "-" + chunked, null, response);
    }

    // the first confirmed empty answer of an extraction (its correlation id) is logged at INFO with the endpoint and the query, later ones not
    @Test
    void firstConfirmedEmptyAnswerOfAnExtractionIsLoggedAtInfo() {
        endpoint.emptyBodyWhen(query -> query.contains("EMPTY") && !isAsk(query), JSON, false);
        SparqlQueryBuilder select = query("SELECT ?x WHERE { FILTER(\"EMPTY\" != \"\") ?x <" + NS + "none> ?y } LIMIT 1");
        String first = "empty-info-" + System.nanoTime();
        String second = first + "-second";

        List<String> lines;
        try (ExtractorConsoleCapture console = new ExtractorConsoleCapture(SparqlEndpointProcessor.class)) {
            SchemaExtractorRequestDto request = request(false);
            request.setCorrelationId(first);
            assertThat(new SparqlEndpointProcessor().read(request, select).hasErrors()).isFalse();
            assertThat(new SparqlEndpointProcessor().read(request, select).hasErrors()).isFalse();
            request.setCorrelationId(second);
            assertThat(new SparqlEndpointProcessor().read(request, select).hasErrors()).isFalse();
            lines = console.lines().stream().filter(line -> line.contains("empty HTTP 200 body")).toList();
        }

        String text = " - the endpoint [ " + endpoint.getUrl() + " ] answered FIND_PROPERTY_MAX_CARDINALITY with an empty HTTP 200 body and an ASK "
                + "confirmed that it has no results: such answers are taken as empty results (further ones are logged at DEBUG)";
        assertThat(lines).containsExactly(first + text, second + text);
        assertThat(endpoint.getExecutedQueries()).filteredOn(SchemaExtractorEmptyResponsesTest::isAsk).hasSize(3);
    }

    // rows: the ASK answers true, the empty body is a failure (status 200), retried after a health check, without a second ASK
    @Test
    void emptyBodyWithRowsFoundByTheAskIsAFailure() {
        endpoint.emptyBodyWhen(query -> query.contains("EMPTY") && !isAsk(query), JSON, true);

        QueryResponse response = new SparqlEndpointProcessor().read(request(false), query("SELECT ?x WHERE { FILTER(\"EMPTY\" != \"\") ?x <" + NS + "p> ?y } LIMIT 1"));

        assertEmptyBodyFailure(response);
        assertThat(endpoint.getExecutedQueries()).hasSize(3);
        assertThat(endpoint.getExecutedQueries()).filteredOn(SchemaExtractorEmptyResponsesTest::isAsk).hasSize(1);
        assertThat(endpoint.getHealthCheckQueries()).isNotEmpty();
        dump("rows", null, response);
    }

    // the ASK fails: the empty body is a failure
    @Test
    void emptyBodyIsAFailureWhenTheAskFails() {
        endpoint.emptyBodyWhen(query -> query.contains("EMPTY") && !isAsk(query), JSON, false);
        endpoint.failWhen(SchemaExtractorEmptyResponsesTest::isAsk);

        QueryResponse response = new SparqlEndpointProcessor().read(request(false), query("SELECT ?x WHERE { FILTER(\"EMPTY\" != \"\") ?x <" + NS + "none> ?y } LIMIT 1"));

        assertEmptyBodyFailure(response);
        assertThat(endpoint.getExecutedQueries()).filteredOn(SchemaExtractorEmptyResponsesTest::isAsk).hasSize(1);
        dump("ask-fails", null, response);
    }

    // a COUNT query always has a row: no ASK, the empty body is a failure
    @Test
    void emptyBodyOfACountQueryIsAFailureWithoutAsk() {
        endpoint.emptyBodyWhen(query -> query.contains("EMPTY") && !isAsk(query), JSON, false);

        QueryResponse response = new SparqlEndpointProcessor().read(request(false),
                query("SELECT (COUNT(?x) AS ?n) WHERE { FILTER(\"EMPTY\" != \"\") ?x <" + NS + "none> ?y }"));

        assertEmptyBodyFailure(response);
        assertThat(endpoint.getExecutedQueries()).hasSize(2).noneMatch(SchemaExtractorEmptyResponsesTest::isAsk);
        dump("count", null, response);
    }

    // the first attempt fails (HTTP 500), the retry gets the empty body: the ASK checks it then
    @Test
    void emptyBodyOfTheRetryIsCheckedByTheAsk() {
        endpoint.failOnceWhen(query -> query.contains("EMPTY") && !isAsk(query));
        endpoint.emptyBodyWhen(query -> query.contains("EMPTY") && !isAsk(query), JSON, false);

        QueryResponse response = new SparqlEndpointProcessor().read(request(false), query("SELECT ?x WHERE { FILTER(\"EMPTY\" != \"\") ?x <" + NS + "none> ?y } LIMIT 1"));

        assertThat(response.hasErrors()).isFalse();
        assertThat(response.getResults()).isEmpty();
        assertThat(endpoint.getExecutedQueries()).hasSize(3);
        assertThat(endpoint.getExecutedQueries().get(2)).startsWith("ASK");
        dump("retry-confirmed", null, response);
    }

    // an answer without Content-Length (its first byte is checked) is read as before
    @Test
    void chunkedAnswerIsReadAsBefore() {
        endpoint.chunkedWhen(query -> query.contains("CHUNKED"));

        QueryResponse response = new SparqlEndpointProcessor().read(request(false), query("SELECT ?x WHERE { FILTER(\"CHUNKED\" != \"\") ?x <" + NS + "p> ?y }"));

        assertThat(response.hasErrors()).isFalse();
        assertThat(response.getResults()).hasSize(3);
        assertThat(endpoint.getExecutedQueries()).hasSize(1);
        dump("chunked", null, response);
    }

    static Stream<Arguments> cardinalityQueries() {
        List<Arguments> arguments = new ArrayList<>();
        for (String query : List.of("FIND_PROPERTY_MIN_CARDINALITY", "FIND_PROPERTY_MAX_CARDINALITY", "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE",
                "FIND_INVERSE_PROPERTY_MAX_CARDINALITY", "FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET", "FIND_INVERSE_PROPERTY_MIN_CARDINALITY")) {
            for (boolean estimate : List.of(false, true)) {
                arguments.add(Arguments.of(query, estimate));
            }
        }
        return arguments.stream();
    }

    // Every request of one cardinality query gets an empty body. Without rows (the ASK answers false) it is the empty answer: the same
    // cardinality as from a healthy endpoint, no message. With rows it is a failure: a NOTE, with estimateCardinalities and a long failure
    // the estimate 1 with the empty response text (also where the ASK has found rows); a withdrawn estimate loses its text.
    @ParameterizedTest
    @MethodSource("cardinalityQueries")
    void emptyCardinalityAnswer(String query, boolean estimate) {
        SchemaExtractorRequestDto request = request(estimate);
        request.getQueries().put(query, SchemaExtractorQueries.valueOf(query).getSparqlQuery().replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"EMPTY_" + query + "\" != \"\") "));
        endpoint.emptyBodyWhen(text -> text.contains("EMPTY_" + query + "\"") && !isAsk(text), JSON, false);

        Schema schema = run(query + "-" + estimate, request);

        List<SchemaExtractorMessage> messages = schema.getMessages().stream().filter(message -> query.equals(message.getQueryName()))
                .filter(message -> message.getEntity().startsWith(NS)).toList();
        for (String name : List.of("p", "q")) {
            // the healthy cardinality (see SchemaExtractorCardinalityTest.healthyEndpointGivesTheCardinalities); 1 (or the minimum 1) means no rows
            int healthy = healthyCardinality(query, name);
            boolean rows = query.contains("MIN") ? healthy == 0 : healthy == -1;
            boolean withdrawn = ("FIND_PROPERTY_MAX_CARDINALITY".equals(query) && "q".equals(name))
                    || ("FIND_INVERSE_PROPERTY_MAX_CARDINALITY".equals(query) && "p".equals(name));
            boolean estimated = rows && estimate && !withdrawn;
            if (rows) {
                assertThat(messages).filteredOn(message -> (NS + name).equals(message.getEntity()))
                        .extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getFunctionalityType, SchemaExtractorMessage::getMessage)
                        .containsExactly(tuple(NOTE, SchemaExtractorMessage.FunctionalityType.CARDINALITY, estimated ? EMPTY_ESTIMATE_TEXT : null));
            } else {
                assertThat(messages).noneMatch(message -> (NS + name).equals(message.getEntity()));
            }
            Integer expected = !rows ? Integer.valueOf(healthy) : estimated ? Integer.valueOf(1) : query.contains("MIN") ? Integer.valueOf(0) : Integer.valueOf(-1);
            Integer size = estimated ? Integer.valueOf(-1) : null;
            assertThat(cardinality(schema, query, name)).containsExactly(expected, size);
        }
        assertThat(schema.getMessages()).noneMatch(message -> ESTIMATE_TEXT.equals(message.getMessage()));
    }

    private static int healthyCardinality(String query, String name) {
        boolean p = "p".equals(name);
        return switch (query) {
            case "FIND_PROPERTY_MIN_CARDINALITY" -> p ? 1 : 0;
            case "FIND_PROPERTY_MAX_CARDINALITY", "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE" -> p ? 1 : -1;
            case "FIND_INVERSE_PROPERTY_MAX_CARDINALITY", "FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET" -> p ? -1 : 1;
            default -> 1;
        };
    }

    // the cardinality set by the query and its assertion size
    private static List<Integer> cardinality(Schema schema, String query, String name) {
        SchemaProperty property = property(schema, name);
        SchemaPropertyLinkedClassDetails source = property.getSourceClasses().stream().filter(link -> (NS + "A").equals(link.getClassFullName())).findFirst().orElseThrow();
        SchemaPropertyLinkedClassDetails target = property.getTargetClasses().stream().filter(link -> (NS + "B").equals(link.getClassFullName())).findFirst().orElseThrow();
        List<Integer> values = new ArrayList<>();
        switch (query) {
            case "FIND_PROPERTY_MIN_CARDINALITY" -> { values.add(source.getMinCardinality()); values.add(source.getMinCardinalityAssertionSize()); }
            case "FIND_PROPERTY_MAX_CARDINALITY" -> { values.add(property.getMaxCardinality()); values.add(property.getMaxCardinalityAssertionSize()); }
            case "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE" -> { values.add(source.getMaxCardinality()); values.add(source.getMaxCardinalityAssertionSize()); }
            case "FIND_INVERSE_PROPERTY_MAX_CARDINALITY" -> { values.add(property.getMaxInverseCardinality()); values.add(property.getMaxInverseCardinalityAssertionSize()); }
            case "FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET" -> { values.add(target.getMaxInverseCardinality()); values.add(target.getMaxInverseCardinalityAssertionSize()); }
            default -> { values.add(target.getMinInverseCardinality()); values.add(target.getMinInverseCardinalityAssertionSize()); }
        }
        return values;
    }

    private static void assertEmptyBodyFailure(QueryResponse response) {
        assertThat(response.hasErrors()).isTrue();
        assertThat(response.getQueryResponseError()).extracting(QueryResponseError::getErrorStatusCode, QueryResponseError::getResponseMessage)
                .containsExactly(200, "Empty SELECT response body");
        assertThat(response.getShortestFailedAttemptDurationNanos()).isNotNull();
    }

    private static boolean isAsk(String query) {
        return query.trim().startsWith("ASK");
    }

    private static SparqlQueryBuilder query(String text) {
        return new SparqlQueryBuilder(text, SchemaExtractorQueries.FIND_PROPERTY_MAX_CARDINALITY);
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new FailureDurationProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema, null);
        return schema;
    }

    // every failed attempt of a failed cardinality query took 46 s (an estimate is possible)
    private static class FailureDurationProcessor extends SparqlEndpointProcessor {
        @Override
        public QueryResponse read(SchemaExtractorRequestDto request, SparqlQueryBuilder queryBuilder) {
            QueryResponse response = super.read(request, queryBuilder);
            if (response.hasErrors() && queryBuilder.getQueryName().contains("CARDINALITY")) {
                response.setShortestFailedAttemptDurationNanos(TimeUnit.SECONDS.toNanos(46));
            }
            return response;
        }
    }

    private SchemaExtractorRequestDto request(boolean estimate) {
        SchemaExtractorRequestDto request = new SchemaExtractorRequestDto("test");
        request.setEndpointUrl(endpoint.getUrl());
        request.setCalculateSubClassRelations(false);
        request.setCalculateMultipleInheritanceSuperclasses(false);
        request.setMinimalAnalyzedClassSize(1);
        request.setRequireClasses(true);
        request.setValidateClassesList(false);
        request.setValidatePropertiesList(false);
        request.setCalculatePropertyPropertyRelations(false);
        request.setCalculateSourceAndTargetPairs(false);
        request.setCalculateDomainsAndRanges(false);
        request.setIncludeDistinctSubjectsAndObjects(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.propertyLevel);
        request.setComputeBlankNodeStatistics(SchemaExtractorRequestDto.BlankNodeMode.no);
        request.setCalculateImportanceIndexes(SchemaExtractorRequestDto.ImportantIndexesMode.no);
        request.setCalculateClosedClassSets(false);
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.propertyLevelAndClassContext);
        request.setEstimateCardinalities(estimate);
        request.setCalculateDataTypes(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.none);
        request.setCalculateInstanceNamespaces(SchemaExtractorRequestDto.InstanceNamespacesMode.no);
        request.setAddIntersectionClasses(SchemaExtractorRequestDto.ShowIntersectionClassesMode.no);
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.no);
        request.setCalculateDistinctTriples(false);
        request.setCrossCheckTargetClassesOnNonLiteralPropertyObjectCheckFailure(false);
        request.setDelayOnFailure(0L);
        request.setWaitingTimeForEndpoint(1L);
        request.setEnableLogging(false);
        request.setLogNoClassesForProperty(SchemaExtractorRequestDto.NoClassesLoggingOptions.no);
        return request;
    }

    private static Model buildData() {
        Model model = ModelFactory.createDefaultModel();
        Resource classA = model.createResource(NS + "A");
        Resource classB = model.createResource(NS + "B");
        Property p = model.createProperty(NS + "p");
        Property q = model.createProperty(NS + "q");
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(q, b1).addProperty(q, b2);
        model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(p, b2);
        model.createResource(NS + "a3").addProperty(RDF.type, classA).addProperty(p, b1);
        return model;
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    // Writes the executed queries, the response or the cardinalities and the messages, if -Dempty.dump.dir is given
    private void dump(String scenario, Schema schema, QueryResponse response) {
        String folder = System.getProperty("empty.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        if (response != null) {
            lines.add("errors=" + response.hasErrors() + " results=" + response.getResults().size() + " error="
                    + (response.getQueryResponseError() == null ? null : response.getQueryResponseError().getErrorStatusCode() + " " + response.getQueryResponseError().getResponseMessage()));
        }
        if (schema != null) {
            schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).forEach(property -> {
                lines.add(property.getFullName() + " max=" + property.getMaxCardinality() + "/" + property.getMaxCardinalityAssertionSize()
                        + " inverseMax=" + property.getMaxInverseCardinality() + "/" + property.getMaxInverseCardinalityAssertionSize());
                property.getSourceClasses().forEach(link -> lines.add("    source " + link.getClassFullName() + " min=" + link.getMinCardinality() + "/"
                        + link.getMinCardinalityAssertionSize() + " max=" + link.getMaxCardinality() + "/" + link.getMaxCardinalityAssertionSize()));
                property.getTargetClasses().forEach(link -> lines.add("    target " + link.getClassFullName() + " inverseMin=" + link.getMinInverseCardinality() + "/"
                        + link.getMinInverseCardinalityAssertionSize() + " inverseMax=" + link.getMaxInverseCardinality() + "/" + link.getMaxInverseCardinalityAssertionSize()));
            });
            schema.getMessages().stream().map(message -> message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " "
                    + message.getRelatedEntity() + " " + message.getQueryName() + " " + message.getMessage()).sorted().forEach(lines::add);
        }
        endpoint.getExecutedQueries().stream().map(query -> "query " + query.replaceAll("\\s+", " ")).sorted().forEach(lines::add);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
