package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.ClassPair;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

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
import static lv.lumii.obis.schema.services.extractor.v2.SchemaExtractorQueries.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Domain / range checks, their failures and estimates (development-plus 37c2b71) against an in-memory SPARQL endpoint.
 * Classes A {a1, a2, a3, k1}, B {b1, b2}, C {c1}, X {e1, k1, k2}:
 * p: a1 -> b1, a2 -> b2 (domain A, range B);
 * m: a1 -> b1, a2 -> "lit" (a literal object, so B is not the range);
 * s: a1, a2, a3 -> b1, e1 -> b1 (A is not the domain, shown by the pair check of the target B);
 * t: a1 -> b1, a1 -> b2, a2 -> c1 (B is not the range, shown by the pair check of the source A);
 * u: a1, a2, a3, k1 -> b1, k2 -> o1 (no class) (A is not the domain, shown only by the importance index check of X against A).
 * A failed check gives a NOTE(DOMAIN_RANGE) message; with estimateDomainRange and if every failed attempt took more than 45 seconds (set by a
 * processor wrapper here), also the asserted size -1 on the class link or the class pair and the message text. With -Ddomainrange.dump.dir=folder
 * every scenario writes its domain / range marks and messages to a file, to compare two builds.
 */
class SchemaExtractorDomainRangeTest {

    private static final String NS = "http://example.org/dr#";
    private static final String MARKER = "FAIL_";
    private static final String DOMAIN_TEXT = "The domain assertion may be inferred based on the query failure";
    private static final String RANGE_TEXT = "The range assertion may be inferred based on the query failure";
    private static final long LONG_FAILURE = TimeUnit.SECONDS.toNanos(46);

    private InMemorySparqlEndpoint endpoint;

    @BeforeEach
    void startEndpoint() throws Exception {
        endpoint = new InMemorySparqlEndpoint(buildData());
        endpoint.failWhen(query -> query.contains(MARKER));
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.close();
    }

    @Test
    void healthyEndpointGivesDomainsAndRangesWithoutMarkers() {
        Schema schema = run("healthy", request(true), null);

        assertThat(source(schema, "p", "A").getIsPrincipal()).isTrue();
        assertThat(target(schema, "p", "B").getIsPrincipal()).isTrue();
        assertThat(pair(schema, "p", "A", "B")).extracting(ClassPair::getIsPrincipalSource, ClassPair::getIsPrincipalTarget).containsExactly(true, true);
        assertThat(source(schema, "s", "A").getIsPrincipal()).isNotEqualTo(Boolean.TRUE);
        assertThat(target(schema, "t", "B").getIsPrincipal()).isNotEqualTo(Boolean.TRUE);
        assertThat(target(schema, "m", "B").getIsPrincipal()).isNotEqualTo(Boolean.TRUE);
        assertThat(domainRangeMessages(schema)).isEmpty();
        assertThat(markers(schema)).containsOnlyNulls();
    }

