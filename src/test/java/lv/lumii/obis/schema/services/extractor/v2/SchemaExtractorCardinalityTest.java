package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.common.SparqlQueryBuilder;
import lv.lumii.obis.schema.services.common.dto.QueryResponse;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Cardinality checks and their failures (#507, development-plus ebdb153) against an in-memory SPARQL endpoint.
 * Data: A (a1..a3) -p-> B (b1, b2), every a has one p and b1 has two p subjects; a1 -q-> b1, b2 (a2, a3 have no q).
 * A failed cardinality query gives a NOTE(CARDINALITY) message; the cardinality is set from the failure (1, assertion size -1) only with
 * estimateCardinalities and if every failed attempt took more than 45 seconds - such a duration is set by a processor wrapper in the tests.
 * An estimated property level maximum (inverse maximum) is withdrawn by a counterexample of a source (target) class check (development-plus 78b128f).
 * With -Dcardinality.dump.dir=folder every scenario writes its cardinalities and messages to a file, so that two builds can be compared.
 */
class SchemaExtractorCardinalityTest {

    private static final String NS = "http://example.org/card#";
    private static final String ESTIMATE_TEXT = "The cardinality has been set on the basis of the query failure";
    private static final List<String> CLASS_LEVEL_QUERIES = List.of("FIND_PROPERTY_MIN_CARDINALITY", "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE",
            "FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET", "FIND_INVERSE_PROPERTY_MIN_CARDINALITY");

    private InMemorySparqlEndpoint endpoint;

    @BeforeEach
    void startEndpoint() throws Exception {
        endpoint = new InMemorySparqlEndpoint(buildData());
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.close();
    }

    @Test
    void healthyEndpointGivesTheCardinalities() {
        Schema schema = run("healthy", request(false), false);

        assertThat(property(schema, "p").getMaxCardinality()).isEqualTo(1);
        assertThat(property(schema, "p").getMaxInverseCardinality()).isEqualTo(-1);
        assertThat(property(schema, "q").getMaxCardinality()).isEqualTo(-1);
        assertThat(property(schema, "q").getMaxInverseCardinality()).isEqualTo(1);
        assertThat(source(schema, "p")).extracting(SchemaPropertyLinkedClassDetails::getMinCardinality, SchemaPropertyLinkedClassDetails::getMaxCardinality).containsExactly(1, 1);
        assertThat(source(schema, "q")).extracting(SchemaPropertyLinkedClassDetails::getMinCardinality, SchemaPropertyLinkedClassDetails::getMaxCardinality).containsExactly(0, -1);
        assertThat(target(schema, "p")).extracting(SchemaPropertyLinkedClassDetails::getMinInverseCardinality, SchemaPropertyLinkedClassDetails::getMaxInverseCardinality)
                .containsExactly(1, -1);
        assertThat(target(schema, "q")).extracting(SchemaPropertyLinkedClassDetails::getMinInverseCardinality, SchemaPropertyLinkedClassDetails::getMaxInverseCardinality)
                .containsExactly(1, 1);
        assertThat(schema.getMessages()).noneMatch(message -> message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.CARDINALITY);
    }

    static Stream<Arguments> failures() {
        List<Arguments> arguments = new ArrayList<>();
        for (String query : List.of("FIND_PROPERTY_MIN_CARDINALITY", "FIND_PROPERTY_MAX_CARDINALITY", "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE",
                "FIND_INVERSE_PROPERTY_MAX_CARDINALITY", "FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET", "FIND_INVERSE_PROPERTY_MIN_CARDINALITY")) {
            for (boolean estimate : List.of(false, true)) {
                for (boolean longFailure : List.of(false, true)) {
                    arguments.add(Arguments.of(query, estimate, longFailure));
                }
            }
        }
        return arguments.stream();
    }

    @ParameterizedTest
    @MethodSource("failures")
    void failedCardinalityQueryIsReportedAndEstimatedOnlyOnRequestAfterALongFailure(String query, boolean estimate, boolean longFailure) {
        endpoint.failWhen(text -> text.contains("FAIL_" + query));
        SchemaExtractorRequestDto request = request(estimate);
        String template = SchemaExtractorQueries.valueOf(query).getSparqlQuery();
        request.getQueries().put(query, template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"FAIL_" + query + "\" != \"\") "));

        Schema schema = run(query + "-" + estimate + "-" + longFailure, request, longFailure);

        boolean classLevel = CLASS_LEVEL_QUERIES.contains(query);
        // the messages about p and q (rdf:type is a property too)
        List<SchemaExtractorMessage> messages = schema.getMessages().stream().filter(message -> query.equals(message.getQueryName()))
                .filter(message -> message.getEntity().startsWith(NS)).toList();
        // a class context query names its class
        assertThat(messages).hasSize(2)
                .allMatch(message -> classLevel == (message.getRelatedEntity() != null));
        for (String name : List.of("p", "q")) {
            // the class context checks find a counterexample to the property level maximum of q (a1 has two q values) and to the inverse maximum of p
            // (b1 has two p subjects): such an estimate is withdrawn (development-plus 78b128f)
            boolean withdrawn = ("FIND_PROPERTY_MAX_CARDINALITY".equals(query) && "q".equals(name))
                    || ("FIND_INVERSE_PROPERTY_MAX_CARDINALITY".equals(query) && "p".equals(name));
            boolean estimated = estimate && longFailure && !withdrawn;
            assertThat(messages).filteredOn(message -> (NS + name).equals(message.getEntity()))
                    .extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getFunctionalityType, SchemaExtractorMessage::getMessage)
                    .containsExactly(tuple(NOTE, SchemaExtractorMessage.FunctionalityType.CARDINALITY, estimated ? ESTIMATE_TEXT : null));
            Integer failedMin = estimated ? 1 : 0;
            Integer failedMax = estimated ? 1 : -1;
            Integer size = estimated ? -1 : null;
            switch (query) {
                case "FIND_PROPERTY_MIN_CARDINALITY" -> assertThat(source(schema, name))
                        .extracting(SchemaPropertyLinkedClassDetails::getMinCardinality, SchemaPropertyLinkedClassDetails::getMinCardinalityAssertionSize).containsExactly(failedMin, size);
                case "FIND_PROPERTY_MAX_CARDINALITY" -> assertThat(property(schema, name))
                        .extracting(SchemaProperty::getMaxCardinality, SchemaProperty::getMaxCardinalityAssertionSize).containsExactly(failedMax, size);
                case "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE" -> assertThat(source(schema, name))
                        .extracting(SchemaPropertyLinkedClassDetails::getMaxCardinality, SchemaPropertyLinkedClassDetails::getMaxCardinalityAssertionSize).containsExactly(failedMax, size);
                case "FIND_INVERSE_PROPERTY_MAX_CARDINALITY" -> assertThat(property(schema, name))
                        .extracting(SchemaProperty::getMaxInverseCardinality, SchemaProperty::getMaxInverseCardinalityAssertionSize).containsExactly(failedMax, size);
                case "FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET" -> assertThat(target(schema, name))
                        .extracting(SchemaPropertyLinkedClassDetails::getMaxInverseCardinality, SchemaPropertyLinkedClassDetails::getMaxInverseCardinalityAssertionSize)
                        .containsExactly(failedMax, size);
                default -> assertThat(target(schema, name))
                        .extracting(SchemaPropertyLinkedClassDetails::getMinInverseCardinality, SchemaPropertyLinkedClassDetails::getMinInverseCardinalityAssertionSize)
                        .containsExactly(failedMin, size);
            }
        }
    }

    @Test
    void failedAttemptDurationIsTheShortestOfTheFailedAttempts() {
        endpoint.delayWhen(query -> query.contains("FAIL_SLOW"), 300);
        endpoint.failWhen(query -> query.contains("FAIL_"));
        SparqlEndpointProcessor processor = new SparqlEndpointProcessor();
        SchemaExtractorRequestDto request = request(true);

        QueryResponse failed = processor.read(request, query("SELECT ?x WHERE { FILTER(\"FAIL_SLOW\" != \"\") ?x ?p ?y } LIMIT 1"));
        QueryResponse fastFailed = processor.read(request, query("SELECT ?x WHERE { FILTER(\"FAIL_FAST\" != \"\") ?x ?p ?y } LIMIT 1"));
        QueryResponse succeeded = processor.read(request, query("SELECT ?x WHERE { ?x ?p ?y } LIMIT 1"));

        assertThat(failed.hasErrors()).isTrue();
        // both attempts were delayed: the shortest one took at least the delay; the health checks and waiting are not included
        assertThat(failed.getShortestFailedAttemptDurationNanos()).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(300)).isLessThan(TimeUnit.SECONDS.toNanos(5));
        assertThat(fastFailed.getShortestFailedAttemptDurationNanos()).isLessThan(TimeUnit.MILLISECONDS.toNanos(300));
        assertThat(succeeded.getShortestFailedAttemptDurationNanos()).isNull();
    }

    @Test
    void successfulRetryKeepsTheFailedAttemptDuration() {
        endpoint.delayWhen(query -> query.contains("RETRY"), 200);
        endpoint.failOnceWhen(query -> query.contains("RETRY"));
        SparqlEndpointProcessor processor = new SparqlEndpointProcessor();

        QueryResponse response = processor.read(request(true), query("SELECT ?x WHERE { FILTER(\"RETRY\" != \"\") ?x ?p ?y } LIMIT 1"));

        assertThat(response.hasErrors()).isFalse();
        assertThat(response.getShortestFailedAttemptDurationNanos()).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(200));
    }

    // the shortest failed attempt (attempts 5 s + 50 s give 5 s, 50 s + 51 s give 50 s) must be longer than 45 s; exactly 45 s is an ordinary failure
    static Stream<Arguments> failureDurations() {
        return Stream.of(Arguments.of(5_000L, false), Arguments.of(44_900L, false), Arguments.of(45_000L, false), Arguments.of(45_100L, true),
                Arguments.of(50_000L, true));
    }

    @ParameterizedTest
    @MethodSource("failureDurations")
    void cardinalityIsEstimatedOnlyAfterAFailureLongerThan45Seconds(long shortestFailedAttemptMillis, boolean estimated) {
        String query = "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE";
        endpoint.failWhen(text -> text.contains("FAIL_" + query));
        SchemaExtractorRequestDto request = request(true);
        String template = SchemaExtractorQueries.valueOf(query).getSparqlQuery();
        request.getQueries().put(query, template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"FAIL_" + query + "\" != \"\") "));

        Schema schema = run(query + "-after-" + shortestFailedAttemptMillis + "ms", request, TimeUnit.MILLISECONDS.toNanos(shortestFailedAttemptMillis));

        for (String name : List.of("p", "q")) {
            assertThat(source(schema, name)).extracting(SchemaPropertyLinkedClassDetails::getMaxCardinality, SchemaPropertyLinkedClassDetails::getMaxCardinalityAssertionSize)
                    .containsExactly(estimated ? 1 : -1, estimated ? -1 : null);
        }
        assertThat(schema.getMessages()).filteredOn(message -> query.equals(message.getQueryName()) && message.getEntity().startsWith(NS))
                .hasSize(2).extracting(SchemaExtractorMessage::getMessage).containsOnly(estimated ? ESTIMATE_TEXT : null);
    }

    // the attempt times scaled down (1 s = 20 ms): 5 s + 50 s, 50 s + 5 s and 50 s + 51 s;
    // the 900 ms between a short and a long attempt leave room for pauses of a loaded test JVM
    static Stream<Arguments> attemptPairs() {
        return Stream.of(Arguments.of(100L, 1000L), Arguments.of(1000L, 100L), Arguments.of(1000L, 1020L));
    }

    @ParameterizedTest
    @MethodSource("attemptPairs")
    void retriedQueryKeepsItsShorterFailedAttempt(long firstAttemptMillis, long secondAttemptMillis) {
        endpoint.delaysWhen(text -> text.contains("FAIL_TWICE"), firstAttemptMillis, secondAttemptMillis);
        endpoint.failWhen(text -> text.contains("FAIL_TWICE"));
        SparqlEndpointProcessor processor = new SparqlEndpointProcessor();
        SchemaExtractorRequestDto request = request(true);
        // a first query to the new endpoint, so that the measured attempts do not include setting up the connection
        assertThat(processor.read(request, query("SELECT ?x WHERE { ?x ?p ?y } LIMIT 1")).hasErrors()).isFalse();

        QueryResponse response = processor.read(request, query("SELECT ?x WHERE { FILTER(\"FAIL_TWICE\" != \"\") ?x ?p ?y } LIMIT 1"));

        long shorter = Math.min(firstAttemptMillis, secondAttemptMillis);
        long longer = Math.max(firstAttemptMillis, secondAttemptMillis);
        assertThat(endpoint.getExecutedQueries()).filteredOn(text -> text.contains("FAIL_TWICE")).hasSize(2);
        assertThat(response.hasErrors()).isTrue();
        assertThat(response.getShortestFailedAttemptDurationNanos()).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(shorter));
        if (longer - shorter > 100) {
            // the longer attempt is not the one kept
            assertThat(response.getShortestFailedAttemptDurationNanos()).isLessThan(TimeUnit.MILLISECONDS.toNanos(longer));
        }
    }

    private static SparqlQueryBuilder query(String text) {
        return new SparqlQueryBuilder(text, SchemaExtractorQueries.FIND_PROPERTY_MAX_CARDINALITY);
    }

    // 78b128f: the withdrawal needs a successful class context check with a counterexample
    @Test
    void failedClassContextCheckDoesNotWithdrawThePropertyLevelEstimate() {
        SchemaExtractorRequestDto request = request(true);
        failQueries(request, "FIND_PROPERTY_MAX_CARDINALITY", "FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE",
                "FIND_INVERSE_PROPERTY_MAX_CARDINALITY", "FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET");

        Schema schema = run("withdrawal-class-check-failed", request, true);

        for (String name : List.of("p", "q")) {
            assertThat(property(schema, name)).extracting(SchemaProperty::getMaxCardinality, SchemaProperty::getMaxCardinalityAssertionSize,
                    SchemaProperty::getMaxInverseCardinality, SchemaProperty::getMaxInverseCardinalityAssertionSize).containsExactly(1, -1, 1, -1);
            assertThat(source(schema, name)).extracting(SchemaPropertyLinkedClassDetails::getMaxCardinality, SchemaPropertyLinkedClassDetails::getMaxCardinalityAssertionSize)
                    .containsExactly(1, -1);
            assertThat(target(schema, name)).extracting(SchemaPropertyLinkedClassDetails::getMaxInverseCardinality,
                    SchemaPropertyLinkedClassDetails::getMaxInverseCardinalityAssertionSize).containsExactly(1, -1);
        }
        assertThat(estimateMessages(schema, "FIND_PROPERTY_MAX_CARDINALITY")).containsExactlyInAnyOrder(NS + "p", NS + "q");
        assertThat(estimateMessages(schema, "FIND_INVERSE_PROPERTY_MAX_CARDINALITY")).containsExactlyInAnyOrder(NS + "p", NS + "q");
    }

    // 78b128f: without the class context checks (propertyLevelOnly) nothing withdraws the estimate
    @Test
    void propertyLevelEstimateIsKeptWithoutClassContextChecks() {
        SchemaExtractorRequestDto request = request(true);
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.propertyLevelOnly);
        failQueries(request, "FIND_PROPERTY_MAX_CARDINALITY", "FIND_INVERSE_PROPERTY_MAX_CARDINALITY");

        Schema schema = run("withdrawal-property-level-only", request, true);

        for (String name : List.of("p", "q")) {
            assertThat(property(schema, name)).extracting(SchemaProperty::getMaxCardinality, SchemaProperty::getMaxCardinalityAssertionSize,
                    SchemaProperty::getMaxInverseCardinality, SchemaProperty::getMaxInverseCardinalityAssertionSize).containsExactly(1, -1, 1, -1);
        }
        assertThat(estimateMessages(schema, "FIND_PROPERTY_MAX_CARDINALITY")).containsExactlyInAnyOrder(NS + "p", NS + "q");
        assertThat(estimateMessages(schema, "FIND_INVERSE_PROPERTY_MAX_CARDINALITY")).containsExactlyInAnyOrder(NS + "p", NS + "q");
    }

    // the given queries fail on the in-memory endpoint
    private void failQueries(SchemaExtractorRequestDto request, String... queries) {
        endpoint.failWhen(text -> text.contains("FAIL_"));
        for (String query : queries) {
            String template = SchemaExtractorQueries.valueOf(query).getSparqlQuery();
            request.getQueries().put(query, template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"FAIL_" + query + "\" != \"\") "));
        }
    }

    // the properties (of the test namespace) whose failure message of the query has the estimate text
    private static List<String> estimateMessages(Schema schema, String query) {
        return schema.getMessages().stream().filter(message -> query.equals(message.getQueryName()) && message.getEntity().startsWith(NS))
                .filter(message -> ESTIMATE_TEXT.equals(message.getMessage())).map(SchemaExtractorMessage::getEntity).toList();
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request, boolean longFailures) {
        return run(scenario, request, longFailures ? Long.valueOf(TimeUnit.SECONDS.toNanos(46)) : null);
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request, Long failedAttemptNanos) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(failedAttemptNanos != null ? new FailureDurationProcessor(failedAttemptNanos) : new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    // the shortest failed attempt of a failed cardinality query took the given time
    private static class FailureDurationProcessor extends SparqlEndpointProcessor {
        private final long failedAttemptNanos;

        FailureDurationProcessor(long failedAttemptNanos) {
            this.failedAttemptNanos = failedAttemptNanos;
        }

        @Override
        public QueryResponse read(SchemaExtractorRequestDto request, SparqlQueryBuilder queryBuilder) {
            QueryResponse response = super.read(request, queryBuilder);
            if (response.hasErrors() && queryBuilder.getQueryName().contains("CARDINALITY")) {
                response.setShortestFailedAttemptDurationNanos(failedAttemptNanos);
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

    private static SchemaPropertyLinkedClassDetails source(Schema schema, String localName) {
        return property(schema, localName).getSourceClasses().stream().filter(link -> (NS + "A").equals(link.getClassFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("source class A not found: " + localName));
    }

    private static SchemaPropertyLinkedClassDetails target(Schema schema, String localName) {
        return property(schema, localName).getTargetClasses().stream().filter(link -> (NS + "B").equals(link.getClassFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("target class B not found: " + localName));
    }

    // Writes the cardinalities and the messages, if -Dcardinality.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("cardinality.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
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
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
