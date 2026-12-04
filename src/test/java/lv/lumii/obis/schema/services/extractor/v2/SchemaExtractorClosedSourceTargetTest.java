package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.common.SparqlQueryBuilder;
import lv.lumii.obis.schema.services.common.dto.QueryResponse;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorClassNodeInfo;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorPropertyNodeInfo;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Closed source / target checks and their failures (#508, development-plus 66b3087) against an in-memory SPARQL endpoint.
 * Data: a1 (A) -p-> b1 (B), u1 (no class) -p-> c1 (C), d1 (D) -p-> u2 (no class); a1 -q-> b1; a1 -r-> b1 and a blank node -r-> b1.
 * So p is closed neither at the property level nor for the source class D and the target class C; q is closed; r has a blank node
 * subject without a class (not closed source). A failed check gives a NOTE(CLOSED_SOURCE_TARGET) message and the closed mark false; with
 * estimateClosedSourceTarget and if every failed attempt took more than 45 seconds (set by a processor wrapper here), also the asserted size -1
 * and the message text. With -Dclosed.dump.dir=folder every scenario writes its closed marks and messages to a file, to compare two builds.
 */
class SchemaExtractorClosedSourceTargetTest {

    private static final String NS = "http://example.org/closed#";
    private static final String SOURCE_TEXT = "The closed source assertion may be inferred based on the query failure";
    private static final String TARGET_TEXT = "The closed target assertion may be inferred based on the query failure";
    private static final String CLOSED_SOURCE = "FIND_CLOSED_SOURCE_FOR_PROPERTY";
    private static final String CLOSED_TARGET = "FIND_CLOSED_TARGET_FOR_PROPERTY";
    private static final String CLOSED_TARGET_FOR_CLASS = "FIND_CLOSED_TARGET_FOR_PROPERTY_AND_CLASS";
    private static final String CLOSED_SOURCE_FOR_CLASS = "FIND_CLOSED_SOURCE_FOR_PROPERTY_AND_CLASS";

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
    void healthyEndpointGivesTheClosedMarks() {
        Schema schema = run("healthy", request(false), null);

        assertClosed(property(schema, "p"), false, false);
        assertClosed(property(schema, "q"), true, true);
        // the blank node subject has no class
        assertClosed(property(schema, "r"), false, true);
        assertThat(sourceClosedTarget(schema, "p", "A")).isTrue();
        assertThat(sourceClosedTarget(schema, "p", "D")).isFalse();
        assertThat(targetClosedSource(schema, "p", "B")).isTrue();
        assertThat(targetClosedSource(schema, "p", "C")).isFalse();
        assertThat(sourceClosedTarget(schema, "q", "A")).isTrue();
        assertThat(targetClosedSource(schema, "q", "B")).isTrue();
        assertThat(targetClosedSource(schema, "r", "B")).isFalse();
        assertThat(assertedSizes(schema)).containsOnlyNulls();
        assertThat(schema.getMessages()).noneMatch(message -> message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.CLOSED_SOURCE_TARGET);
    }

    static Stream<Arguments> failures() {
        List<Arguments> arguments = new ArrayList<>();
        for (String query : List.of(CLOSED_SOURCE, CLOSED_TARGET, CLOSED_TARGET_FOR_CLASS, CLOSED_SOURCE_FOR_CLASS)) {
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
    void failedCheckIsReportedAndEstimatedOnlyOnRequestAfterALongFailure(String query, boolean estimate, boolean longFailure) {
        endpoint.failWhen(text -> text.contains("FAIL_" + query));
        SchemaExtractorRequestDto request = request(estimate);
        String template = SchemaExtractorQueries.valueOf(query).getSparqlQuery();
        request.getQueries().put(query, template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"FAIL_" + query + "\" != \"\") "));

        Schema schema = run(query + "-" + estimate + "-" + longFailure, request, longFailure ? TimeUnit.SECONDS.toNanos(46) : null);

        boolean estimated = estimate && longFailure;
        Integer size = estimated ? -1 : null;
        boolean source = query.equals(CLOSED_SOURCE) || query.equals(CLOSED_SOURCE_FOR_CLASS);
        List<SchemaExtractorMessage> messages = schema.getMessages().stream().filter(message -> query.equals(message.getQueryName()))
                .filter(message -> message.getEntity().startsWith(NS)).toList();
        assertThat(messages).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getFunctionalityType, SchemaExtractorMessage::getMessage)
                .containsOnly(tuple(NOTE, SchemaExtractorMessage.FunctionalityType.CLOSED_SOURCE_TARGET, estimated ? (source ? SOURCE_TEXT : TARGET_TEXT) : null));
        switch (query) {
            case CLOSED_SOURCE -> {
                // a failure does not mean closed; the target class checks are done then
                for (String name : List.of("p", "q", "r")) {
                    assertThat(property(schema, name)).extracting(SchemaProperty::getClosedSource, SchemaProperty::getClosedSourceAssertedSize).containsExactly(false, size);
                }
                assertThat(messages).extracting(SchemaExtractorMessage::getEntity, SchemaExtractorMessage::getRelatedEntity)
                        .containsExactlyInAnyOrder(tuple(NS + "p", null), tuple(NS + "q", null), tuple(NS + "r", null));
                assertThat(targetClosedSource(schema, "q", "B")).isTrue();
                assertThat(targetClosedSource(schema, "p", "B")).isTrue();
                assertThat(targetClosedSource(schema, "p", "C")).isFalse();
                assertThat(targetClosedSource(schema, "r", "B")).isFalse();
            }
            case CLOSED_TARGET -> {
                for (String name : List.of("p", "q", "r")) {
                    assertThat(property(schema, name)).extracting(SchemaProperty::getClosedTarget, SchemaProperty::getClosedTargetAssertedSize).containsExactly(false, size);
                }
                assertThat(messages).extracting(SchemaExtractorMessage::getEntity, SchemaExtractorMessage::getRelatedEntity)
                        .containsExactlyInAnyOrder(tuple(NS + "p", null), tuple(NS + "q", null), tuple(NS + "r", null));
                assertThat(sourceClosedTarget(schema, "q", "A")).isTrue();
                assertThat(sourceClosedTarget(schema, "r", "A")).isTrue();
                assertThat(sourceClosedTarget(schema, "p", "A")).isTrue();
                assertThat(sourceClosedTarget(schema, "p", "D")).isFalse();
            }
            case CLOSED_TARGET_FOR_CLASS -> {
                // checked only for p (q and r have a closed target); the messages name the source class
                for (String sourceClass : List.of("A", "D")) {
                    assertThat(source(schema, "p", sourceClass)).extracting(SchemaPropertyLinkedClassDetails::getClosedTarget, SchemaPropertyLinkedClassDetails::getClosedTargetAssertedSize)
                            .containsExactly(false, size);
                }
                assertThat(messages).extracting(SchemaExtractorMessage::getEntity, SchemaExtractorMessage::getRelatedEntity)
                        .containsExactlyInAnyOrder(tuple(NS + "p", NS + "A"), tuple(NS + "p", NS + "D"));
                assertThat(property(schema, "p")).extracting(SchemaProperty::getClosedTarget, SchemaProperty::getClosedTargetAssertedSize).containsExactly(false, null);
            }
            default -> {
                // checked for p and r (q has a closed source); the messages name the target class
                for (String[] link : List.of(new String[]{"p", "B"}, new String[]{"p", "C"}, new String[]{"r", "B"})) {
                    assertThat(target(schema, link[0], link[1])).extracting(SchemaPropertyLinkedClassDetails::getClosedSource, SchemaPropertyLinkedClassDetails::getClosedSourceAssertedSize)
                            .containsExactly(false, size);
                }
                assertThat(messages).extracting(SchemaExtractorMessage::getEntity, SchemaExtractorMessage::getRelatedEntity)
                        .containsExactlyInAnyOrder(tuple(NS + "p", NS + "B"), tuple(NS + "p", NS + "C"), tuple(NS + "r", NS + "B"));
                assertThat(targetClosedSource(schema, "q", "B")).isTrue();
            }
        }
    }

    // two classification properties: the estimate needs every query to fail after a long run and no counterexample from any of them
    static Stream<Arguments> classificationProperties() {
        return Stream.of(Arguments.of("both-long", true, 50L, 50L, -1), Arguments.of("one-short", true, 50L, 5L, null),
                Arguments.of("counterexample", false, 50L, 0L, null));
    }

    @ParameterizedTest
    @MethodSource("classificationProperties")
    void everyClassificationPropertyCheckMustFailLong(String scenario, boolean typeQueryFails, long kindFailureSeconds, long typeFailureSeconds, Integer size) {
        String kind = NS + "kind";
        endpoint.failWhen(text -> text.contains(kind) || (typeQueryFails && text.contains(RDF.type.getURI())));
        SchemaExtractorRequestDto request = request(true);
        // the failing kind check first, then rdf:type (failing, or finding u1 without a class)
        request.setMainClassificationProperties(new LinkedHashSet<>(List.of(kind, RDF.type.getURI())));
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new FailureDurationProcessor(Map.of(kind, TimeUnit.SECONDS.toNanos(kindFailureSeconds),
                RDF.type.getURI(), TimeUnit.SECONDS.toNanos(typeFailureSeconds))));
        SchemaExtractorPropertyNodeInfo property = new SchemaExtractorPropertyNodeInfo();
        property.setPropertyName(NS + "p");
        property.setTripleCount(3L);
        property.setSourceClasses(new ArrayList<>(List.of(new SchemaExtractorClassNodeInfo(NS + "A", RDF.type.getURI(), false))));
        Schema schema = new Schema();

        extractor.determinePropertyClosedSources(schema, property, request, 1);

        assertThat(property.getIsClosedSource()).as(scenario).isFalse();
        assertThat(property.getClosedSourceAssertedSize()).as(scenario).isEqualTo(size);
        List<SchemaExtractorMessage> messages = schema.getMessages();
        assertThat(messages).as(scenario).hasSize(typeQueryFails ? 2 : 1)
                .extracting(SchemaExtractorMessage::getMessage).containsOnly(size != null ? SOURCE_TEXT : null);
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request, Long failedAttemptNanos) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(failedAttemptNanos != null ? new FailureDurationProcessor(Map.of("", failedAttemptNanos)) : new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    // the shortest failed attempt of a failed closed source / target query took the time given for the first text found in the query
    private static class FailureDurationProcessor extends SparqlEndpointProcessor {
        private final Map<String, Long> failedAttemptNanos;

        FailureDurationProcessor(Map<String, Long> failedAttemptNanos) {
            this.failedAttemptNanos = failedAttemptNanos;
        }

        @Override
        public QueryResponse read(SchemaExtractorRequestDto request, SparqlQueryBuilder queryBuilder) {
            QueryResponse response = super.read(request, queryBuilder);
            if (response.hasErrors() && queryBuilder.getQueryName().startsWith("FIND_CLOSED_")) {
                failedAttemptNanos.entrySet().stream().filter(entry -> queryBuilder.getQueryString().contains(entry.getKey())).findFirst()
                        .ifPresent(entry -> response.setShortestFailedAttemptDurationNanos(entry.getValue()));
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
        request.setCalculateSourceAndTargetPairs(true);
        request.setCalculateDomainsAndRanges(false);
        request.setIncludeDistinctSubjectsAndObjects(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.propertyLevel);
        request.setComputeBlankNodeStatistics(SchemaExtractorRequestDto.BlankNodeMode.no);
        request.setCalculateImportanceIndexes(SchemaExtractorRequestDto.ImportantIndexesMode.no);
        request.setCalculateClosedClassSets(true);
        request.setEstimateClosedSourceTarget(estimate);
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.none);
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
        Property p = model.createProperty(NS + "p");
        Property q = model.createProperty(NS + "q");
        Property r = model.createProperty(NS + "r");
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, model.createResource(NS + "B"));
        Resource c1 = model.createResource(NS + "c1").addProperty(RDF.type, model.createResource(NS + "C"));
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, model.createResource(NS + "A"));
        a1.addProperty(p, b1).addProperty(q, b1).addProperty(r, b1);
        model.createResource(NS + "u1").addProperty(p, c1);
        model.createResource(NS + "d1").addProperty(RDF.type, model.createResource(NS + "D")).addProperty(p, model.createResource(NS + "u2"));
        model.createResource().addProperty(r, b1);
        return model;
    }

    private static void assertClosed(SchemaProperty property, boolean closedSource, boolean closedTarget) {
        assertThat(property).extracting(SchemaProperty::getClosedSource, SchemaProperty::getClosedTarget).as(property.getFullName()).containsExactly(closedSource, closedTarget);
    }

    private static List<Integer> assertedSizes(Schema schema) {
        List<Integer> sizes = new ArrayList<>();
        schema.getProperties().stream().filter(property -> property.getFullName().startsWith(NS)).forEach(property -> {
            sizes.add(property.getClosedSourceAssertedSize());
            sizes.add(property.getClosedTargetAssertedSize());
            property.getSourceClasses().forEach(link -> sizes.add(link.getClosedTargetAssertedSize()));
            property.getTargetClasses().forEach(link -> sizes.add(link.getClosedSourceAssertedSize()));
        });
        return sizes;
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    private static SchemaPropertyLinkedClassDetails source(Schema schema, String property, String localClassName) {
        return property(schema, property).getSourceClasses().stream().filter(link -> (NS + localClassName).equals(link.getClassFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("source class not found: " + property + " " + localClassName));
    }

    private static SchemaPropertyLinkedClassDetails target(Schema schema, String property, String localClassName) {
        return property(schema, property).getTargetClasses().stream().filter(link -> (NS + localClassName).equals(link.getClassFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("target class not found: " + property + " " + localClassName));
    }

    private static Boolean sourceClosedTarget(Schema schema, String property, String localClassName) {
        return source(schema, property, localClassName).getClosedTarget();
    }

    private static Boolean targetClosedSource(Schema schema, String property, String localClassName) {
        return target(schema, property, localClassName).getClosedSource();
    }

    // Writes the closed marks and the messages, if -Dclosed.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("closed.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).forEach(property -> {
            lines.add(property.getFullName() + " closedSource=" + property.getClosedSource() + "/" + property.getClosedSourceAssertedSize()
                    + " closedTarget=" + property.getClosedTarget() + "/" + property.getClosedTargetAssertedSize());
            property.getSourceClasses().stream().sorted(Comparator.comparing(SchemaPropertyLinkedClassDetails::getClassFullName)).forEach(link -> lines.add("    source "
                    + link.getClassFullName() + " closedTarget=" + link.getClosedTarget() + "/" + link.getClosedTargetAssertedSize()));
            property.getTargetClasses().stream().sorted(Comparator.comparing(SchemaPropertyLinkedClassDetails::getClassFullName)).forEach(link -> lines.add("    target "
                    + link.getClassFullName() + " closedSource=" + link.getClosedSource() + "/" + link.getClosedSourceAssertedSize()));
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