    static Stream<Arguments> failures() {
        List<Arguments> arguments = new ArrayList<>();
        for (SchemaExtractorQueries query : List.of(CHECK_DOMAIN_FOR_PROPERTY, CHECK_RANGE_FOR_PROPERTY, CHECK_RANGE_FOR_PAIR_SOURCE, CHECK_DOMAIN_FOR_PAIR_TARGET)) {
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
    void failedCheckIsReportedAndEstimatedOnlyOnRequestAfterALongFailure(SchemaExtractorQueries query, boolean estimate, boolean longFailure) {
        SchemaExtractorRequestDto request = request(estimate);
        fail(request, List.of(query));

        Schema schema = run(query.name() + (estimate ? "-estimate" : "") + (longFailure ? "-long" : "-short"), request, longFailure ? LONG_FAILURE : null);

        boolean estimated = estimate && longFailure;
        Integer marker = estimated ? Integer.valueOf(-1) : null;
        boolean domain = query == CHECK_DOMAIN_FOR_PROPERTY || query == CHECK_DOMAIN_FOR_PAIR_TARGET;
        // the related entity: the checked class at the property level, the fixed class of the pair otherwise
        String related = NS + (query == CHECK_DOMAIN_FOR_PROPERTY || query == CHECK_RANGE_FOR_PAIR_SOURCE ? "A" : "B");
        switch (query) {
            case CHECK_DOMAIN_FOR_PROPERTY -> assertThat(source(schema, "p", "A")).extracting(SchemaPropertyLinkedClassDetails::getIsPrincipal,
                    SchemaPropertyLinkedClassDetails::getPrincipalAssertedSize).containsExactly(false, marker);
            case CHECK_RANGE_FOR_PROPERTY -> assertThat(target(schema, "p", "B")).extracting(SchemaPropertyLinkedClassDetails::getIsPrincipal,
                    SchemaPropertyLinkedClassDetails::getPrincipalAssertedSize).containsExactly(false, marker);
            case CHECK_RANGE_FOR_PAIR_SOURCE -> assertThat(pair(schema, "p", "A", "B")).extracting(ClassPair::getIsPrincipalTarget,
                    ClassPair::getTargetPrincipalAssertedSize).containsExactly(false, marker);
            case CHECK_DOMAIN_FOR_PAIR_TARGET -> assertThat(pair(schema, "p", "A", "B")).extracting(ClassPair::getIsPrincipalSource,
                    ClassPair::getSourcePrincipalAssertedSize).containsExactly(false, marker);
            default -> throw new IllegalArgumentException(query.name());
        }
        assertThat(messages(schema, query, "p")).hasSize(1).allMatch(message -> message.getMessageLevel() == NOTE
                        && message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.DOMAIN_RANGE)
                .extracting(SchemaExtractorMessage::getRelatedEntity, SchemaExtractorMessage::getMessage)
                .containsExactly(tuple(related, estimated ? (domain ? DOMAIN_TEXT : RANGE_TEXT) : null));
        // without the estimate no asserted size anywhere
        if (!estimated) {
            assertThat(markers(schema)).containsOnlyNulls();
        }
    }

    @Test
    void counterexampleOfAPairCheckWithdrawsThePropertyLevelEstimate() {
        SchemaExtractorRequestDto request = request(true);
        request.setCalculateImportanceIndexes(SchemaExtractorRequestDto.ImportantIndexesMode.no);
        fail(request, List.of(CHECK_DOMAIN_FOR_PROPERTY, CHECK_RANGE_FOR_PROPERTY));

        Schema schema = run("pair-counterexample", request, LONG_FAILURE);

        // p: no counterexample, the estimates stay
        assertThat(source(schema, "p", "A").getPrincipalAssertedSize()).isEqualTo(-1);
        assertThat(target(schema, "p", "B").getPrincipalAssertedSize()).isEqualTo(-1);
        assertThat(messages(schema, CHECK_DOMAIN_FOR_PROPERTY, "p")).extracting(SchemaExtractorMessage::getMessage).containsExactly(DOMAIN_TEXT);
        // s: e1 (X) -> b1 found by the pair check of the target B; t: a2 -> c1 found by the pair check of the source A
        assertThat(source(schema, "s", "A").getPrincipalAssertedSize()).isNull();
        assertThat(messages(schema, CHECK_DOMAIN_FOR_PROPERTY, "s")).extracting(SchemaExtractorMessage::getMessage).containsExactly((String) null);
        assertThat(target(schema, "t", "B").getPrincipalAssertedSize()).isNull();
        assertThat(messages(schema, CHECK_RANGE_FOR_PROPERTY, "t")).extracting(SchemaExtractorMessage::getMessage).containsExactly((String) null);
    }

    // development-plus does not run the importance index checks in the basic mode (so there the estimate of u stays)
    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.ImportantIndexesMode.class, names = {"unionBased", "basic"})
    void counterexampleOfAnImportanceIndexCheckWithdrawsTheEstimate(SchemaExtractorRequestDto.ImportantIndexesMode mode) {
        SchemaExtractorRequestDto request = request(true);
        request.setCalculateImportanceIndexes(mode);
        fail(request, List.of(CHECK_DOMAIN_FOR_PROPERTY));

        Schema schema = run("importance-counterexample-" + mode, request, LONG_FAILURE);

        assertThat(source(schema, "p", "A").getPrincipalAssertedSize()).isEqualTo(-1);
        // u: k2 (X, not A) -> o1 found by the check of X against A; the pair check of the target B has no counterexample
        assertThat(pair(schema, "u", "A", "B").getIsPrincipalSource()).isTrue();
        assertThat(source(schema, "u", "A").getPrincipalAssertedSize()).isNull();
        assertThat(messages(schema, CHECK_DOMAIN_FOR_PROPERTY, "u")).extracting(SchemaExtractorMessage::getMessage).containsExactly((String) null);
    }

    // the range checks of m fail; its literal object is known from the literal counts, or (if the counts fail) from the existence checks
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void knownLiteralObjectsPreventARangeEstimate(boolean countsWork) {
        SchemaExtractorRequestDto request = request(true);
        List<SchemaExtractorQueries> failing = new ArrayList<>(List.of(CHECK_RANGE_FOR_PROPERTY, CHECK_RANGE_FOR_PAIR_SOURCE));
        if (!countsWork) {
            failing.addAll(List.of(COUNT_PROPERTY_LITERAL_VALUES, COUNT_PROPERTY_LITERAL_VALUES_DISTINCT, FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES,
                    FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES_DISTINCT, COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE, COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE_DISTINCT));
        }
        fail(request, failing);

        Schema schema = run("literal-objects-" + (countsWork ? "counted" : "existence"), request, LONG_FAILURE);

        assertThat(target(schema, "m", "B").getPrincipalAssertedSize()).isNull();
        assertThat(pair(schema, "m", "A", "B").getTargetPrincipalAssertedSize()).isNull();
        assertThat(messages(schema, CHECK_RANGE_FOR_PROPERTY, "m")).extracting(SchemaExtractorMessage::getMessage).containsExactly((String) null);
        assertThat(messages(schema, CHECK_RANGE_FOR_PAIR_SOURCE, "m")).extracting(SchemaExtractorMessage::getMessage).containsExactly((String) null);
        // p has no literal objects
        assertThat(target(schema, "p", "B").getPrincipalAssertedSize()).isEqualTo(-1);
        assertThat(pair(schema, "p", "A", "B").getTargetPrincipalAssertedSize()).isEqualTo(-1);
        assertThat(messages(schema, CHECK_RANGE_FOR_PAIR_SOURCE, "p")).extracting(SchemaExtractorMessage::getMessage).containsExactly(RANGE_TEXT);
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request, Long failedAttemptNanos) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(failedAttemptNanos != null ? new FailureDurationProcessor(failedAttemptNanos) : new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    // the shortest failed attempt of a failed domain / range check took the given time
    private static class FailureDurationProcessor extends SparqlEndpointProcessor {
        private final long failedAttemptNanos;

        FailureDurationProcessor(long failedAttemptNanos) {
            this.failedAttemptNanos = failedAttemptNanos;
        }

        @Override
        public QueryResponse read(SchemaExtractorRequestDto request, SparqlQueryBuilder queryBuilder) {
            QueryResponse response = super.read(request, queryBuilder);
            if (response.hasErrors() && (queryBuilder.getQueryName().startsWith("CHECK_DOMAIN_") || queryBuilder.getQueryName().startsWith("CHECK_RANGE_"))) {
                response.setShortestFailedAttemptDurationNanos(failedAttemptNanos);
            }
            return response;
        }
    }

    private static void fail(SchemaExtractorRequestDto request, List<SchemaExtractorQueries> queries) {
        for (SchemaExtractorQueries query : queries) {
            String template = query.getSparqlQuery().replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"" + MARKER + query.name() + "\" != \"\") ");
            assertThat(template).as(query.name()).contains(MARKER);
            request.getQueries().put(query.name(), template);
        }
    }

    private SchemaExtractorRequestDto request(boolean estimate) {
        SchemaExtractorRequestDto request = new SchemaExtractorRequestDto("test");
        request.setEndpointUrl(endpoint.getUrl());
        request.setCalculateSubClassRelations(true);
        request.setCalculateMultipleInheritanceSuperclasses(true);
        request.setMinimalAnalyzedClassSize(1);
        request.setRequireClasses(true);
        request.setValidateClassesList(false);
        request.setValidatePropertiesList(false);
        request.setCalculatePropertyPropertyRelations(false);
        request.setCalculateSourceAndTargetPairs(true);
        request.setCalculateDomainsAndRanges(true);
        request.setEstimateDomainRange(estimate);
        request.setIncludeDistinctSubjectsAndObjects(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.propertyLevel);
        request.setComputeBlankNodeStatistics(SchemaExtractorRequestDto.BlankNodeMode.no);
        request.setCalculateImportanceIndexes(SchemaExtractorRequestDto.ImportantIndexesMode.unionBased);
        request.setCalculateClosedClassSets(false);
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.none);
        request.setCalculateDataTypes(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.none);
        request.setCalculateInstanceNamespaces(SchemaExtractorRequestDto.InstanceNamespacesMode.no);
        request.setAddIntersectionClasses(SchemaExtractorRequestDto.ShowIntersectionClassesMode.yes);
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
        Resource classX = model.createResource(NS + "X");
        Property p = model.createProperty(NS + "p");
        Property m = model.createProperty(NS + "m");
        Property s = model.createProperty(NS + "s");
        Property t = model.createProperty(NS + "t");
        Property u = model.createProperty(NS + "u");
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, classA);
        Resource a2 = model.createResource(NS + "a2").addProperty(RDF.type, classA);
        Resource a3 = model.createResource(NS + "a3").addProperty(RDF.type, classA);
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        Resource c1 = model.createResource(NS + "c1").addProperty(RDF.type, model.createResource(NS + "C"));
        Resource e1 = model.createResource(NS + "e1").addProperty(RDF.type, classX);
        Resource k1 = model.createResource(NS + "k1").addProperty(RDF.type, classA).addProperty(RDF.type, classX);
        Resource k2 = model.createResource(NS + "k2").addProperty(RDF.type, classX);
        a1.addProperty(p, b1);
        a2.addProperty(p, b2);
        a1.addProperty(m, b1);
        a2.addProperty(m, "lit");
        for (Resource subject : List.of(a1, a2, a3, e1)) {
            subject.addProperty(s, b1);
        }
        a1.addProperty(t, b1).addProperty(t, b2);
        a2.addProperty(t, c1);
        for (Resource subject : List.of(a1, a2, a3, k1)) {
            subject.addProperty(u, b1);
        }
        k2.addProperty(u, model.createResource(NS + "o1"));
        return model;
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

