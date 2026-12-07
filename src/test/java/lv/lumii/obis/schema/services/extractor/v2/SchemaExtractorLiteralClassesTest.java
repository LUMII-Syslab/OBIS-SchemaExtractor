package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaClass;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Classes given as literals (a classification property with literal values) that have the same text in different languages, against an
 * in-memory SPARQL endpoint: every literal is its own class, written with its language tag ("Person"@en), so the class queries find it.
 * Data: kind "Person"@en (x1, x2), "Person"@lv (x3), "Person" (x4, x5, x6; xsd:string); x1, x3, x4 -p-> y1 (Thing); z (Z) -q-> x1, x2, x3.
 * With -Dliteral.dump.dir=folder every scenario writes its classes, the source classes of p and its messages to a file, so that two builds
 * can be compared with a diff.
 */
class SchemaExtractorLiteralClassesTest {

    private static final String NS = "http://example.org/literal#";
    private static final String LANG_STRING = "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString";
    private static final String XSD_STRING = "http://www.w3.org/2001/XMLSchema#string";
    private static final String PERSON_EN = "\"Person\"@en";
    private static final String PERSON_LV = "\"Person\"@lv";
    private static final String PERSON = "\"Person\"^^<" + XSD_STRING + ">";

    private InMemorySparqlEndpoint endpoint;

    @BeforeEach
    void startEndpoint() throws Exception {
        endpoint = new InMemorySparqlEndpoint(buildData());
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.close();
    }

    // the three literals are three classes; a language tagged one has its tag in the full name and in the field language
    @Test
    void languageTaggedLiteralsAreSeparateClasses() {
        Schema schema = run("classes", request());

        assertThat(literalClasses(schema)).extracting(SchemaClass::getFullName, SchemaClass::getLocalName, SchemaClass::getLanguage,
                        SchemaClass::getDataType, SchemaClass::getInstanceCount)
                .containsExactly(tuple(PERSON_EN, "Person", "en", LANG_STRING, 2L), tuple(PERSON_LV, "Person", "lv", LANG_STRING, 1L),
                        tuple(PERSON, "Person", null, XSD_STRING, 3L));
        assertThat(clazz(schema, NS + "Thing").getLanguage()).isNull();
    }

    // the class queries use the full names, so they find the language tagged classes: incoming triples and the source classes of p
    @Test
    void classQueriesFindTheLanguageTaggedClasses() {
        Schema schema = run("class-queries", request());

        assertThat(literalClasses(schema)).extracting(SchemaClass::getFullName, SchemaClass::getIncomingTripleCount)
                .containsExactly(tuple(PERSON_EN, 2L), tuple(PERSON_LV, 1L), tuple(PERSON, 0L));
        assertThat(property(schema, "p").getSourceClasses()).extracting(SchemaPropertyLinkedClassDetails::getClassFullName,
                        SchemaPropertyLinkedClassDetails::getTripleCount)
                .containsExactlyInAnyOrder(tuple(PERSON_EN, 1L), tuple(PERSON_LV, 1L), tuple(PERSON, 1L));
        assertThat(property(schema, "q").getTargetClasses()).extracting(SchemaPropertyLinkedClassDetails::getClassFullName,
                        SchemaPropertyLinkedClassDetails::getTripleCount)
                .containsExactlyInAnyOrder(tuple(PERSON_EN, 2L), tuple(PERSON_LV, 1L));
    }

    // the grouped incoming triple query fails: the query of each class has the class in its text, with the language tag
    @Test
    void queryPerClassWritesTheLanguageTag() {
        endpoint.failWhen(query -> query.contains("?s ?p ?x") && query.contains("GROUP BY ?class"));

        Schema schema = run("query-per-class", request());

        assertThat(literalClasses(schema)).extracting(SchemaClass::getFullName, SchemaClass::getIncomingTripleCount)
                .containsExactly(tuple(PERSON_EN, 2L), tuple(PERSON_LV, 1L), tuple(PERSON, 0L));
        assertThat(endpoint.getExecutedQueries()).filteredOn(query -> query.contains("?s ?p ?x") && !query.contains("GROUP BY"))
                .anyMatch(query -> query.contains(PERSON_EN)).anyMatch(query -> query.contains(PERSON_LV)).anyMatch(query -> query.contains(PERSON));
    }

