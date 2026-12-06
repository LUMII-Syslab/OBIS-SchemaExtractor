package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaClass;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedClassDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedPropertyDto;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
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

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.FunctionalityType.COUNT;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.INFO;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.MESSAGE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The incoming triple counts of the classes (the triples of any property with an instance of the class as the object) against an in-memory
 * SPARQL endpoint: one grouped query per classification property right after the class list, a query per class if it fails, no count if
 * both fail. The query names are used as strings, so that the class compiles also on a build without the new queries.
 * Data: A (a1, a2), B (b1, b2), C (c1) by rdf:type, K (k1) by kind; a1 -p-> b1, a2 -p-> b1, a2 -p-> b2, b1 -q-> a1, c1 -q-> k1,
 * a1 label "a1" (a literal object). Incoming triples: A 1, B 3, C 0, K 1.
 * With -Dincoming.dump.dir=folder every scenario writes its class counts, its COUNT messages and the kinds of its incoming triple queries
 * to a file, so that two builds can be compared with a diff.
 */
class SchemaExtractorClassIncomingTriplesTest {

    private static final String NS = "http://example.org/incoming#";
    private static final String MARKER = "FAIL_";
    private static final String GROUPED = "COUNT_INCOMING_TRIPLES_FOR_CLASSES";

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

    // one grouped query per classification property; a class without incoming triples gets 0, a literal object is not counted
    @Test
    void groupedQueryCountsTheTriplesIntoTheClassInstances() {
        Schema schema = run("grouped", request());

        assertThat(incomingCounts(schema)).containsExactly(tuple(NS + "A", 1L), tuple(NS + "B", 3L), tuple(NS + "C", 0L), tuple(NS + "K", 1L));
        assertThat(incomingQueries()).containsExactlyInAnyOrder("grouped " + RDF.type.getURI(), "grouped " + NS + "kind");
        assertThat(countMessages(schema)).isEmpty();
    }

    // the counts do not come from the property checks: the triples of q count also when only p is in the property list
    @Test
    void countsDoNotDependOnThePropertyList() {
        SchemaExtractorRequestDto request = request();
        request.getIncludedProperties().add(new SchemaExtractorRequestedPropertyDto(NS + "p"));

        Schema schema = run("property-list", request);

        assertThat(incomingCounts(schema)).containsExactly(tuple(NS + "A", 1L), tuple(NS + "B", 3L), tuple(NS + "C", 0L), tuple(NS + "K", 1L));
    }

    // with included classes the grouped query is restricted to them
    @Test
    void includedClassesRestrictTheGroupedQuery() {
        SchemaExtractorRequestDto request = request();
        request.getIncludedClasses().add(new SchemaExtractorRequestedClassDto(NS + "A"));
        request.getIncludedClasses().add(new SchemaExtractorRequestedClassDto(NS + "B"));

        Schema schema = run("included-classes", request);

        assertThat(incomingCounts(schema)).containsExactly(tuple(NS + "A", 1L), tuple(NS + "B", 3L));
        assertThat(endpoint.getExecutedQueries()).filteredOn(SchemaExtractorClassIncomingTriplesTest::isGroupedQuery).isNotEmpty()
                .allMatch(query -> query.contains("VALUES ?class { " + iri("A") + " " + iri("B") + " }"));
    }

    // the grouped query fails (INFO, no entity): the classes are counted one by one, with the same counts
    @Test
    void failedGroupedQueryIsReplacedByAQueryPerClass() {
        SchemaExtractorRequestDto request = request();
        fail(request, GROUPED);

        Schema schema = run("grouped-failed", request);

        assertThat(incomingCounts(schema)).containsExactly(tuple(NS + "A", 1L), tuple(NS + "B", 3L), tuple(NS + "C", 0L), tuple(NS + "K", 1L));
        assertThat(countMessages(schema)).extracting(SchemaExtractorMessage::getQueryName, SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getEntity)
                .containsExactly(tuple(GROUPED, INFO, null), tuple(GROUPED, INFO, null));
        assertThat(incomingQueries()).filteredOn(kind -> kind.startsWith("single"))
                .containsExactlyInAnyOrder("single " + NS + "A", "single " + NS + "B", "single " + NS + "C", "single " + NS + "K");
    }

    // the grouped query and the query of B fail: B has no count (MESSAGE with B), the other classes are counted
    @Test
    void failedClassQueryLeavesTheCountEmpty() {
        SchemaExtractorRequestDto request = request();
        fail(request, GROUPED);
        endpoint.failWhen(query -> isSingleQuery(query) && query.contains(iri("B")));

        Schema schema = run("class-failed", request);

        assertThat(incomingCounts(schema)).containsExactly(tuple(NS + "A", 1L), tuple(NS + "B", null), tuple(NS + "C", 0L), tuple(NS + "K", 1L));
        assertThat(countMessages(schema)).extracting(SchemaExtractorMessage::getQueryName, SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getEntity)
                .containsExactlyInAnyOrder(tuple(GROUPED, INFO, null), tuple(GROUPED, INFO, null), tuple("COUNT_INCOMING_TRIPLES_FOR_CLASS", MESSAGE, NS + "B"));
    }