    private static ClassPair pair(Schema schema, String property, String localSource, String localTarget) {
        return property(schema, property).getClassPairs().stream()
                .filter(pair -> (NS + localSource).equals(pair.getSourceClass()) && (NS + localTarget).equals(pair.getTargetClass())).findFirst()
                .orElseThrow(() -> new AssertionError("class pair not found: " + property + " " + localSource + " " + localTarget));
    }

    // all domain / range asserted sizes of the test properties
    private static List<Integer> markers(Schema schema) {
        List<Integer> markers = new ArrayList<>();
        schema.getProperties().stream().filter(property -> property.getFullName().startsWith(NS)).forEach(property -> {
            property.getSourceClasses().forEach(link -> markers.add(link.getPrincipalAssertedSize()));
            property.getTargetClasses().forEach(link -> markers.add(link.getPrincipalAssertedSize()));
            property.getClassPairs().forEach(pair -> {
                markers.add(pair.getSourcePrincipalAssertedSize());
                markers.add(pair.getTargetPrincipalAssertedSize());
            });
        });
        return markers;
    }

    private static List<SchemaExtractorMessage> domainRangeMessages(Schema schema) {
        return schema.getMessages().stream().filter(message -> message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.DOMAIN_RANGE).toList();
    }

    private static List<SchemaExtractorMessage> messages(Schema schema, SchemaExtractorQueries query, String property) {
        return schema.getMessages().stream().filter(message -> query.name().equals(message.getQueryName()) && (NS + property).equals(message.getEntity())).toList();
    }

