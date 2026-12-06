package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.MESSAGE;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Property discovery from classes against an in-memory SPARQL endpoint: when the property list queries fail, the
 * properties are read class by class, outgoing (FIND_PROPERTIES_FOR_CLASS, with limited slices as backups) and incoming
 * (FIND_INCOMING_PROPERTIES_FOR_CLASS, with the sample limits 1M .. 1K on the class instances as backups).
 * Data: A (a1, a2) and B (b1); u1 without a class; u1 -in-> a1, a1 -out-> "x", b1 -bout-> "y", a1 -link-> b1.
 * So "in" is found only as an incoming property of A, and "out" / "bout" only from one class each.
 * With -Ddiscovery.dump.dir=folder every scenario writes its properties and messages to a file, so that two builds can be compared.
 */
class SchemaExtractorPropertyDiscoveryTest {

    private static final String NS = "http://example.org/disc#";
    private static final String MARKER = "FAIL_";
    private static final Pattern LIMIT = Pattern.compile("LIMIT\\s+(\\d+)");
    private static final List<String> ALL = List.of(RDF.type.getURI(), NS + "in", NS + "out", NS + "bout", NS + "link");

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
    void propertyListQueryFindsAllProperties() {
        Schema schema = run("healthy", request());

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(ALL);
        assertThat(endpoint.getExecutedQueries()).noneMatch(SchemaExtractorPropertyDiscoveryTest::isIncomingQuery);
    }

