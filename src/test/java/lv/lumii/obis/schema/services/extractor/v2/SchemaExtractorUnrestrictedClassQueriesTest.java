package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaClass;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedPropertyDto;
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
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Class based class-to-property checks restricted by the property VALUES clause of the not handled properties: when such a query and its retry
 * both fail fast (here: the endpoint rejects every query with the clause), the query is read once more without the clause. Its answer also finds
 * the properties not in the property list (property list expansion).
 * Data: A (a1, a2), S (s1, s2, s3) and L (l0 .. l1000); the listed properties are rdf:type, p and q, extra is not listed:
 * a1 p, a1 extra, a2 q; s1 p, s1 extra, s2 p, s3 p, s3 extra; every l p, l0 .. l99 extra (all literal values).
 * The property based source class checks fail for the listed properties, so the class based checks are restricted to them.
 * With -Dunrestricted.dump.dir=folder every scenario writes its properties, class marks, messages and class queries to a file, so that two builds can be compared.
 */
class SchemaExtractorUnrestrictedClassQueriesTest {

    private static final String NS = "http://example.org/unr#";
    private static final String PROPERTY_VALUES = "VALUES ?property";
    private static final String PROPERTY_LIST_QUERY = "WHERE {?x ?property ?y} GROUP BY ?property";
    private static final int LARGE_CLASS_SIZE = 1001;
    private static final List<String> LISTED = List.of(RDF.type.getURI(), NS + "p", NS + "q");

    private InMemorySparqlEndpoint endpoint;

    @BeforeEach
    void startEndpoint() throws Exception {
        endpoint = new InMemorySparqlEndpoint(buildData());
        listOnly();
        failSourceClassChecks();
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.close();
    }

