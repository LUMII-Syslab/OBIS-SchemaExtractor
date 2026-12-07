package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaClass;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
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
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The counts of the property discovery from classes (the class based check query with counts, without VALUES, used when the property list
 * queries fail) are reused by the class based check of the same scope (the full class or the same LIMIT) instead of its query, against an
 * in-memory SPARQL endpoint. Data: A (a1, a2), C (c1), Big (1500 instances); a1 -out-> "x", c1 -out-> "z", every Big instance -big-> "v";
 * u1 (no class) -in-> a1. The property based source class checks fail (except where noted), so the class based checks are needed.
 * With -Ddiscovery.dump.dir=folder every scenario writes its source classes, class marks and executed class queries to a file.
 */
class SchemaExtractorPropertyDiscoveryCountsTest {

    private static final String NS = "http://example.org/dcount#";
    private static final String MARKER = "FAIL_";
    private static final int BIG_CLASS_SIZE = 1500;
    private static final Pattern LIMIT = Pattern.compile("LIMIT\\s+(\\d+)");
    private static final Pattern PROPERTY_SOURCE_QUERY = Pattern.compile("(\\?x|<[^>]+>) <" + Pattern.quote(RDF.type.getURI()) + "> \\?class");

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

    // the class based checks of the full classes: with the discovery (listFails) its counts are used, otherwise the queries with VALUES run;
    // the source classes are the same
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fullClassCountsAnswerTheClassBasedCheck(boolean listFails) {
        SchemaExtractorRequestDto request = request();
        if (listFails) {
            failListQueries(request);
        }
        endpoint.failWhen(SchemaExtractorPropertyDiscoveryCountsTest::isPropertySourceQuery);

        Schema schema = run("full-" + (listFails ? "discovery" : "class-queries"), request);

        assertThat(sources(schema, "out")).containsExactlyInAnyOrder(tuple(NS + "A", 1L, null), tuple(NS + "C", 1L, null));
        assertThat(sources(schema, "big")).containsExactly(tuple(NS + "Big", (long) BIG_CLASS_SIZE, null));
        assertThat(sources(schema, "in")).isEmpty();
        assertThat(property(schema, "out").getSourceClassesOK()).isEqualTo(7);
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
        if (listFails) {
            assertThat(outgoingCountQueries(NS + "A")).containsExactly("-");
        } else {
            assertThat(outgoingCountQueries(NS + "A")).containsExactly("VALUES -");
        }
    }

    // the outgoing class queries of Big fail for the full class and above LIMIT 1000: the class based check with LIMIT 1000 uses the discovery counts
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void limitCountsAnswerTheClassBasedCheckWithTheSameLimit(boolean listFails) {
        SchemaExtractorRequestDto request = request();
        if (listFails) {
            failListQueries(request);
        }
        endpoint.failWhen(SchemaExtractorPropertyDiscoveryCountsTest::isPropertySourceQuery);
        endpoint.failWhen(query -> isOutgoingClassQuery(query, NS + "Big") && (limit(query) == null || Long.parseLong(limit(query)) > 1000));

        Schema schema = run("limit-" + (listFails ? "discovery" : "class-queries"), request);

        assertThat(sources(schema, "big")).containsExactly(tuple(NS + "Big", 1000L, 1000L));
        assertThat(clazz(schema, "Big").getOutgoingLimit()).isEqualTo(1000L);
        if (listFails) {
            assertThat(outgoingCountQueries(NS + "Big")).containsExactly("-", "1000000", "100000", "10000", "3000", "1000", "VALUES -");
        } else {
            // the full class query with VALUES fails fast twice and is read once more without VALUES (it fails too)
            assertThat(outgoingCountQueries(NS + "Big")).containsExactly("VALUES -", "-", "VALUES 1000");
        }
    }

    // "out" has its source classes from the check without counts (A, C), so it is complete and only its counts are missing; the discovery
    // answer of Big also names "out": this does not give "out" the source class Big
    @Test
    void discoveryCountsDoNotAddAClassToACompleteProperty() {
        SchemaExtractorRequestDto request = request();
        failListQueries(request);
        endpoint.failWhen(query -> isPropertySourceQuery(query) && (!query.contains("<" + NS + "out>") || query.contains("COUNT(")));
        endpoint.respondWhen(query -> isOutgoingClassQuery(query, NS + "Big") && query.contains("COUNT(") && !query.contains("VALUES") && limit(query) == null,
                groupedCounts(RDF.type.getURI(), BIG_CLASS_SIZE, NS + "big", BIG_CLASS_SIZE, NS + "out", 5));

        Schema schema = run("complete-property", request);

        assertThat(sources(schema, "out")).containsExactlyInAnyOrder(tuple(NS + "A", 1L, null), tuple(NS + "C", 1L, null));
        assertThat(sources(schema, "big")).containsExactly(tuple(NS + "Big", (long) BIG_CLASS_SIZE, null));
        assertThat(outgoingCountQueries(NS + "Big")).containsExactly("-");
    }

