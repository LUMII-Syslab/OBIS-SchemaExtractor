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

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.FunctionalityType.URL_LITERAL;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The URL value share (objectTripleRatio) from a sample of the property values, if a URL or literal value count is not known, 
 * and its use in the target class and cardinality gates,
 * against an in-memory SPARQL endpoint. Data: a1 (A) -p-> b1 (B), a1 -p-> "x", a2 (A) -p-> "y", b2 (B) -p-> b1, b2 -p-> "z"; a1 -t-> "u"; a1 -w-> b2.
 * So p has 5 values (2 URL), in the source class A 3 (1 URL), in B 2 (1 URL); t has only a literal value, w only a URL value.
 * The sample limits are tried from 1000000 down to 1000; if all fail, the values of the smallest sample are read and counted.
 * With -Dsample.dump.dir=folder every scenario writes its counts, ratios, target classes, messages and executed queries to a file, to compare two builds.
 */
class SchemaExtractorValueSampleTest {

    private static final String NS = "http://example.org/sample#";
    private static final String SAMPLE_QUERY_TEXT = "AS ?sampleSize";
    private static final Pattern SAMPLE_LIMIT = Pattern.compile("LIMIT (\\d+) \\} \\}");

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
    void knownCountsNeedNoSample() {
        SchemaExtractorRequestDto request = request();
        mark(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");
        mark(request, "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE");

        Schema schema = run("healthy", request);

        assertThat(property(schema, "p").getObjectTripleRatio()).isNull();
        assertThat(source(schema, "p", "A").getObjectTripleRatio()).isNull();
        assertThat(sampleQueries()).isEmpty();
        assertThat(rowQueries()).isEmpty();
        // the grouped source class answers have all the counts (a missing class has the property level 0): no reads for single source classes
        assertThat(executed("COUNT_PROPERTY_URL_VALUES_FOR_SOURCE")).isEmpty();
        assertThat(executed("COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE")).isEmpty();
    }

    @Test
    void propertyWithoutCountsGetsTheRatioFromTheLargestSample() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");

        Schema schema = run("property-sample", request);

        // p: both values exist (-1, not written), the sample of 5 values has 2 URL values
        assertCounts(property(schema, "p"), 5L, null, null);
        assertRatio(property(schema, "p").getObjectTripleRatio(), "0.40");
        // t and w: one check finds no values (0), so the other count is estimated: no sample
        assertCounts(property(schema, "t"), 1L, 0L, 1L);
        assertCounts(property(schema, "w"), 1L, 1L, 0L);
        assertThat(property(schema, "t").getObjectTripleRatio()).isNull();
        assertThat(property(schema, "w").getObjectTripleRatio()).isNull();
        assertThat(sampleQueries()).containsExactly("p 1000000");
        assertThat(rowQueries()).isEmpty();
        assertThat(sampleMessages(schema)).isEmpty();
    }

    @Test
    void failedSampleIsRepeatedWithTheNextLimit() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        endpoint.failWhen(query -> query.contains(SAMPLE_QUERY_TEXT) && (query.contains("LIMIT 1000000 }") || query.contains("LIMIT 100000 }")));

        Schema schema = run("sample-ladder", request);