    // the property list queries fail: the classes give the outgoing and the incoming properties; "in" has no subject with a class
    @Test
    void propertiesIncomingIntoClassesAreFound() {
        SchemaExtractorRequestDto request = request();
        fail(request, SchemaExtractorQueries.FIND_PROPERTIES_WITH_TRIPLE_COUNT, SchemaExtractorQueries.FIND_PROPERTIES);

        Schema schema = run("from-classes", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(ALL);
        assertThat(incomingQueryLimits(NS + "A")).containsExactly("-");
        assertThat(incomingQueryLimits(NS + "B")).containsExactly("-");
        assertThat(incomingMessages(schema)).isEmpty();
    }

    // the outgoing class queries fail too: the limited slices of every class are kept ("out" from A, "bout" from B)
    @Test
    void propertiesFromTheSlicesOfAllClassesAreKept() {
        SchemaExtractorRequestDto request = request();
        fail(request, SchemaExtractorQueries.FIND_PROPERTIES_WITH_TRIPLE_COUNT, SchemaExtractorQueries.FIND_PROPERTIES, SchemaExtractorQueries.FIND_PROPERTIES_FOR_CLASS);

        Schema schema = run("from-class-slices", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(ALL);
    }

    // the incoming query without a limit fails: LIMIT 1000000 works; the NOTE names the failed full query
    @Test
    void failedIncomingQueryIsRepeatedWithALimit() {
        SchemaExtractorRequestDto request = request();
        fail(request, SchemaExtractorQueries.FIND_PROPERTIES_WITH_TRIPLE_COUNT, SchemaExtractorQueries.FIND_PROPERTIES);
        endpoint.failWhen(query -> isIncomingQuery(query) && limit(query) == null);

        Schema schema = run("incoming-full-fails", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(ALL);
        assertThat(incomingQueryLimits(NS + "A")).containsExactly("-", "1000000");
        assertThat(incomingMessages(schema)).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getEntity,
                        SchemaExtractorMessage::getQueryName, message -> limit(message.getQuery()), SchemaExtractorMessage::getMessage)
                .containsExactlyInAnyOrder(
                        tuple(NOTE, NS + "A", "FIND_INCOMING_PROPERTIES_FOR_CLASS", null, "Incoming properties for the class were checked using a limited sample (LIMIT 1000000)."),
                        tuple(NOTE, NS + "B", "FIND_INCOMING_PROPERTIES_FOR_CLASS", null, "Incoming properties for the class were checked using a limited sample (LIMIT 1000000)."));
    }

    // the limits above 1000 fail too: the NOTE names the smallest failed query (LIMIT 10000) and the text the working limit
    @Test
    void noteNamesTheSmallestFailedIncomingQuery() {
        SchemaExtractorRequestDto request = request();
        fail(request, SchemaExtractorQueries.FIND_PROPERTIES_WITH_TRIPLE_COUNT, SchemaExtractorQueries.FIND_PROPERTIES);
        endpoint.failWhen(query -> isIncomingQuery(query) && (limit(query) == null || Long.parseLong(limit(query)) > 1000));

        Schema schema = run("incoming-limits-fail", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(ALL);
        assertThat(incomingQueryLimits(NS + "A")).containsExactly("-", "1000000", "100000", "10000", "1000");
        assertThat(incomingMessages(schema)).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getEntity,
                        SchemaExtractorMessage::getQueryName, message -> limit(message.getQuery()), SchemaExtractorMessage::getMessage)
                .containsExactlyInAnyOrder(
                        tuple(NOTE, NS + "A", "FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT", "10000", "Incoming properties for the class were checked using a limited sample (LIMIT 1000)."),
                        tuple(NOTE, NS + "B", "FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT", "10000", "Incoming properties for the class were checked using a limited sample (LIMIT 1000)."));
    }

    // every incoming query fails: a MESSAGE names the LIMIT 1000 query; "in" is not found, the outgoing properties are
    @Test
    void failedIncomingDiscoveryIsAMessage() {
        SchemaExtractorRequestDto request = request();
        fail(request, SchemaExtractorQueries.FIND_PROPERTIES_WITH_TRIPLE_COUNT, SchemaExtractorQueries.FIND_PROPERTIES);
        endpoint.failWhen(SchemaExtractorPropertyDiscoveryTest::isIncomingQuery);

        Schema schema = run("incoming-fails", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrder(RDF.type.getURI(), NS + "out", NS + "bout", NS + "link");
        assertThat(incomingMessages(schema)).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getEntity,
                        SchemaExtractorMessage::getQueryName, message -> limit(message.getQuery()), SchemaExtractorMessage::getMessage)
                .containsExactlyInAnyOrder(
                        tuple(MESSAGE, NS + "A", "FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT", "1000", "Incoming properties for the class could not be determined."),
                        tuple(MESSAGE, NS + "B", "FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT", "1000", "Incoming properties for the class could not be determined."));
        assertThat(schema.getHasMessages()).isTrue();
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    private static void fail(SchemaExtractorRequestDto request, SchemaExtractorQueries... queries) {
        for (SchemaExtractorQueries query : queries) {
            String template = query.getSparqlQuery().replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"" + MARKER + query.name() + "\" != \"\") ");
            assertThat(template).as(query.name()).contains(MARKER);
            request.getQueries().put(query.name(), template);
        }
    }

    // an incoming property query binds the class to ?y
    private static boolean isIncomingQuery(String query) {
        return query.contains("?y <" + RDF.type.getURI() + ">") && query.contains("?x ?property ?y");
    }

    private static String limit(String query) {
        Matcher matcher = query == null ? null : LIMIT.matcher(query);
        return matcher != null && matcher.find() ? matcher.group(1) : null;
    }

    // the limits of the incoming property queries of a class, in order, each once ("-" without a limit)
    private List<String> incomingQueryLimits(String className) {
        return endpoint.getExecutedQueries().stream().filter(query -> isIncomingQuery(query) && query.contains("<" + className + ">"))
                .map(query -> limit(query) == null ? "-" : limit(query)).distinct().toList();
    }

    private static List<String> propertyNames(Schema schema) {
        return schema.getProperties().stream().map(SchemaProperty::getFullName).toList();
    }

    private static List<SchemaExtractorMessage> incomingMessages(Schema schema) {
        return schema.getMessages().stream().filter(message -> message.getQueryName() != null && message.getQueryName().startsWith("FIND_INCOMING_PROPERTIES")).toList();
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
        Resource classB = model.createResource(NS + "B");
        Property in = model.createProperty(NS + "in");
        Property out = model.createProperty(NS + "out");
        Property bout = model.createProperty(NS + "bout");
        Property link = model.createProperty(NS + "link");
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB).addProperty(bout, "y");
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(out, "x").addProperty(link, b1);
        model.createResource(NS + "a2").addProperty(RDF.type, classA);
        model.createResource(NS + "u1").addProperty(in, a1);
        return model;
    }

    // Writes the properties and the messages, if -Ddiscovery.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("discovery.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        schema.getProperties().stream().map(property -> property.getFullName() + " " + property.getTripleCount()).sorted().forEach(lines::add);
        schema.getMessages().stream().map(message -> message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " "
                + message.getQueryName() + " " + limit(message.getQuery()) + " " + message.getMessage()).sorted().forEach(lines::add);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