    // the discovery answer of A does not name "out", which has a source link to A without a count: the class based check query of A runs
    @Test
    void discoveryCountsWithoutALinkedPropertyAreNotUsed() {
        SchemaExtractorRequestDto request = request();
        failListQueries(request);
        endpoint.failWhen(query -> isPropertySourceQuery(query) && (!query.contains("<" + NS + "out>") || query.contains("COUNT(")));
        endpoint.respondWhen(query -> isOutgoingClassQuery(query, NS + "A") && query.contains("COUNT(") && !query.contains("VALUES") && limit(query) == null,
                groupedCounts(RDF.type.getURI(), 2));

        Schema schema = run("missing-link", request);

        assertThat(sources(schema, "out")).containsExactlyInAnyOrder(tuple(NS + "A", 1L, null), tuple(NS + "C", 1L, null));
        assertThat(outgoingCountQueries(NS + "A")).containsExactly("-", "VALUES -");
        assertThat(outgoingCountQueries(NS + "C")).containsExactly("-");
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    private static void failListQueries(SchemaExtractorRequestDto request) {
        for (SchemaExtractorQueries query : List.of(SchemaExtractorQueries.FIND_PROPERTIES_WITH_TRIPLE_COUNT, SchemaExtractorQueries.FIND_PROPERTIES)) {
            String template = query.getSparqlQuery().replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"" + MARKER + query.name() + "\" != \"\") ");
            assertThat(template).as(query.name()).contains(MARKER);
            request.getQueries().put(query.name(), template);
        }
    }

    // a property based source class query: the subject (?x or an instance) has the class ?class; also the class queries of the property
    // instances without the property (VALUES ?x, or a single instance without ?x) in the instance based check
    private static boolean isPropertySourceQuery(String query) {
        return PROPERTY_SOURCE_QUERY.matcher(query).find() && (query.contains("> ?y") || query.contains("VALUES ?x") || !query.contains("?x"));
    }

    // an outgoing property query of the given class (with or without counts, with or without a LIMIT)
    private static boolean isOutgoingClassQuery(String query, String className) {
        return query.contains("?x <" + RDF.type.getURI() + "> <" + className + ">") && query.contains("?x ?property ?y");
    }

    private static String limit(String query) {
        Matcher matcher = query == null ? null : LIMIT.matcher(query);
        return matcher != null && matcher.find() ? matcher.group(1) : null;
    }

    // the outgoing property queries with counts of a class, in order, each once (a failed query is repeated by the processor):
    // "VALUES " if restricted to the checked properties, then the limit ("-" without a limit)
    private List<String> outgoingCountQueries(String className) {
        return endpoint.getExecutedQueries().stream().filter(query -> isOutgoingClassQuery(query, className) && query.contains("COUNT("))
                .map(query -> (query.contains("VALUES") ? "VALUES " : "") + (limit(query) == null ? "-" : limit(query))).distinct().toList();
    }

    // a grouped answer: property, count, property, count, ...
    private static String groupedCounts(Object... propertiesAndCounts) {
        List<String> bindings = new ArrayList<>();
        for (int i = 0; i < propertiesAndCounts.length; i += 2) {
            bindings.add("{ \"property\": { \"type\": \"uri\", \"value\": \"" + propertiesAndCounts[i] + "\" }, \"instances\": { \"type\": \"literal\", "
                    + "\"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"" + propertiesAndCounts[i + 1] + "\" } }");
        }
        return "{ \"head\": { \"vars\": [ \"property\", \"instances\" ] }, \"results\": { \"bindings\": [ " + String.join(", ", bindings) + " ] } }";
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("no property " + localName));
    }

    private static SchemaClass clazz(Schema schema, String localName) {
        return schema.getClasses().stream().filter(clazz -> (NS + localName).equals(clazz.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("no class " + localName));
    }

    private static List<org.assertj.core.groups.Tuple> sources(Schema schema, String localName) {
        List<org.assertj.core.groups.Tuple> sources = new ArrayList<>();
        for (SchemaPropertyLinkedClassDetails source : property(schema, localName).getSourceClasses()) {
            sources.add(tuple(source.getClassFullName(), source.getTripleCount(), source.getTripleCountBase()));
        }
        return sources;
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
        request.setDelayOnFailure(0L);
        request.setWaitingTimeForEndpoint(1L);
        request.setEnableLogging(false);
        request.setLogNoClassesForProperty(SchemaExtractorRequestDto.NoClassesLoggingOptions.no);
        return request;
    }

    private static Model buildData() {
        Model model = ModelFactory.createDefaultModel();
        Resource classA = model.createResource(NS + "A");
        Resource classC = model.createResource(NS + "C");
        Resource classBig = model.createResource(NS + "Big");
        Property out = model.createProperty(NS + "out");
        Property big = model.createProperty(NS + "big");
        Property in = model.createProperty(NS + "in");
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(out, "x");
        model.createResource(NS + "a2").addProperty(RDF.type, classA);
        model.createResource(NS + "c1").addProperty(RDF.type, classC).addProperty(out, "z");
        for (int i = 0; i < BIG_CLASS_SIZE; i++) {
            model.createResource(NS + "g" + i).addProperty(RDF.type, classBig).addProperty(big, "v");
        }
        model.createResource(NS + "u1").addProperty(in, a1);
        return model;
    }

    // Writes the source classes, the class marks and the executed outgoing class queries with counts, if -Ddiscovery.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("discovery.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        for (SchemaProperty property : schema.getProperties()) {
            lines.add(property.getFullName() + " " + property.getTripleCount() + " sourceClassesOK=" + property.getSourceClassesOK());
            for (SchemaPropertyLinkedClassDetails source : property.getSourceClasses()) {
                lines.add(property.getFullName() + " source " + source.getClassFullName() + " " + source.getTripleCount() + "/" + source.getTripleCountBase());
            }
        }
        for (SchemaClass clazz : schema.getClasses()) {
            lines.add(clazz.getFullName() + " outgoingPropertiesOK=" + clazz.getOutgoingPropertiesOK() + " outgoingLimit=" + clazz.getOutgoingLimit());
        }
        for (String className : List.of(NS + "A", NS + "C", NS + "Big")) {
            lines.add("queries " + className + " " + outgoingCountQueries(className));
        }
        lines.sort(null);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, "counts-" + scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
