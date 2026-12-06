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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Single instance queries against an in-memory SPARQL endpoint, where selected queries fail: an instance check of a
 * single instance binds the instance directly into its own query (FIND_..._SINGLE_INSTANCE...), without a VALUES clause; batches of more
 * instances keep VALUES ?x. The instance based check of the property classes asks the classes of a single instance without the property
 * (FIND_CLASSES_FOR_SINGLE_INSTANCE), its triple count is known from the instance list. The query names are used as strings, so that the class compiles also on a build without the new queries.
 * Data: A (a1) -p-> B (b1, b2); a1 -name-> literal; C (c1..c3) -r-> b1, c1 -r-> b2.
 * With -Dsingle.dump.dir=folder every scenario writes its source and target classes, its messages and the kinds of its executed instance
 * queries to a file, so that two builds can be compared with a diff.
 */
class SchemaExtractorSingleInstanceQueriesTest {

    private static final String NS = "http://example.org/single#";
    private static final String SOURCES_FOR_SINGLE_INSTANCE = "FIND_CLASSES_FOR_SINGLE_INSTANCE";
    private static final String SOURCES_FOR_INSTANCES = "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES";

    private Model data;
    private InMemorySparqlEndpoint endpoint;

    @BeforeEach
    void startEndpoint() throws Exception {
        data = buildData();
        endpoint = new InMemorySparqlEndpoint(data);
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.close();
    }