    // Writes the domain / range marks and the domain / range and importance index messages, if -Ddomainrange.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("domainrange.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).forEach(property -> {
            lines.add(property.getFullName());
            property.getSourceClasses().stream().sorted(Comparator.comparing(SchemaPropertyLinkedClassDetails::getClassFullName)).forEach(link -> lines.add("    source "
                    + link.getClassFullName() + " principal=" + link.getIsPrincipal() + "/" + link.getPrincipalAssertedSize() + " index=" + link.getImportanceIndex()));
            property.getTargetClasses().stream().sorted(Comparator.comparing(SchemaPropertyLinkedClassDetails::getClassFullName)).forEach(link -> lines.add("    target "
                    + link.getClassFullName() + " principal=" + link.getIsPrincipal() + "/" + link.getPrincipalAssertedSize() + " index=" + link.getImportanceIndex()));
            property.getClassPairs().stream().sorted(Comparator.comparing((ClassPair pair) -> pair.getSourceClass() + " " + pair.getTargetClass())).forEach(pair -> lines.add("    pair "
                    + pair.getSourceClass() + " " + pair.getTargetClass() + " principalSource=" + pair.getIsPrincipalSource() + "/" + pair.getSourcePrincipalAssertedSize()
                    + " index=" + pair.getSourceImportanceIndex() + " principalTarget=" + pair.getIsPrincipalTarget() + "/" + pair.getTargetPrincipalAssertedSize()
                    + " index=" + pair.getTargetImportanceIndex()));
        });
        schema.getMessages().stream().filter(message -> message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.DOMAIN_RANGE
                        || message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX)
                .map(message -> message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " "
                        + message.getRelatedEntity() + " " + message.getQueryName() + " " + message.getMessage()).sorted().forEach(lines::add);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
