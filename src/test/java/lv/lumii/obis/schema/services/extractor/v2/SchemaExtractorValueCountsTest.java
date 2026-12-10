package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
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
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.FunctionalityType.URL_LITERAL;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.INFO;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * URL / literal value counts of a property and of a property in a source class context against an
 * in-memory SPARQL endpoint. Data: a1 (A) -p-> b1 (B), a1 -p-> "x", a2 (A) -p-> "y", b2 (B) -p-> b1, b2 -p-> "z"; a1 -s-> b2.
 * So p has 5 triples (2 URL, 3 literal values), in the source class A 3 (1, 2), in B 2 (1, 1); s has 1 triple (1 URL value).
 * A failed value count is estimated as the total minus the other value count only if the other count is known and the full total is known;
 * otherwise the existence check query is used. If both counts fail, both existence checks are run first, and a 0 found by one of them makes the
 * other count estimable. The queries are made to fail (or only marked, to see whether they were executed) by a marker
 * in their template. With -Dvalues.dump.dir=folder every scenario writes its counts, messages and executed queries to a file, to compare two builds.
 */
class SchemaExtractorValueCountsTest {

    private static final String NS = "http://example.org/values#";
    private static final String ESTIMATE_TEXT = "Direct URL/LITERAL value count failed; the count estimated from the total and the other triple count";
    private static final List<String> CHECK_QUERIES = List.of("CHECK_PROPERTY_URL_VALUES", "CHECK_PROPERTY_LITERAL_VALUES",
            "CHECK_PROPERTY_URL_VALUES_FOR_SOURCE", "CHECK_PROPERTY_LITERAL_VALUES_FOR_SOURCE");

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
    void healthyEndpointGivesTheCountsWithoutChecks() {
        Schema schema = run("healthy", request());

        assertCounts(property(schema, "p"), 5L, 2L, 3L);
        assertCounts(property(schema, "s"), 1L, 1L, 0L);
        assertSource(schema, "p", "A", 3L, null, 1L, 2L);
        assertSource(schema, "p", "B", 2L, null, 1L, 1L);
        assertSource(schema, "s", "A", 1L, null, 1L, 0L);
        assertThat(valueMessages(schema)).isEmpty();
        assertThat(executedChecks()).isEmpty();
    }

    @Test
    void failedPropertyUrlCountIsEstimatedFromTheTripleCount() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");

        Schema schema = run("property-url", request);

        assertCounts(property(schema, "p"), 5L, 2L, 3L);
        assertCounts(property(schema, "s"), 1L, 1L, 0L);
        assertThat(valueMessages(schema)).containsExactlyInAnyOrder(
                tuple(INFO, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES", ESTIMATE_TEXT),
                tuple(INFO, URL_LITERAL, NS + "s", null, "COUNT_PROPERTY_URL_VALUES", ESTIMATE_TEXT));
        assertThat(executedChecks()).isEmpty();
    }

    @Test
    void failedPropertyLiteralCountIsEstimatedFromTheTripleCount() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");

        Schema schema = run("property-literal", request);

        assertCounts(property(schema, "p"), 5L, 2L, 3L);
        assertCounts(property(schema, "s"), 1L, 1L, 0L);
        assertThat(valueMessages(schema)).containsExactlyInAnyOrder(
                tuple(INFO, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_LITERAL_VALUES", ESTIMATE_TEXT),
                tuple(INFO, URL_LITERAL, NS + "s", null, "COUNT_PROPERTY_LITERAL_VALUES", ESTIMATE_TEXT));
        assertThat(executedChecks()).isEmpty();
    }

    @Test
    void bothFailedPropertyCountsUseTheExistenceChecks() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");

        Schema schema = run("property-both", request);