    // a single row with an unbound class and the count 0 is an empty answer: all classes of the classification property get 0
    @Test
    void unboundZeroAnswerGivesZeroCounts() {
        endpoint.respondWhen(query -> isGroupedQuery(query) && query.contains("rdf-syntax-ns#type"),
                "{ \"head\": { \"vars\": [ \"class\", \"instances\" ] }, \"results\": { \"bindings\": [ "
                        + "{ \"instances\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"0\" } } ] } }");

        Schema schema = run("unbound-zero", request());

        assertThat(incomingCounts(schema)).containsExactly(tuple(NS + "A", 0L), tuple(NS + "B", 0L), tuple(NS + "C", 0L), tuple(NS + "K", 1L));
        assertThat(countMessages(schema)).isEmpty();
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
        request.setPrincipalClassificationProperties(List.of(RDF.type.getURI(), NS + "kind"));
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
        request.setDelayOnFailure(0L);
        request.setWaitingTimeForEndpoint(1L);
        request.setEnableLogging(false);
        request.setLogNoClassesForProperty(SchemaExtractorRequestDto.NoClassesLoggingOptions.no);
        return request;
    }

    private static Model buildData() {
        Model model = ModelFactory.createDefaultModel();
        Property kind = model.createProperty(NS + "kind");
        Property p = model.createProperty(NS + "p");
        Property q = model.createProperty(NS + "q");

        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, model.createResource(NS + "B"));
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, model.createResource(NS + "B"));
        Resource k1 = model.createResource(NS + "k1").addProperty(kind, model.createResource(NS + "K"));
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, model.createResource(NS + "A")).addProperty(p, b1).addProperty(RDFS.label, "a1");
        model.createResource(NS + "a2").addProperty(RDF.type, model.createResource(NS + "A")).addProperty(p, b1).addProperty(p, b2);
        b1.addProperty(q, a1);
        model.createResource(NS + "c1").addProperty(RDF.type, model.createResource(NS + "C")).addProperty(q, k1);
        return model;
    }

    // the query fails: a marker in its template
    private static void fail(SchemaExtractorRequestDto request, String queryName) {
        String template = request.getQueries().getOrDefault(queryName, SchemaExtractorQueries.valueOf(queryName).getSparqlQuery());
        request.getQueries().put(queryName, template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"" + MARKER + queryName + "\" != \"\") "));
    }

    private static boolean isGroupedQuery(String query) {
        return query.contains("?s ?p ?x") && query.contains("GROUP BY ?class");
    }

    private static boolean isSingleQuery(String query) {
        return query.contains("?s ?p ?x") && !query.contains("GROUP BY");
    }

    // the incoming triple queries in their order: "grouped <classification property>" or "single <class>"
    private List<String> incomingQueries() {
        List<String> kinds = new ArrayList<>();
        for (String query : endpoint.getExecutedQueries().stream().distinct().toList()) {
            if (isGroupedQuery(query)) {
                kinds.add("grouped " + (query.contains("rdf-syntax-ns#type") ? RDF.type.getURI() : NS + "kind"));
            } else if (isSingleQuery(query)) {
                for (String localName : List.of("A", "B", "C", "K")) {
                    if (query.contains(iri(localName))) {
                        kinds.add("single " + NS + localName);
                    }
                }
            }
        }
        return kinds;
    }

    private static String iri(String localName) {
        return "<" + NS + localName + ">";
    }

    private static List<org.assertj.core.groups.Tuple> incomingCounts(Schema schema) {
        return schema.getClasses().stream().sorted(Comparator.comparing(SchemaClass::getFullName))
                .map(clazz -> tuple(clazz.getFullName(), clazz.getIncomingTripleCount())).toList();
    }

    private static List<SchemaExtractorMessage> countMessages(Schema schema) {
        return schema.getMessages().stream().filter(message -> message.getFunctionalityType() == COUNT).toList();
    }

    // Writes the class counts, the COUNT messages and the kinds of the incoming triple queries, if -Dincoming.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("incoming.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        for (SchemaClass clazz : schema.getClasses().stream().sorted(Comparator.comparing(SchemaClass::getFullName)).toList()) {
            lines.add(clazz.getFullName() + " incoming=" + clazz.getIncomingTripleCount());
        }
        for (SchemaExtractorMessage message : schema.getMessages()) {
            lines.add("M " + message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " " + message.getQueryName());
        }
        for (String kind : incomingQueries()) {
            lines.add("Q " + kind);
        }
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