    @Test
    void singleSubjectIsBoundDirectlyAndBatchesKeepValues() {
        endpoint.failWhen(query -> (query.contains(iri("p")) || query.contains(iri("r"))) && query.contains("GROUP BY ?class") && !isInstanceQuery(query));

        Schema schema = run("single-and-batch", request());

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 2L);
        assertLinkedClass(property(schema, "p").getTargetClasses(), "B", 2L);
        assertLinkedClass(property(schema, "r").getSourceClasses(), "C", 4L);
        assertLinkedClass(property(schema, "r").getTargetClasses(), "B", 4L);
        assertThat(endpoint.getExecutedQueries())
                .anyMatch(query -> isSingleInstanceQuery(query) && query.contains("?class") && query.contains(iri("a1")))
                .noneMatch(query -> query.contains("VALUES ?x") && query.contains(iri("a1")))
                .anyMatch(query -> query.contains("VALUES ?x") && query.contains(iri("b1")) && query.contains(iri("b2")))
                .anyMatch(query -> query.contains("VALUES ?x") && query.contains(iri("c1")) && query.contains(iri("c2")) && query.contains(iri("c3")));
        assertThat(schema.getMessages()).filteredOn(message -> isInstanceType(message)).isEmpty();
    }

    @Test
    void distinctModeUsesTheDistinctSingleInstanceQuery() {
        endpoint.failWhen(query -> query.contains(iri("p")) && query.contains("GROUP BY ?class") && !isInstanceQuery(query));
        SchemaExtractorRequestDto request = request();
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.yes);

        Schema schema = run("distinct", request);

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 2L);
        assertThat(endpoint.getExecutedQueries())
                .anyMatch(query -> isSingleInstanceQuery(query) && query.contains("SELECT DISTINCT ?class") && query.contains(iri("a1")))
                .noneMatch(query -> query.contains("VALUES ?x") && query.contains(iri("a1")));
    }

    @Test
    void failedSingleInstanceQueryIsReportedWithItsOwnName() {
        endpoint.failWhen(query -> query.contains(iri("p")) && query.contains("GROUP BY ?class") && !isInstanceQuery(query));
        endpoint.failWhen(query -> isSingleInstanceQuery(query) && query.contains(iri("a1")));

        Schema schema = run("single-failed", request());

        assertThat(messages(schema, "p")).filteredOn(message -> isInstanceType(message))
                .extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getQueryName)
                .containsExactly(tuple(NOTE, SOURCES_FOR_SINGLE_INSTANCE));
        assertThat(messages(schema, "p")).filteredOn(message -> isInstanceType(message)).allMatch(message -> message.getQuery().contains(iri("a1"))
                && !message.getQuery().contains("VALUES ?x") && !message.getQuery().contains("<instance>"));
    }

    @Test
    void failedBatchIsCompletedBySingleInstanceQueries() {
        // a batch with VALUES fails (e.g. the endpoint does not support VALUES), the single instance queries of its instances succeed
        endpoint.failWhen(query -> query.contains(iri("r")) && query.contains("GROUP BY ?class") && !isInstanceQuery(query));
        endpoint.failWhen(query -> query.contains("VALUES ?x") && query.contains(iri("r")));

        Schema schema = run("batch-failed", request());

        assertLinkedClass(property(schema, "r").getSourceClasses(), "C", 4L);
        assertLinkedClass(property(schema, "r").getTargetClasses(), "B", 4L);
        assertThat(messages(schema, "r")).filteredOn(message -> isInstanceType(message)).isEmpty();
        // the triple counts of the instances are known from the instance list: only their classes are asked
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> isSingleInstanceQuery(query) && query.contains("?class") && query.contains(iri("c3")))
                .noneMatch(query -> query.contains(iri("c3") + " " + iri("r") + " ?y"));
    }

    @Test
    void singleInstanceQueryOverrideIsUsedAndTheBatchOverrideIsNot() {
        endpoint.failWhen(query -> (query.contains(iri("p")) || query.contains(iri("r"))) && query.contains("GROUP BY ?class") && !isInstanceQuery(query));
        SchemaExtractorRequestDto request = request();
        request.getQueries().put(SOURCES_FOR_SINGLE_INSTANCE, marked(SOURCES_FOR_SINGLE_INSTANCE, "single-override"));
        request.getQueries().put(SOURCES_FOR_INSTANCES, marked(SOURCES_FOR_INSTANCES, "batch-override"));

        Schema schema = run("override", request);

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 2L);
        assertThat(endpoint.getExecutedQueries())
                .anyMatch(query -> query.contains("single-override") && query.contains(iri("a1")))
                .noneMatch(query -> query.contains("batch-override") && query.contains(iri("a1")))
                .anyMatch(query -> query.contains("batch-override") && query.contains(iri("c1")));
    }

    @Test
    void smallClassWithOneInstanceUsesTheSingleInstancePropertyQuery() {
        // the class queries of p fail, also the class queries of its instances (the instance based check)
        endpoint.failWhen(query -> query.contains("?class") && (query.contains(iri("p")) || isInstanceQuery(query)));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("A")) && !isInstanceQuery(query));

        Schema schema = run("small-class", request());

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 2L);
        assertThat(endpoint.getExecutedQueries())
                .anyMatch(query -> isSingleInstanceQuery(query) && query.contains(iri("a1") + " ?property ?y"))
                .noneMatch(query -> query.contains("VALUES ?x") && query.contains(iri("a1")));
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
        Resource classC = model.createResource(NS + "C");
        Property p = model.createProperty(NS + "p");
        Property r = model.createProperty(NS + "r");
        Property name = model.createProperty(NS + "name");

        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(p, b2).addProperty(name, "a1");
        model.createResource(NS + "c1").addProperty(RDF.type, classC).addProperty(r, b1).addProperty(r, b2);
        model.createResource(NS + "c2").addProperty(RDF.type, classC).addProperty(r, b1);
        model.createResource(NS + "c3").addProperty(RDF.type, classC).addProperty(r, b1);
        return model;
    }

    // the built-in template of a query with a marker, as a query override of the request
    private static String marked(String queryName, String marker) {
        return SchemaExtractorQueries.valueOf(queryName).getSparqlQuery().replaceFirst("WHERE \\{", "WHERE { FILTER(\"" + marker + "\" != \"\") ");
    }

    // an instance check query: a batch with a VALUES ?x clause, or a single instance query - the only class or grouped query without ?x
    private static boolean isInstanceQuery(String query) {
        return query.contains("VALUES ?x") || isSingleInstanceQuery(query);
    }

    private static boolean isSingleInstanceQuery(String query) {
        return (query.contains("?class") || query.contains("GROUP BY ?property")) && !query.contains("?x");
    }

    private static boolean isInstanceType(SchemaExtractorMessage message) {
        return message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE;
    }

    private static String iri(String localName) {
        return "<" + NS + localName + ">";
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    private static List<SchemaExtractorMessage> messages(Schema schema, String localName) {
        return schema.getMessages().stream().filter(message -> (NS + localName).equals(message.getEntity())).toList();
    }

    private static void assertLinkedClass(List<SchemaPropertyLinkedClassDetails> linkedClasses, String localName, Long tripleCount) {
        assertThat(linkedClasses).hasSize(1);
        assertThat(linkedClasses.get(0).getClassFullName()).isEqualTo(NS + localName);
        assertThat(linkedClasses.get(0).getTripleCount()).isEqualTo(tripleCount);
    }

    // Writes the source and target classes, the messages and the kinds of the executed instance queries (single / batch, by reference
    // property or class), if -Dsingle.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("single.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        for (SchemaProperty property : schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).toList()) {
            for (SchemaPropertyLinkedClassDetails source : property.getSourceClasses()) {
                lines.add(property.getFullName() + " source " + source.getClassFullName() + " " + source.getTripleCount() + "/" + source.getTripleCountBase());
            }
            for (SchemaPropertyLinkedClassDetails target : property.getTargetClasses()) {
                lines.add(property.getFullName() + " target " + target.getClassFullName() + " " + target.getTripleCount() + "/" + target.getTripleCountBase());
            }
            lines.add(property.getFullName() + " ok=" + property.getSourceClassesOK() + "/" + property.getTargetClassesOK());
        }
        List<String> messageLines = new ArrayList<>();
        for (SchemaExtractorMessage message : schema.getMessages()) {
            messageLines.add("M " + message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " " + message.getQueryName()
                    + " " + message.getMessage());
        }
        messageLines.stream().sorted().forEach(lines::add);
        List<String> queryLines = new ArrayList<>();
        for (String query : endpoint.getExecutedQueries()) {
            if (isInstanceQuery(query)) {
                List<String> instances = new ArrayList<>();
                for (String localName : List.of("a1", "b1", "b2", "c1", "c2", "c3")) {
                    if (query.contains(iri(localName))) {
                        instances.add(localName);
                    }
                }
                queryLines.add("Q " + (isSingleInstanceQuery(query) ? "single" : "batch") + (query.contains("DISTINCT") ? " distinct " : " ")
                        + (query.contains("?class") ? "classes" : "properties") + " " + instances);
            }
        }
        queryLines.stream().sorted().distinct().forEach(lines::add);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