        // p: the values exist, not counted (-1, not written to the schema)
        assertCounts(property(schema, "p"), 5L, null, null);
        // s: both checks are run first; no literals (0), so the URL value count is estimated as 1 - 0
        assertCounts(property(schema, "s"), 1L, 1L, 0L);
        assertThat(valueMessages(schema)).containsExactlyInAnyOrder(
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES", null),
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_LITERAL_VALUES", null),
                tuple(INFO, URL_LITERAL, NS + "s", null, "COUNT_PROPERTY_URL_VALUES", ESTIMATE_TEXT),
                tuple(NOTE, URL_LITERAL, NS + "s", null, "COUNT_PROPERTY_LITERAL_VALUES", null));
        assertThat(executedChecks()).containsOnly("CHECK_PROPERTY_URL_VALUES", "CHECK_PROPERTY_LITERAL_VALUES");
    }

    @Test
    void failedPropertyCountWithoutTheTripleCountUsesTheExistenceCheck() {
        SchemaExtractorRequestDto request = request();
        fail(request, "FIND_PROPERTIES_WITH_TRIPLE_COUNT");
        fail(request, "FIND_TRIPLE_COUNT_FOR_PROPERTY");
        fail(request, "COUNT_PROPERTY_URL_VALUES");

        Schema schema = run("property-no-total", request);

        assertCounts(property(schema, "p"), null, null, 3L);
        assertThat(valueMessages(schema)).filteredOn(message -> message.toList().contains(NS + "p")).containsExactly(
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES", null));
        assertThat(executedChecks()).containsOnly("CHECK_PROPERTY_URL_VALUES");
    }

    @Test
    void otherCountAboveTheTotalGivesNoEstimate() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        // an inconsistent answer: 9 literal values of p, more than its 5 triples
        endpoint.respondWhen(query -> query.contains("COUNT") && query.contains("WHERE {?x " + iri("p") + " ?y. FILTER(isLiteral(?y))"),
                "{ \"head\": { \"vars\": [ \"instances\" ] }, \"results\": { \"bindings\": [ "
                        + "{ \"instances\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"9\" } } ] } }");

        Schema schema = run("property-above-total", request);

        assertCounts(property(schema, "p"), 5L, null, 9L);
        assertThat(valueMessages(schema)).filteredOn(message -> message.toList().contains(NS + "p")).containsExactly(
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES", null));
        assertThat(executedChecks()).containsOnly("CHECK_PROPERTY_URL_VALUES");
    }

    @Test
    void failedPropertyCountWithFailedExistenceCheckIsUnknown() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        fail(request, "CHECK_PROPERTY_LITERAL_VALUES");

        Schema schema = run("property-both-check", request);

        assertCounts(property(schema, "p"), 5L, null, null);
        assertThat(valueMessages(schema)).filteredOn(message -> message.toList().contains(NS + "p")).containsExactlyInAnyOrder(
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES", null),
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_LITERAL_VALUES", null),
                tuple(NOTE, URL_LITERAL, NS + "p", null, "CHECK_PROPERTY_LITERAL_VALUES", "Existence of literal objects for a property has not been established by a direct query"));
    }

    @Test
    void failedSourceUrlCountIsEstimatedFromTheSourceTripleCount() {
        SchemaExtractorRequestDto request = request();
        fail(request, "FIND_PROPERTY_URL_VALUES_FOR_SOURCES");
        fail(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");

        Schema schema = run("source-url", request);

        assertSource(schema, "p", "A", 3L, null, 1L, 2L);
        assertSource(schema, "p", "B", 2L, null, 1L, 1L);
        assertSource(schema, "s", "A", 1L, null, 1L, 0L);
        assertThat(valueMessages(schema)).filteredOn(message -> message.toList().contains("COUNT_PROPERTY_URL_VALUES_FOR_SOURCE")).containsExactlyInAnyOrder(
                tuple(INFO, URL_LITERAL, NS + "p", NS + "A", "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE", ESTIMATE_TEXT),
                tuple(INFO, URL_LITERAL, NS + "p", NS + "B", "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE", ESTIMATE_TEXT),
                tuple(INFO, URL_LITERAL, NS + "s", NS + "A", "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE", ESTIMATE_TEXT));
        assertThat(executedChecks()).isEmpty();
    }

    @Test
    void failedSourceLiteralCountIsEstimatedFromTheSourceTripleCount() {
        SchemaExtractorRequestDto request = request();
        fail(request, "FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE");

        Schema schema = run("source-literal", request);

        assertSource(schema, "p", "A", 3L, null, 1L, 2L);
        assertSource(schema, "p", "B", 2L, null, 1L, 1L);
        // s has no literals: 0 from the property level, no query
        assertSource(schema, "s", "A", 1L, null, 1L, 0L);
        assertThat(valueMessages(schema)).filteredOn(message -> message.toList().contains("COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE")).containsExactlyInAnyOrder(
                tuple(INFO, URL_LITERAL, NS + "p", NS + "A", "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE", ESTIMATE_TEXT),
                tuple(INFO, URL_LITERAL, NS + "p", NS + "B", "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE", ESTIMATE_TEXT));
        assertThat(executedChecks()).isEmpty();
    }

    @Test
    void bothFailedSourceCountsUseTheExistenceChecks() {
        SchemaExtractorRequestDto request = request();
        fail(request, "FIND_PROPERTY_URL_VALUES_FOR_SOURCES");
        fail(request, "FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES");
        fail(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE");

        Schema schema = run("source-both", request);

        // the existing values are not counted on the source class level
        assertSource(schema, "p", "A", 3L, null, null, null);
        assertSource(schema, "p", "B", 2L, null, null, null);
        assertThat(valueMessages(schema)).filteredOn(message -> message.toList().contains(NS + "p") && message.toList().contains(NS + "A")).containsExactlyInAnyOrder(
                tuple(NOTE, URL_LITERAL, NS + "p", NS + "A", "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE", null),
                tuple(INFO, URL_LITERAL, NS + "p", NS + "A", "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE", null));
        assertThat(executedChecks()).containsOnly("CHECK_PROPERTY_URL_VALUES_FOR_SOURCE", "CHECK_PROPERTY_LITERAL_VALUES_FOR_SOURCE");
    }

    @Test
    void failedSourceExistenceChecksNameTheSourceClass() {
        SchemaExtractorRequestDto request = request();
        fail(request, "FIND_PROPERTY_URL_VALUES_FOR_SOURCES");
        fail(request, "FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES");
        fail(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE");
        fail(request, "CHECK_PROPERTY_URL_VALUES_FOR_SOURCE");
        fail(request, "CHECK_PROPERTY_LITERAL_VALUES_FOR_SOURCE");

        Schema schema = run("source-both-check", request);

        assertThat(valueMessages(schema)).filteredOn(message -> CHECK_QUERIES.contains(message.toList().get(4))).containsExactlyInAnyOrder(
                tuple(NOTE, URL_LITERAL, NS + "p", NS + "A", "CHECK_PROPERTY_URL_VALUES_FOR_SOURCE", null),
                tuple(NOTE, URL_LITERAL, NS + "p", NS + "A", "CHECK_PROPERTY_LITERAL_VALUES_FOR_SOURCE", null),
                tuple(NOTE, URL_LITERAL, NS + "p", NS + "B", "CHECK_PROPERTY_URL_VALUES_FOR_SOURCE", null),
                tuple(NOTE, URL_LITERAL, NS + "p", NS + "B", "CHECK_PROPERTY_LITERAL_VALUES_FOR_SOURCE", null));
        // s has no literals (0 from the property level): its URL value count in A is estimated, no check
        assertSource(schema, "s", "A", 1L, null, 1L, 0L);
    }

    @Test
    void partialSourceTripleCountIsNotUsedInTheEstimate() {
        SchemaExtractorRequestDto request = request();
        // the source classes of p: the property based query fails, the class based query of A fails, so do the instance queries of a2
        endpoint.failWhen(query -> query.contains("?class") && (query.contains(iri("p")) || isInstanceQuery(query)));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("A")) && !isInstanceQuery(query));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && isInstanceQuery(query) && query.contains(iri("a2")));
        fail(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");

        Schema schema = run("source-partial", request);

        // A: the count 2 from a1, the base 1 (a1 is the only successfully checked instance): no estimate, the existence check
        assertSource(schema, "p", "A", 2L, 1L, null, 2L);
        // the base counts the checked instances of the class A, not the subjects of p
        assertThat(source(schema, "p", "A").getCountBaseSampleByProperty()).isNull();
        // B: the full source triple count 2: estimated 2 - 1
        assertSource(schema, "p", "B", 2L, null, 1L, 1L);
        assertThat(valueMessages(schema)).filteredOn(message -> message.toList().contains("COUNT_PROPERTY_URL_VALUES_FOR_SOURCE")).containsExactlyInAnyOrder(
                tuple(NOTE, URL_LITERAL, NS + "p", NS + "A", "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE", null),
                tuple(INFO, URL_LITERAL, NS + "p", NS + "B", "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE", ESTIMATE_TEXT));
        assertThat(executedChecks()).containsOnly("CHECK_PROPERTY_URL_VALUES_FOR_SOURCE");
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.FineTuneTripleCountsMode.class, names = {"None", "CPRels"})
    void partialCountOfASmallPropertyHasTheCheckedInstancesAsBase(SchemaExtractorRequestDto.FineTuneTripleCountsMode fineTune) {
        SchemaExtractorRequestDto request = request();
        request.setFineTuneTripleCounts(fineTune);
        // the source classes of p: the property based query, the class based queries of A and all instance queries with a2 fail
        endpoint.failWhen(query -> query.contains(iri("p")) && query.contains("?class") && !isInstanceQuery(query));
        endpoint.failWhen(query -> isInstanceQuery(query) && query.contains(iri("a2")));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("A")));

        Schema schema = run("small-property-partial-" + fineTune, request);

        // the subjects a1, a2, b2 of p, a1 and b2 checked: the count 2 (from a1) with the base 2, a sample of the property subjects;
        // CPRels recounts it (3), the recount has no base and so no sample mark
        if (fineTune == SchemaExtractorRequestDto.FineTuneTripleCountsMode.None) {
            assertThat(source(schema, "p", "A")).extracting(SchemaPropertyLinkedClassDetails::getTripleCount, SchemaPropertyLinkedClassDetails::getTripleCountBase,
                    SchemaPropertyLinkedClassDetails::getCountBaseSampleByProperty).containsExactly(2L, 2L, Boolean.TRUE);
        } else {
            assertThat(source(schema, "p", "A")).extracting(SchemaPropertyLinkedClassDetails::getTripleCount, SchemaPropertyLinkedClassDetails::getTripleCountBase,
                    SchemaPropertyLinkedClassDetails::getCountBaseSampleByProperty).containsExactly(3L, null, null);
        }
        // B: complete, no base
        assertThat(source(schema, "p", "B")).extracting(SchemaPropertyLinkedClassDetails::getTripleCount, SchemaPropertyLinkedClassDetails::getTripleCountBase,
                SchemaPropertyLinkedClassDetails::getCountBaseSampleByProperty).containsExactly(2L, null, null);
    }

    @Test
    void distinctTripleCountCountsDistinctTriples() {
        SchemaExtractorRequestDto request = request();
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.yes);

        Schema schema = run("distinct", request);

        // not 3 (the distinct subject and property pairs of p)
        assertCounts(property(schema, "p"), 5L, 2L, 3L);
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains("SELECT DISTINCT ?x ?property ?y WHERE"));
        assertThat(valueMessages(schema)).isEmpty();
    }

    // the query fails: a marker in its template
    private void fail(SchemaExtractorRequestDto request, String queryName) {
        mark(request, queryName);
        endpoint.failWhen(query -> query.contains(marker(queryName)));
    }

    // a marker (an always true filter) in the template, to see whether the query was executed
    private static void mark(SchemaExtractorRequestDto request, String queryName) {
        String template = request.getQueries().getOrDefault(queryName, SchemaExtractorQueries.valueOf(queryName).getSparqlQuery());
        if (!template.contains(marker(queryName))) {
            request.getQueries().put(queryName, template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"" + marker(queryName) + "\" != \"\") "));
        }
    }

    private static String marker(String queryName) {
        return "MARK_" + queryName + "_END";
    }

    private List<String> executedChecks() {
        List<String> checks = new ArrayList<>();
        for (String check : CHECK_QUERIES) {
            if (endpoint.getExecutedQueries().stream().anyMatch(query -> query.contains(marker(check)))) {
                checks.add(check);
            }
        }
        return checks;
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        for (String check : CHECK_QUERIES) {
            mark(request, check);
        }
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    private SchemaExtractorRequestDto request() {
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
        request.setIncludeDistinctSubjectsAndObjects(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.no);
        request.setComputeBlankNodeStatistics(SchemaExtractorRequestDto.BlankNodeMode.no);
        request.setCalculateImportanceIndexes(SchemaExtractorRequestDto.ImportantIndexesMode.no);
        request.setCalculateClosedClassSets(false);
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.none);
        request.setCalculateDataTypes(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.none);
        request.setCalculateInstanceNamespaces(SchemaExtractorRequestDto.InstanceNamespacesMode.no);
        request.setAddIntersectionClasses(SchemaExtractorRequestDto.ShowIntersectionClassesMode.no);
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.no);
        request.setCalculateDistinctTriples(false);
        request.setCrossCheckTargetClassesOnNonLiteralPropertyObjectCheckFailure(false);
        request.setFineTuneTripleCounts(SchemaExtractorRequestDto.FineTuneTripleCountsMode.None);
        request.setDelayOnFailure(0L);
        request.setWaitingTimeForEndpoint(1L);
        request.setEnableLogging(false);
        request.setLogNoClassesForProperty(SchemaExtractorRequestDto.NoClassesLoggingOptions.no);
        return request;
    }

    private static Model buildData() {
        Model model = ModelFactory.createDefaultModel();
        Property p = model.createProperty(NS + "p");
        Property s = model.createProperty(NS + "s");
        Resource classA = model.createResource(NS + "A");
        Resource classB = model.createResource(NS + "B");
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(p, "x").addProperty(s, b2);
        model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(p, "y");
        b2.addProperty(p, b1).addProperty(p, "z");
        return model;
    }

    // an instance check query: a batch with a VALUES ?x clause, or a single instance query - the only grouped
    // query without ?x
    private static boolean isInstanceQuery(String query) {
        return query.contains("VALUES ?x") || ((query.contains("?class") || query.contains("GROUP BY ?property")) && !query.contains("?x"));
    }

    private static String iri(String localName) {
        return "<" + NS + localName + ">";
    }

    private static void assertCounts(SchemaProperty property, Long tripleCount, Long objectTripleCount, Long dataTripleCount) {
        assertThat(property).extracting(SchemaProperty::getTripleCount, SchemaProperty::getObjectTripleCount, SchemaProperty::getDataTripleCount)
                .as(property.getFullName()).containsExactly(tripleCount, objectTripleCount, dataTripleCount);
    }

    private static void assertSource(Schema schema, String property, String localClassName, Long tripleCount, Long tripleCountBase,
                                     Long objectTripleCount, Long dataTripleCount) {
        assertThat(source(schema, property, localClassName))
                .extracting(SchemaPropertyLinkedClassDetails::getTripleCount, SchemaPropertyLinkedClassDetails::getTripleCountBase,
                        SchemaPropertyLinkedClassDetails::getObjectTripleCount, SchemaPropertyLinkedClassDetails::getDataTripleCount)
                .as(property + " " + localClassName).containsExactly(tripleCount, tripleCountBase, objectTripleCount, dataTripleCount);
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    private static SchemaPropertyLinkedClassDetails source(Schema schema, String property, String localClassName) {
        return property(schema, property).getSourceClasses().stream().filter(link -> (NS + localClassName).equals(link.getClassFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("source class not found: " + property + " " + localClassName));
    }

    // the messages of the value count and existence check queries
    private static List<org.assertj.core.groups.Tuple> valueMessages(Schema schema) {
        List<org.assertj.core.groups.Tuple> messages = new ArrayList<>();
        for (SchemaExtractorMessage message : schema.getMessages()) {
            String name = message.getQueryName();
            if (name != null && message.getEntity() != null && message.getEntity().startsWith(NS) && (name.startsWith("COUNT_PROPERTY_URL_VALUES") || name.startsWith("COUNT_PROPERTY_LITERAL_VALUES") || CHECK_QUERIES.contains(name))) {
                messages.add(tuple(message.getMessageLevel(), message.getFunctionalityType(), message.getEntity(), message.getRelatedEntity(),
                        message.getQueryName(), message.getMessage()));
            }
        }
        return messages;
    }

    // Writes the counts, the messages and the executed queries, if -Dvalues.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("values.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).forEach(property -> {
            lines.add(property.getFullName() + " " + property.getTripleCount() + " url=" + property.getObjectTripleCount() + " literal=" + property.getDataTripleCount());
            property.getSourceClasses().stream().sorted(Comparator.comparing(SchemaPropertyLinkedClassDetails::getClassFullName)).forEach(link -> lines.add("    source "
                    + link.getClassFullName() + " " + link.getTripleCount() + "/" + link.getTripleCountBase() + (link.getCountBaseSampleByProperty() != null ? " byProperty" : "") + " url=" + link.getObjectTripleCount()
                    + " literal=" + link.getDataTripleCount()));
        });
        schema.getMessages().stream().map(message -> message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " "
                + message.getRelatedEntity() + " " + message.getQueryName() + " " + message.getMessage()).sorted().forEach(lines::add);
        endpoint.getExecutedQueries().stream().distinct().sorted().forEach(query -> lines.add("query " + query.replaceAll("\\s+", " ")));
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