        assertRatio(property(schema, "p").getObjectTripleRatio(), "0.40");
        assertThat(sampleQueries()).containsExactly("p 1000000", "p 100000", "p 10000");
        assertThat(rowQueries()).isEmpty();
        // a failure is reported only at the smallest limit
        assertThat(sampleMessages(schema)).isEmpty();
    }

    @Test
    void failedSamplesAreReplacedByTheValuesOfTheSmallestSample() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        endpoint.failWhen(query -> query.contains(SAMPLE_QUERY_TEXT));

        Schema schema = run("sample-rows", request);

        assertRatio(property(schema, "p").getObjectTripleRatio(), "0.40");
        assertThat(sampleQueries()).containsExactly("p 1000000", "p 100000", "p 10000", "p 1000");
        assertThat(rowQueries()).containsExactly("p 1000");
        assertThat(sampleMessages(schema)).containsExactly(
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES_LIMITS"));
    }

    @Test
    void failedValueReadingLeavesTheRatioUnknown() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        endpoint.failWhen(query -> query.contains(SAMPLE_QUERY_TEXT));
        endpoint.failWhen(query -> query.startsWith("SELECT ?x ?y WHERE"));

        Schema schema = run("sample-rows-failed", request);

        assertThat(property(schema, "p").getObjectTripleRatio()).isNull();
        assertThat(rowQueries()).containsExactly("p 1000");
        // the failed value reading is not reported
        assertThat(sampleMessages(schema)).containsExactly(
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES_LIMITS"));
    }

    @Test
    void inconsistentSampleIsNotUsed() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        // more URL values than values in the sample
        endpoint.respondWhen(query -> query.contains(SAMPLE_QUERY_TEXT), sampleResponse(3, 5));

        Schema schema = run("sample-inconsistent", request);

        assertRatio(property(schema, "p").getObjectTripleRatio(), "0.40");
        assertThat(sampleQueries()).containsExactly("p 1000000", "p 100000", "p 10000", "p 1000");
        assertThat(rowQueries()).containsExactly("p 1000");
        assertThat(sampleMessages(schema)).containsExactly(
                tuple(NOTE, URL_LITERAL, NS + "p", null, "COUNT_PROPERTY_URL_VALUES_LIMITS"));
    }

    @Test
    void emptySampleGivesNoRatio() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        endpoint.respondWhen(query -> query.contains(SAMPLE_QUERY_TEXT), sampleResponse(0, 0));

        Schema schema = run("sample-empty", request);

        assertThat(property(schema, "p").getObjectTripleRatio()).isNull();
        assertThat(sampleQueries()).containsExactly("p 1000000");
        assertThat(rowQueries()).isEmpty();
        assertThat(sampleMessages(schema)).isEmpty();
    }

    @Test
    void ratioIsRoundedHalfUpToTwoDecimals() {
        SchemaExtractorRequestDto request = request();
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        // 1 of 8 = 0.125: 0.13 (half up), not 0.12 (half even)
        endpoint.respondWhen(query -> query.contains(SAMPLE_QUERY_TEXT), sampleResponse(8, 1));

        Schema schema = run("sample-rounding", request);

        assertThat(property(schema, "p").getObjectTripleRatio()).isEqualTo(new BigDecimal("0.13"));
    }

    @Test
    void sourceClassesWithoutCountsGetTheRatioFromTheSample() {
        SchemaExtractorRequestDto request = request();
        fail(request, "FIND_PROPERTY_URL_VALUES_FOR_SOURCES");
        fail(request, "FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES");
        fail(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE");

        Schema schema = run("source-sample", request);

        // the existence checks find both kinds of values: not counted on the source class level
        assertSource(schema, "p", "A", 3L, null, null, null);
        assertRatio(source(schema, "p", "A").getObjectTripleRatio(), "0.33");
        assertRatio(source(schema, "p", "B").getObjectTripleRatio(), "0.50");
        // t and w: the other kind has the property level 0, the failed count is estimated from the source triple count
        assertSource(schema, "t", "A", 1L, null, 0L, 1L);
        assertSource(schema, "w", "A", 1L, null, 1L, 0L);
        assertThat(source(schema, "t", "A").getObjectTripleRatio()).isNull();
        assertThat(sampleQueries()).containsExactlyInAnyOrder("p A 1000000", "p B 1000000");
        assertThat(property(schema, "p").getObjectTripleRatio()).isNull();
    }

    @Test
    void knownZeroInASourceClassNeedsNoSample() {
        SchemaExtractorRequestDto request = request();
        // the source classes of t and w: the property based query fails, the class based query of A fails, so do the instance queries of a2;
        // A gets a partial count (the base 1), so a failed count is not estimated
        endpoint.failWhen(query -> (query.contains(iri("t")) || query.contains(iri("w"))) && query.contains("?class"));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("A")) && !isInstanceQuery(query));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && isInstanceQuery(query) && query.contains(iri("a2")));
        fail(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE");

        Schema schema = run("source-known-zero", request);

        // t in A: no URL values (the property level 0), the literal count failed; w in A: no literals, the URL count failed
        assertSource(schema, "t", "A", 1L, 1L, 0L, null);
        assertSource(schema, "w", "A", 1L, 1L, null, 0L);
        // development-plus 9f407dc: the known 0 settles the kind of the values, no sample
        assertThat(sampleQueries()).noneMatch(query -> query.startsWith("t ") || query.startsWith("w "));
        assertThat(source(schema, "t", "A").getObjectTripleRatio()).isNull();
        assertThat(source(schema, "w", "A").getObjectTripleRatio()).isNull();
    }

    @Test
    void sourceClassMissingFromTheGroupedAnswerIsReadAlone() {
        SchemaExtractorRequestDto request = request();
        mark(request, "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE");
        mark(request, "COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE");
        // the grouped URL value count of p answers only for B
        endpoint.respondWhen(query -> query.contains(iri("p")) && query.contains("GROUP BY ?class") && query.contains("FILTER(!isLiteral(?y))") && !isInstanceQuery(query),
                "{ \"head\": { \"vars\": [ \"class\", \"instances\" ] }, \"results\": { \"bindings\": [ "
                        + "{ \"class\": { \"type\": \"uri\", \"value\": \"" + NS + "B\" }, "
                        + "\"instances\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"1\" } } ] } }");

        Schema schema = run("source-missing-class", request);

        assertSource(schema, "p", "A", 3L, null, 1L, 2L);
        assertSource(schema, "p", "B", 2L, null, 1L, 1L);
        assertThat(executed("COUNT_PROPERTY_URL_VALUES_FOR_SOURCE")).singleElement()
                .satisfies(query -> assertThat(query).contains(iri("p")).contains(iri("A")));
        assertThat(executed("COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE")).isEmpty();
        assertThat(sampleQueries()).isEmpty();
    }

    @Test
    void sampledUrlValuesOpenTheTargetClassesAndTheInverseCardinality() {
        SchemaExtractorRequestDto request = request();
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.propertyLevelOnly);
        failAllPropertyCounts(request);
        mark(request, "FIND_INVERSE_PROPERTY_MAX_CARDINALITY");

        Schema schema = run("gates-sampled-urls", request);

        // no counts at all, the sample decides (the request does not ask for target classes on a failed check)
        assertCounts(property(schema, "p"), 5L, null, null);
        assertRatio(property(schema, "p").getObjectTripleRatio(), "0.40");
        assertRatio(property(schema, "t").getObjectTripleRatio(), "0.00");
        assertRatio(property(schema, "w").getObjectTripleRatio(), "1.00");
        assertThat(targetClasses(schema, "p")).containsExactly(NS + "B");
        assertThat(targetClasses(schema, "w")).containsExactly(NS + "B");
        assertThat(targetClasses(schema, "t")).isEmpty();
        assertThat(executed("FIND_INVERSE_PROPERTY_MAX_CARDINALITY")).filteredOn(query -> query.contains(NS)).hasSize(2)
                .anySatisfy(query -> assertThat(query).contains(iri("p")))
                .anySatisfy(query -> assertThat(query).contains(iri("w")));
    }

    @Test
    void sampleWithoutUrlValuesClosesTheTargetClasses() {
        SchemaExtractorRequestDto request = request();
        request.setCrossCheckTargetClassesOnNonLiteralPropertyObjectCheckFailure(true);
        failAllPropertyCounts(request);
        // a sample of p without URL values
        endpoint.respondWhen(query -> query.contains(SAMPLE_QUERY_TEXT) && query.contains(iri("p")), sampleResponse(5, 0));

        Schema schema = run("gates-sampled-literals", request);

        assertRatio(property(schema, "p").getObjectTripleRatio(), "0.00");
        // the sample overrides the request setting for a failed check
        assertThat(targetClasses(schema, "p")).isEmpty();
        assertThat(targetClasses(schema, "w")).containsExactly(NS + "B");
    }

    private void failAllPropertyCounts(SchemaExtractorRequestDto request) {
        fail(request, "COUNT_PROPERTY_URL_VALUES");
        fail(request, "COUNT_PROPERTY_LITERAL_VALUES");
        fail(request, "CHECK_PROPERTY_URL_VALUES");
        fail(request, "CHECK_PROPERTY_LITERAL_VALUES");
    }

    private static String sampleResponse(long sampleSize, long instances) {
        return "{ \"head\": { \"vars\": [ \"sampleSize\", \"instances\" ] }, \"results\": { \"bindings\": [ "
                + "{ \"sampleSize\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"" + sampleSize + "\" }, "
                + "\"instances\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"" + instances + "\" } } ] } }";
    }

    // the sample queries in the execution order (a failed query is repeated once by the endpoint processor: counted once): the property (and the source class) local names and the limit
    private List<String> sampleQueries() {
        List<String> queries = new ArrayList<>();
        for (String query : endpoint.getExecutedQueries()) {
            if (query.contains(SAMPLE_QUERY_TEXT)) {
                Matcher limit = SAMPLE_LIMIT.matcher(query);
                String sample = subject(query) + " " + (limit.find() ? limit.group(1) : "?");
                if (!queries.contains(sample)) {
                    queries.add(sample);
                }
            }
        }
        return queries;
    }

    // the queries reading the values of the smallest sample (a repeated query counted once)
    private List<String> rowQueries() {
        List<String> queries = new ArrayList<>();
        for (String query : endpoint.getExecutedQueries()) {
            if (query.startsWith("SELECT ?x ?y WHERE")) {
                String rows = subject(query) + " " + query.substring(query.lastIndexOf("LIMIT ") + "LIMIT ".length()).trim();
                if (!queries.contains(rows)) {
                    queries.add(rows);
                }
            }
        }
        return queries;
    }

    private static String subject(String query) {
        StringBuilder names = new StringBuilder();
        for (String name : List.of("p", "t", "w")) {
            if (query.contains(iri(name))) {
                names.append(name);
            }
        }
        for (String name : List.of("A", "B")) {
            if (query.contains(iri(name))) {
                names.append(" ").append(name);
            }
        }
        return names.toString();
    }

    private List<String> executed(String queryName) {
        return endpoint.getExecutedQueries().stream().filter(query -> query.contains(marker(queryName))).toList();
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

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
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
        Property t = model.createProperty(NS + "t");
        Property w = model.createProperty(NS + "w");
        Resource classA = model.createResource(NS + "A");
        Resource classB = model.createResource(NS + "B");
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(p, "x").addProperty(t, "u").addProperty(w, b2);
        model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(p, "y");
        b2.addProperty(p, b1).addProperty(p, "z");
        return model;
    }

    // an instance check query: a batch with a VALUES ?x clause, or a single instance query (development-plus d6766a2) - the only grouped
    // query without ?x
    private static boolean isInstanceQuery(String query) {
        return query.contains("VALUES ?x") || ((query.contains("GROUP BY ?class") || query.contains("GROUP BY ?property")) && !query.contains("?x"));
    }

    private static String iri(String localName) {
        return "<" + NS + localName + ">";
    }

    private static void assertRatio(BigDecimal ratio, String expected) {
        assertThat(ratio).isEqualTo(new BigDecimal(expected));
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

    private static List<String> targetClasses(Schema schema, String property) {
        return property(schema, property).getTargetClasses().stream().map(SchemaPropertyLinkedClassDetails::getClassFullName).toList();
    }

    // the messages of the sample queries
    private static List<org.assertj.core.groups.Tuple> sampleMessages(Schema schema) {
        List<org.assertj.core.groups.Tuple> messages = new ArrayList<>();
        for (SchemaExtractorMessage message : schema.getMessages()) {
            String name = message.getQueryName();
            if (name != null && (name.endsWith("_LIMITS") && name.startsWith("COUNT_PROPERTY_URL_VALUES") || name.startsWith("FIND_PROPERTY_VALUE_TRIPLES"))) {
                messages.add(tuple(message.getMessageLevel(), message.getFunctionalityType(), message.getEntity(), message.getRelatedEntity(), message.getQueryName()));
            }
        }
        return messages;
    }

    // Writes the counts, the ratios, the target classes, the messages and the executed queries, if -Dsample.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("sample.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).forEach(property -> {
            lines.add(property.getFullName() + " " + property.getTripleCount() + " url=" + property.getObjectTripleCount() + " literal=" + property.getDataTripleCount()
                    + " ratio=" + property.getObjectTripleRatio() + " maxInverse=" + property.getMaxInverseCardinality());
            property.getSourceClasses().stream().sorted(Comparator.comparing(SchemaPropertyLinkedClassDetails::getClassFullName)).forEach(link -> lines.add("    source "
                    + link.getClassFullName() + " " + link.getTripleCount() + "/" + link.getTripleCountBase() + " url=" + link.getObjectTripleCount()
                    + " literal=" + link.getDataTripleCount() + " ratio=" + link.getObjectTripleRatio()));
            property.getTargetClasses().stream().sorted(Comparator.comparing(SchemaPropertyLinkedClassDetails::getClassFullName)).forEach(link -> lines.add("    target "
                    + link.getClassFullName() + " " + link.getTripleCount()));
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