    // the statistics query gives only "Person"@en: the class list query adds "Person"@lv and "Person" (they have the same text)
    @Test
    void classListValidationAddsTheClassesWithTheSameText() {
        endpoint.respondWhen(SchemaExtractorLiteralClassesTest::isKindStatisticsQuery,
                "{ \"head\": { \"vars\": [ \"class\", \"instances\" ] }, \"results\": { \"bindings\": [ "
                        + "{ \"class\": { \"type\": \"literal\", \"xml:lang\": \"en\", \"value\": \"Person\" }, "
                        + "\"instances\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"2\" } } ] } }");
        SchemaExtractorRequestDto request = request();
        request.setValidateClassesList(true);

        Schema schema = run("validation", request);

        assertThat(literalClasses(schema)).extracting(SchemaClass::getFullName, SchemaClass::getInstanceCount)
                .containsExactly(tuple(PERSON_EN, 2L), tuple(PERSON_LV, 1L), tuple(PERSON, 3L));
        assertThat(schema.getMessages()).filteredOn(message -> "FIND_CLASSES".equals(message.getQueryName()))
                .extracting(SchemaExtractorMessage::getMessage, SchemaExtractorMessage::getExtra)
                .containsExactly(tuple("Found more classes than FIND_CLASSES_WITH_INSTANCE_COUNT", "count=2"));
    }

    // the distinct instance counts of the grouped query go to their own classes
    @Test
    void distinctInstanceCountsGoToTheirOwnClasses() {
        SchemaExtractorRequestDto request = request();
        request.setCalculateDistinctTriples(true);

        Schema schema = run("distinct", request);

        assertThat(literalClasses(schema)).extracting(SchemaClass::getFullName, SchemaClass::getDistinctInstances)
                .containsExactly(tuple(PERSON_EN, 2L), tuple(PERSON_LV, 1L), tuple(PERSON, 3L));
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

        Resource y1 = model.createResource(NS + "y1").addProperty(RDF.type, model.createResource(NS + "Thing"));
        Resource x1 = model.createResource(NS + "x1").addProperty(kind, "Person", "en").addProperty(p, y1);
        Resource x2 = model.createResource(NS + "x2").addProperty(kind, "Person", "en");
        Resource x3 = model.createResource(NS + "x3").addProperty(kind, "Person", "lv").addProperty(p, y1);
        model.createResource(NS + "x4").addProperty(kind, "Person").addProperty(p, y1);
        model.createResource(NS + "x5").addProperty(kind, "Person");
        model.createResource(NS + "x6").addProperty(kind, "Person");
        model.createResource(NS + "z").addProperty(RDF.type, model.createResource(NS + "Z")).addProperty(q, x1).addProperty(q, x2).addProperty(q, x3);
        return model;
    }

    // the class statistics query of the classification property kind (not the distinct variant, not the incoming triple query)
    private static boolean isKindStatisticsQuery(String query) {
        return query.contains("<" + NS + "kind> ?class") && query.contains("GROUP BY ?class") && !query.contains("DISTINCT")
                && !query.contains("?s ?p ?x");
    }

    // the literal classes, the language tagged ones first
    private static List<SchemaClass> literalClasses(Schema schema) {
        return schema.getClasses().stream().filter(clazz -> Boolean.TRUE.equals(clazz.getIsLiteral()))
                .sorted(Comparator.comparing(SchemaClass::getFullName)).toList();
    }

    private static SchemaClass clazz(Schema schema, String fullName) {
        return schema.getClasses().stream().filter(clazz -> fullName.equals(clazz.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("class not found: " + fullName));
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    // Writes the classes, the source and target classes of the properties and the messages, if -Dliteral.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("literal.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        for (SchemaClass clazz : schema.getClasses().stream().sorted(Comparator.comparing(SchemaClass::getFullName)).toList()) {
            lines.add("C " + clazz.getFullName() + " local=" + clazz.getLocalName() + " language=" + clazz.getLanguage() + " dataType=" + clazz.getDataType()
                    + " instances=" + clazz.getInstanceCount() + " distinct=" + clazz.getDistinctInstances() + " incoming=" + clazz.getIncomingTripleCount());
        }
        for (SchemaProperty property : schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).toList()) {
            List<String> links = new ArrayList<>();
            for (SchemaPropertyLinkedClassDetails source : property.getSourceClasses()) {
                links.add("S " + source.getClassFullName() + "=" + source.getTripleCount());
            }
            for (SchemaPropertyLinkedClassDetails target : property.getTargetClasses()) {
                links.add("T " + target.getClassFullName() + "=" + target.getTripleCount());
            }
            links.sort(null);
            lines.add("P " + property.getFullName() + " " + links);
        }
        for (SchemaExtractorMessage message : schema.getMessages()) {
            lines.add("M " + message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " " + message.getQueryName()
                    + " " + message.getMessage());
        }
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
