package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaClass;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedClassDto;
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

import java.util.List;
import java.util.function.Predicate;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.FunctionalityType.STRUCT;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Class-to-property checks against an in-memory SPARQL endpoint, where selected queries fail.
 * Data: A (a1..a3) -p-> B (b1, b2); A -name-> literal; Big (1500 instances) -q-> literal; C (c1 and a blank node) -r-> literal;
 * a1 -m-> b1, a2 -m-> "lit"; an untyped subject -s-> literal.
 */
class SchemaExtractorClassPropertyChecksTest {

    private static final String NS = "http://example.org/test#";
    private static final int BIG_CLASS_SIZE = 1500;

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
    void blankNodeClassOfAnInstanceIsSkipped() {
        data.add(data.createResource(NS + "a1"), RDF.type, data.createResource());

        Schema schema = extract(request());

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 3L, null);
        assertThat(property(schema, "p").getSourceClassesOK()).isEqualTo(7);
        assertThat(messages(schema, NOTE, "p")).isEmpty();
    }

    @Test
    void propertyAndClassWithTheSameIriReportTheirOwnFailedInstanceQuery() {
        // ex:country is a property (a1 -> k1, k2) and a class (k1, k2), as movie:country in LinkedMDB
        Resource country = data.createResource(NS + "country");
        Property countryProperty = data.createProperty(NS + "country");
        Resource k1 = data.createResource(NS + "k1").addProperty(RDF.type, country);
        Resource k2 = data.createResource(NS + "k2").addProperty(RDF.type, country);
        data.createResource(NS + "a1").addProperty(countryProperty, k1).addProperty(countryProperty, k2);
        endpoint.failWhen(query -> query.contains(iri("country")) && query.contains("?class"));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("country")) && !isInstanceQuery(query));
        endpoint.failWhen(query -> isInstanceQuery(query) && query.contains(iri("k1")));

        Schema schema = extract(request());

        assertThat(messages(schema, NOTE, "country")).extracting(SchemaExtractorMessage::getQueryName)
                .contains("FIND_CLASSES_FOR_SINGLE_INSTANCE", "FIND_SINGLE_INSTANCE_INCOMING_PROPERTIES");
    }

    @Test
    void distinctModeUsesDistinctTemplatesInAllPasses() {
        endpoint.failWhen(query -> (query.contains(iri("p")) || query.contains(iri("q"))) && query.contains("?class"));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("A")) && !isInstanceQuery(query));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("Big")));
        SchemaExtractorRequestDto request = request();
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.yes);

        Schema schema = extract(request);

        // A: class query fails -> all instances; Big: class and LIMIT queries fail -> instance sample
        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 3L, null);
        assertLinkedClass(property(schema, "q").getSourceClasses(), "Big", 1000L, 1000L);
        assertLinkedClass(property(schema, "name").getSourceClasses(), "A", 3L, null);
        assertThat(endpoint.getExecutedQueries())
                .anyMatch(query -> query.contains("SELECT DISTINCT ?x ?y ?class") && query.contains(iri("name")))
                .anyMatch(query -> query.contains("SELECT DISTINCT ?x ?property ?y") && query.contains(iri("A")))
                .anyMatch(query -> query.contains("SELECT DISTINCT ?x ?property ?y") && query.contains(iri("Big")) && query.contains("LIMIT 1000"))
                .anyMatch(query -> query.contains("SELECT DISTINCT ?x ?property ?y") && isInstanceQuery(query));
    }

    @Test
    void healthyEndpointFinishesAfterPropertyBasedCheck() {
        Schema schema = extract(request());

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 3L, null);
        assertLinkedClass(property(schema, "p").getTargetClasses(), "B", 3L, null);
        assertLinkedClass(property(schema, "q").getSourceClasses(), "Big", (long) BIG_CLASS_SIZE, null);
        assertThat(property(schema, "p").getSourceClassesOK()).isEqualTo(7);
        assertThat(property(schema, "p").getTargetClassesOK()).isEqualTo(7);
        schema.getClasses().forEach(clazz -> {
            assertThat(clazz.getOutgoingPropertiesOK()).isEqualTo(7);
            assertThat(clazz.getIncomingPropertiesOK()).isEqualTo(7);
        });
        // no class based checks are needed
        assertThat(endpoint.getExecutedQueries()).noneMatch(SchemaExtractorClassPropertyChecksTest::isClassPropertiesQuery);
    }

    @Test
    void failedPropertyCountQueryIsCompletedByCountFreeQueryAndInstanceCheck() {
        endpoint.failWhen(query -> query.contains(iri("p")) && query.contains("GROUP BY ?class") && !isInstanceQuery(query));

        Schema schema = extract(request());

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 3L, null);
        assertLinkedClass(property(schema, "p").getTargetClasses(), "B", 3L, null);
        assertThat(property(schema, "p").getSourceClassesOK()).isEqualTo(7);
        assertThat(messages(schema, NOTE, "p")).isNotEmpty();
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> isInstanceQuery(query) && query.contains(iri("p")));
        assertThat(endpoint.getExecutedQueries()).noneMatch(SchemaExtractorClassPropertyChecksTest::isClassPropertiesQuery);
    }

    @Test
    void failedPropertyQueriesAreCompletedByClassBasedCheckWithResidualProperties() {
        // the class queries of p fail, also the class queries of its instances (the instance based check)
        endpoint.failWhen(query -> query.contains("?class") && (query.contains(iri("p")) || isInstanceQuery(query)));

        Schema schema = extract(request());

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 3L, null);
        assertLinkedClass(property(schema, "p").getTargetClasses(), "B", 3L, null);
        assertThat(property(schema, "p").getSourceClassesOK()).isEqualTo(7);
        assertThat(property(schema, "p").getTargetClassesOK()).isEqualTo(7);
        // only the not handled property is in the class based queries
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains("GROUP BY ?property") && query.contains("VALUES ?property { " + iri("p") + " }"));
        // the failed instance based property check: one failed single instance query is reported per direction
        assertThat(messages(schema, NOTE, "p")).filteredOn(message -> message.getFunctionalityType() == STRUCT_INSTANCE).hasSize(2);
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.FineTuneTripleCountsMode.class, names = {"None", "CPRels"})
    void failedClassQueryWithFailedInstanceGivesPartialCountsRecountedOnRequest(SchemaExtractorRequestDto.FineTuneTripleCountsMode fineTune) {
        endpoint.failWhen(query -> query.contains("?class") && (query.contains(iri("p")) || isInstanceQuery(query)));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("A")) && !isInstanceQuery(query));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && isInstanceQuery(query) && query.contains(iri("a2")));
        SchemaExtractorRequestDto request = request();
        request.setFineTuneTripleCounts(fineTune);

        Schema schema = extract(request);

        // a1 and a3 are covered: count 2 (from partial data) with the base 2 (the successfully checked instances), recounted to 3 with CPRels
        if (fineTune == SchemaExtractorRequestDto.FineTuneTripleCountsMode.None) {
            assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 2L, 2L);
        } else {
            assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 3L, null);
        }
        assertThat(clazz(schema, "A").getOutgoingLimit()).isEqualTo(2L);
        // no failed class-property pair checks: the final marks are 7
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(property(schema, "p").getSourceClassesOK()).isEqualTo(7);
        // the class based (pass 2) and the sample based (pass 3) instance checks report together only the first failed single instance query
        assertThat(messages(schema, NOTE, "A")).filteredOn(message -> "FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES".equals(message.getQueryName())).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.FineTuneTripleCountsMode.class, names = {"None", "CPRels"})
    void largeClassWithFailedClassQueryUsesLimits(SchemaExtractorRequestDto.FineTuneTripleCountsMode fineTune) {
        endpoint.failWhen(query -> query.contains(iri("q")) && query.contains("?class"));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("Big")) && !query.contains("LIMIT"));
        SchemaExtractorRequestDto request = request();
        request.setFineTuneTripleCounts(fineTune);

        Schema schema = extract(request);

        // LIMIT 1000 succeeds, 3000 is above the class size; CPRels recounts the limit based count and clears its count base
        if (fineTune == SchemaExtractorRequestDto.FineTuneTripleCountsMode.None) {
            assertLinkedClass(property(schema, "q").getSourceClasses(), "Big", 1000L, 1000L);
        } else {
            assertLinkedClass(property(schema, "q").getSourceClasses(), "Big", (long) BIG_CLASS_SIZE, null);
        }
        assertThat(clazz(schema, "Big").getOutgoingLimit()).isEqualTo(1000L);
        assertThat(endpoint.getExecutedQueries()).noneMatch(query -> query.contains("GROUP BY ?property") && query.contains(iri("Big")) && query.contains("LIMIT 3000"));
    }

    @Test
    void largeClassWithFailedLimitQueriesUsesInstanceSample() {
        endpoint.failWhen(query -> query.contains(iri("q")) && query.contains("?class"));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("Big")));

        Schema schema = extract(request());

        assertLinkedClass(property(schema, "q").getSourceClasses(), "Big", 1000L, 1000L);
        assertThat(clazz(schema, "Big").getOutgoingLimit()).isEqualTo(1000L);
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains(iri("Big")) && query.contains("FILTER(isIRI(?x))") && query.contains("LIMIT 1000"));
    }

    @Test
    void failedPairCheckGivesWarningAndLowQuality() {
        endpoint.failWhen(query -> query.contains(iri("q")) && query.contains("?class"));
        endpoint.failWhen(query -> query.contains(iri("Big")));

        Schema schema = extract(request());

        assertThat(property(schema, "q").getSourceClasses()).isEmpty();
        assertThat(messages(schema, WARNING, "q")).anyMatch(message -> iri("Big").equals("<" + message.getRelatedEntity() + ">")
                && message.getFunctionalityType() == STRUCT && "CHECK_CLASS_AS_PROPERTY_SOURCE".equals(message.getQueryName()));
        assertThat(clazz(schema, "Big").getOutgoingPropertiesOK()).isEqualTo(SchemaExtractor.classPropertyFailureQuality(1, schema.getProperties().size()));
        assertThat(property(schema, "q").getSourceClassesOK()).isEqualTo(SchemaExtractor.classPropertyFailureQuality(1, schema.getClasses().size()));
    }

    @Test
    void classWithBlankInstanceIsNotCheckedByAllInstances() {
        endpoint.failWhen(query -> query.contains(iri("r")) && query.contains("?class"));
        endpoint.failWhen(query -> query.contains("GROUP BY ?property") && query.contains(iri("C")) && !query.contains("LIMIT") && !isInstanceQuery(query));

        Schema schema = extract(request());

        // the property has a blank node subject and the class has a blank node instance: only the IRI instance sample is used
        assertThat(endpoint.getExecutedQueries()).noneMatch(query -> query.contains("SELECT DISTINCT ?x") && query.contains(iri("r")));
        assertThat(endpoint.getExecutedQueries()).noneMatch(query -> query.contains("SELECT DISTINCT ?x") && query.contains(iri("C")) && !query.contains("isIRI"));
        assertLinkedClass(property(schema, "r").getSourceClasses(), "C", 1L, 1L);
        assertThat(clazz(schema, "C").getOutgoingLimit()).isEqualTo(1L);
    }

    @Test
    void groupedResultWithUnboundKeyAndZeroCountIsEmpty() {
        endpoint.respondWhen(query -> query.contains(iri("s")) && query.contains("GROUP BY ?class") && !isInstanceQuery(query),
                "{ \"head\": { \"vars\": [ \"class\", \"instances\" ] }, \"results\": { \"bindings\": [ "
                        + "{ \"instances\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"0\" } } ] } }");

        Schema schema = extract(request());

        assertThat(property(schema, "s").getSourceClasses()).isEmpty();
        assertThat(property(schema, "s").getSourceClassesOK()).isEqualTo(7);
        assertThat(messages(schema, NOTE, "s")).isEmpty();
    }

    @Test
    void includedClassesAreGivenInClassValuesClause() {
        SchemaExtractorRequestDto request = request();
        request.getIncludedClasses().add(includedClass("A", "3"));
        request.getIncludedClasses().add(includedClass("B", "2"));

        Schema schema = extract(request);

        assertLinkedClass(property(schema, "p").getSourceClasses(), "A", 3L, null);
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains("GROUP BY ?class") && query.contains("VALUES ?class {")
                && query.contains(iri("A")) && query.contains(iri("B")));
    }

    @Test
    void literalObjectsAreSkippedInTargetInstanceCheck() {
        endpoint.failWhen(query -> query.contains(iri("m")) && query.contains("GROUP BY ?class") && !isInstanceQuery(query));

        Schema schema = extract(request());

        assertLinkedClass(property(schema, "m").getTargetClasses(), "B", 1L, null);
        assertThat(property(schema, "m").getTargetClassesOK()).isEqualTo(7);
        // only b1 is checked (its classes; its triple count is known from the object list), the literal object is not an instance
        List<String> instanceQueries = endpoint.getExecutedQueries().stream().filter(query -> isInstanceQuery(query) && query.contains("?class")).toList();
        assertThat(instanceQueries).anyMatch(query -> query.contains(iri("b1"))).noneMatch(query -> query.contains("\"lit\""));
    }

    @Test
    void failureQualityFollowsTheFailureShares() {
        // less than 10% -> 2
        assertThat(SchemaExtractor.classPropertyFailureQuality(1, 11)).isEqualTo(2);
        // a single failure from at least 5, two failures from at least 10 -> 2
        assertThat(SchemaExtractor.classPropertyFailureQuality(1, 5)).isEqualTo(2);
        assertThat(SchemaExtractor.classPropertyFailureQuality(2, 10)).isEqualTo(2);
        assertThat(SchemaExtractor.classPropertyFailureQuality(1, 4)).isEqualTo(1);
        assertThat(SchemaExtractor.classPropertyFailureQuality(2, 9)).isEqualTo(1);
        // less than 30% -> 1, otherwise 0
        assertThat(SchemaExtractor.classPropertyFailureQuality(5, 20)).isEqualTo(1);
        assertThat(SchemaExtractor.classPropertyFailureQuality(6, 20)).isEqualTo(0);
        assertThat(SchemaExtractor.classPropertyFailureQuality(1, 3)).isEqualTo(0);
    }

    private Schema extract(SchemaExtractorRequestDto request) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        return extractor.extractSchema(request);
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
        Resource classBig = model.createResource(NS + "Big");
        Resource classC = model.createResource(NS + "C");
        Property p = model.createProperty(NS + "p");
        Property name = model.createProperty(NS + "name");
        Property q = model.createProperty(NS + "q");
        Property r = model.createProperty(NS + "r");
        Property m = model.createProperty(NS + "m");
        Property s = model.createProperty(NS + "s");

        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(name, "a1");
        Resource a2 = model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(p, b2).addProperty(name, "a2");
        model.createResource(NS + "a3").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(name, "a3");
        a1.addProperty(m, b1);
        a2.addProperty(m, "lit");
        for (int i = 0; i < BIG_CLASS_SIZE; i++) {
            model.createResource(NS + "big" + i).addProperty(RDF.type, classBig).addProperty(q, "v" + i);
        }
        model.createResource(NS + "c1").addProperty(RDF.type, classC).addProperty(r, "1");
        model.createResource().addProperty(RDF.type, classC).addProperty(r, "2");
        model.createResource(NS + "u1").addProperty(s, "x");
        return model;
    }

    // the outgoing (incoming) properties of a test class, not the list of all properties
    private static boolean isClassPropertiesQuery(String query) {
        return query.contains("GROUP BY ?property") && query.contains(NS) && !isInstanceQuery(query);
    }

    // an instance check query: a batch with a VALUES ?x clause, or a single instance query - the only grouped
    // query without ?x
    // VALUES ?x, or a single instance query (no ?x): the classes of an instance or its properties
    private static boolean isInstanceQuery(String query) {
        return query.contains("VALUES ?x") || ((query.contains("?class") || query.contains("GROUP BY ?property")) && !query.contains("?x"));
    }

    private static String iri(String localName) {
        return "<" + NS + localName + ">";
    }

    private static SchemaExtractorRequestedClassDto includedClass(String localName, String instanceCount) {
        SchemaExtractorRequestedClassDto includedClass = new SchemaExtractorRequestedClassDto(NS + localName);
        includedClass.setInstanceCount(instanceCount);
        return includedClass;
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    private static SchemaClass clazz(Schema schema, String localName) {
        return schema.getClasses().stream().filter(clazz -> (NS + localName).equals(clazz.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("class not found: " + localName));
    }

    private static List<SchemaExtractorMessage> messages(Schema schema, SchemaExtractorMessage.MessageLevel level, String localName) {
        Predicate<SchemaExtractorMessage> sameEntity = message -> (NS + localName).equals(message.getEntity());
        return schema.getMessages().stream().filter(message -> message.getMessageLevel() == level).filter(sameEntity).toList();
    }

    private static void assertLinkedClass(List<SchemaPropertyLinkedClassDetails> linkedClasses, String localName, Long tripleCount, Long tripleCountBase) {
        assertThat(linkedClasses).hasSize(1);
        assertThat(linkedClasses.get(0).getClassFullName()).isEqualTo(NS + localName);
        assertThat(linkedClasses.get(0).getTripleCount()).isEqualTo(tripleCount);
        assertThat(linkedClasses.get(0).getTripleCountBase()).isEqualTo(tripleCountBase);
        // the bases here count class instances (class based instance checks, LIMIT), never the property subjects (objects)
        assertThat(linkedClasses.get(0).getCountBaseSampleByProperty()).isNull();
    }
}