    // the full class queries with the property VALUES clause fail fast twice and are read without it: they find extra too (A 1, S 2, L 100)
    // and the classes keep their 7 (covered for any property)
    @Test
    void fullClassQueryIsRetriedWithoutPropertyValues() {
        endpoint.failWhen(query -> query.contains(PROPERTY_VALUES));

        Schema schema = run("full", request());

        assertThat(propertyNames(schema)).contains(NS + "extra");
        assertThat(source(schema, "extra", "A").getTripleCount()).isEqualTo(1L);
        assertThat(source(schema, "extra", "A").getTripleCountBase()).isNull();
        assertThat(source(schema, "extra", "S").getTripleCount()).isEqualTo(2L);
        assertThat(source(schema, "extra", "L").getTripleCount()).isEqualTo(100L);
        assertThat(source(schema, "p", "L").getTripleCount()).isEqualTo((long) LARGE_CLASS_SIZE);
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(clazz(schema, "S").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(clazz(schema, "L").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(classQueries("A", false)).isPositive();
    }

    // the full class queries of L fail with and without the clause; its LIMIT queries succeed only without it: extra and p get the LIMIT based counts
    @Test
    void limitQueryIsRetriedWithoutPropertyValues() {
        endpoint.failWhen(query -> query.contains(PROPERTY_VALUES));
        endpoint.failWhen(query -> query.contains("<" + NS + "L>") && query.contains("?property") && !query.contains("LIMIT"));

        Schema schema = run("limit", request());

        assertThat(source(schema, "extra", "L").getTripleCount()).isPositive();
        assertThat(source(schema, "extra", "L").getTripleCountBase()).isEqualTo(1000L);
        assertThat(source(schema, "p", "L").getTripleCountBase()).isEqualTo(1000L);
        assertThat(clazz(schema, "L").getOutgoingLimit()).isEqualTo(1000L);
    }

    // the full class and LIMIT queries of L fail with and without the clause; the sample of 1000 instances is read only without it
    @Test
    void instanceSampleIsRetriedWithoutPropertyValues() {
        endpoint.failWhen(query -> query.contains(PROPERTY_VALUES));
        endpoint.failWhen(query -> query.contains("<" + NS + "L>") && query.contains("?property"));

        Schema schema = run("sample", request());

        assertThat(source(schema, "extra", "L").getTripleCount()).isPositive();
        assertThat(source(schema, "extra", "L").getTripleCountBase()).isEqualTo(1000L);
        assertThat(source(schema, "p", "L").getTripleCountBase()).isEqualTo(1000L);
        assertThat(clazz(schema, "L").getOutgoingLimit()).isEqualTo(1000L);
    }

    // the class queries of S fail; of its instance batches, s3 is answered with the clause, s1 only without it and s2 not at all:
    // p has the count of s1 and s3 (base 2), extra only that of s1 (base 1, the instances checked without the clause)
    @Test
    void instanceBatchesCountNewPropertiesOnlyFromAnswersWithoutPropertyValues() {
        endpoint.failWhen(query -> query.contains("<" + NS + "S>") && query.contains("?property"));
        endpoint.failWhen(query -> query.contains(PROPERTY_VALUES) && (query.contains("<" + NS + "s1>") || query.contains("<" + NS + "s2>")));
        endpoint.failWhen(query -> !query.contains(PROPERTY_VALUES) && query.contains("?property") && query.contains("<" + NS + "s2>"));

        Schema schema = run("batches", request());

        assertThat(source(schema, "extra", "S").getTripleCount()).isEqualTo(1L);
        assertThat(source(schema, "extra", "S").getTripleCountBase()).isEqualTo(1L);
        assertThat(source(schema, "p", "S").getTripleCount()).isEqualTo(2L);
        assertThat(source(schema, "p", "S").getTripleCountBase()).isEqualTo(2L);
        // the classes answered with the clause find extra only if it is in their answers without the clause
        assertThat(findSource(schema, "extra", "A")).isEmpty();
    }

    // as limitQueryIsRetriedWithoutPropertyValues, with K and the second class-to-property pass for extra
    @Test
    void limitCoverageIsReusedByTheSecondPass() throws Exception {
        // K (k0 .. k1000, only p): covered by the LIMIT query without the clause (4), without extra; its pair check for extra fails
        Model model = buildData();
        Resource classK = model.createResource(NS + "K");
        for (int i = 0; i < LARGE_CLASS_SIZE; i++) {
            model.createResource(NS + "k" + i).addProperty(RDF.type, classK).addProperty(model.createProperty(NS + "p"), "v");
        }
        endpoint.close();
        endpoint = new InMemorySparqlEndpoint(model);
        listOnly();
        failSourceClassChecks();
        endpoint.failWhen(query -> query.contains(PROPERTY_VALUES));
        endpoint.failWhen(query -> (query.contains("<" + NS + "L>") || query.contains("<" + NS + "K>")) && query.contains("?property") && !query.contains("LIMIT"));
        failPairCheck("K", "extra");
        SchemaExtractorRequestDto request = request();
        request.setCheckClassPropertyRelationsForNewProperties(true);

        Schema schema = run("limit-second-pass", request);

        assertThat(source(schema, "extra", "L").getTripleCountBase()).isEqualTo(1000L);
        assertThat(findSource(schema, "extra", "K")).isEmpty();
        // the failed pair (K, extra) leaves K and extra with the coverage of the LIMIT answers (every class is covered at least by 4)
        assertThat(clazz(schema, "K").getOutgoingPropertiesOK()).isEqualTo(4);
        assertThat(property(schema, "extra").getSourceClassesOK()).isEqualTo(4);
        assertThat(clazz(schema, "L").getOutgoingPropertiesOK()).isEqualTo(7);
    }

    // with the included properties the clause is not left out
    @Test
    void includedPropertiesAreNotRetriedWithoutPropertyValues() {
        endpoint.failWhen(query -> query.contains(PROPERTY_VALUES));
        SchemaExtractorRequestDto request = request();
        for (String propertyName : LISTED) {
            request.getIncludedProperties().add(new SchemaExtractorRequestedPropertyDto(propertyName));
        }

        Schema schema = run("included", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(LISTED);
        assertThat(classQueries("A", true)).isPositive();
        assertThat(classQueries("A", false)).isZero();
    }

    // the first attempt of the full class query of A fails after 15 s: the query is not read without the clause (its instance batches are)
    @Test
    void slowFailureIsNotRetriedWithoutPropertyValues() {
        endpoint.failWhen(query -> query.contains(PROPERTY_VALUES));
        endpoint.delaysWhen(query -> isFullClassQuery(query, "A") && query.contains(PROPERTY_VALUES), 15_500L, 0L);

        Schema schema = run("slow", request());

        assertThat(endpoint.getExecutedQueries().stream().filter(query -> isFullClassQuery(query, "A") && !query.contains(PROPERTY_VALUES)).count()).isZero();
        assertThat(source(schema, "extra", "A").getTripleCount()).isEqualTo(1L);
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    // the property list query answers only the LISTED properties
    private void listOnly() {
        StringBuilder bindings = new StringBuilder();
        for (String propertyName : LISTED) {
            if (bindings.length() > 0) {
                bindings.append(',');
            }
            bindings.append("{\"property\":{\"type\":\"uri\",\"value\":\"").append(propertyName)
                    .append("\"},\"instances\":{\"type\":\"literal\",\"datatype\":\"http://www.w3.org/2001/XMLSchema#integer\",\"value\":\"1\"}}");
        }
        endpoint.respondWhen(query -> query.contains(PROPERTY_LIST_QUERY),
                "{\"head\":{\"vars\":[\"property\",\"instances\"]},\"results\":{\"bindings\":[" + bindings + "]}}");
    }

    // the property based source class checks (also their instance based backups) fail, as in SchemaExtractorPropertyListExpansionTest
    private void failSourceClassChecks() {
        Pattern sourceCheck = Pattern.compile("(\\?x|<" + Pattern.quote(NS) + "[a-z0-9]+>) <" + Pattern.quote(RDF.type.getURI()) + "> \\?class");
        endpoint.failWhen(query -> query.contains("> ?y") && sourceCheck.matcher(query).find() && !query.contains("isLiteral"));
        Pattern subjectList = Pattern.compile("SELECT (DISTINCT )?\\?x( \\(COUNT\\([^)]*\\) (as|AS) \\?instances\\))? WHERE \\{ \\?x <[^>]+> \\?y ?\\. \\}");
        endpoint.failWhen(query -> subjectList.matcher(query).find());
    }

    // the individual check of the class as a source of the property fails
    private void failPairCheck(String className, String propertyName) {
        endpoint.failWhen(query -> query.contains("<" + NS + className + ">") && query.contains("<" + NS + propertyName + ">") && query.contains("LIMIT 1")
                && query.startsWith("SELECT ?x WHERE"));
    }

    // the full (not LIMIT, not instance based) class query of the outgoing properties of the class
    private static boolean isFullClassQuery(String query, String className) {
        return query.contains("<" + NS + className + ">") && query.contains("?x ?property ?y") && !query.contains("LIMIT") && !query.contains("VALUES ?x");
    }

    // the executed class based outgoing property queries of the class, with or without the property VALUES clause
    private long classQueries(String className, boolean withPropertyValues) {
        return endpoint.getExecutedQueries().stream().filter(query -> isFullClassQuery(query, className) && query.contains(PROPERTY_VALUES) == withPropertyValues).count();
    }

    private static List<String> propertyNames(Schema schema) {
        return schema.getProperties().stream().map(SchemaProperty::getFullName).toList();
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> property.getFullName().equals(NS + localName)).findFirst().orElseThrow();
    }

    private static SchemaClass clazz(Schema schema, String localName) {
        return schema.getClasses().stream().filter(clazz -> clazz.getFullName().equals(NS + localName)).findFirst().orElseThrow();
    }

    private static Optional<SchemaPropertyLinkedClassDetails> findSource(Schema schema, String propertyName, String className) {
        return schema.getProperties().stream().filter(property -> property.getFullName().equals(NS + propertyName)).findFirst()
                .flatMap(property -> property.getSourceClasses().stream().filter(linkedClass -> linkedClass.getClassFullName().equals(NS + className)).findFirst());
    }

    private static SchemaPropertyLinkedClassDetails source(Schema schema, String propertyName, String className) {
        return property(schema, propertyName).getSourceClasses().stream().filter(linkedClass -> linkedClass.getClassFullName().equals(NS + className))
                .findFirst().orElseThrow();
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
        request.setIncludeDistinctSubjectsAndObjects(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.propertyLevel);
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
        Resource classS = model.createResource(NS + "S");
        Resource classL = model.createResource(NS + "L");
        Property p = model.createProperty(NS + "p");
        Property q = model.createProperty(NS + "q");
        Property extra = model.createProperty(NS + "extra");
        model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, "v").addProperty(extra, "e");
        model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(q, "w");
        model.createResource(NS + "s1").addProperty(RDF.type, classS).addProperty(p, "v").addProperty(extra, "e");
        model.createResource(NS + "s2").addProperty(RDF.type, classS).addProperty(p, "v");
        model.createResource(NS + "s3").addProperty(RDF.type, classS).addProperty(p, "v").addProperty(extra, "e");
        for (int i = 0; i < LARGE_CLASS_SIZE; i++) {
            Resource instance = model.createResource(NS + "l" + i).addProperty(RDF.type, classL).addProperty(p, "v");
            if (i < 100) {
                instance.addProperty(extra, "e");
            }
        }
        return model;
    }

    // Writes the properties (with their source classes), the class marks, the messages and the class based queries (without instance lists),
    // if -Dunrestricted.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("unrestricted.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        for (SchemaProperty property : schema.getProperties()) {
            lines.add("property " + property.getFullName() + " triples=" + property.getTripleCount() + " sourceOK=" + property.getSourceClassesOK()
                    + " targetOK=" + property.getTargetClassesOK());
            property.getSourceClasses().forEach(c -> lines.add("source " + property.getFullName() + " " + c.getClassFullName() + " " + c.getTripleCount() + "/" + c.getTripleCountBase()));
        }
        schema.getClasses().forEach(c -> lines.add("class " + c.getFullName() + " outOK=" + c.getOutgoingPropertiesOK() + " inOK=" + c.getIncomingPropertiesOK()
                + " outLimit=" + c.getOutgoingLimit()));
        schema.getMessages().forEach(m -> lines.add("message " + m.getMessageLevel() + " " + m.getFunctionalityType() + " " + m.getEntity() + " " + m.getRelatedEntity()
                + " " + m.getQueryName() + " " + m.getMessage()));
        List<String> queries = endpoint.getExecutedQueries().stream().filter(query -> query.contains("?property") && !query.contains("VALUES ?x"))
                .map(query -> "query " + query.replaceAll("\\s+", " ")).sorted().collect(Collectors.toList());
        try {
            Files.createDirectories(Path.of(folder));
            List<String> sorted = lines.stream().sorted().collect(Collectors.toList());
            sorted.addAll(queries);
            Files.write(Path.of(folder, scenario + ".txt"), sorted, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
