package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.DataType;
import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaClass;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorClassNodeInfo;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorPropertyNodeInfo;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.FunctionalityType.DATATYPE;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.MESSAGE;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Data types of the property objects and their backup queries against an in-memory SPARQL endpoint.
 * Data: A (a1..a1500) and C (c1..c10); every a has one integer value of d, every c one string value of d (1510 triples of d).
 * A failed data type query is repeated with the sample limits 1M, 100K, 10K, 1K that are below the limit asked and not above the limit cap
 * (the property triple count; in a source class the estimated source triple count); the first successful one gives the data types with its limit
 * as the base and a NOTE names the smallest failed query; if none succeeds, a MESSAGE "Data types for property objects not found" names it.
 * The language tag query runs with the limit of the successful data type query and has no backup.
 * With -Ddatatypes.dump.dir=folder every scenario writes its data types and messages to a file, so that two builds can be compared.
 */
class SchemaExtractorDataTypesTest {

    private static final String NS = "http://example.org/dt#";
    private static final String NOT_FOUND = "Data types for property objects not found";
    private static final Pattern LIMIT = Pattern.compile("LIMIT\\s+(\\d+)");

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
    void healthyEndpointGivesExactDataTypes() {
        Schema schema = run("healthy", request(null));

        assertThat(property(schema).getDataTypes()).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactlyInAnyOrder(tuple("xsd:long", 1500L, null), tuple("xsd:string", 10L, null));
        assertThat(dataTypes(source(schema, "A"))).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactly(tuple("xsd:long", 1500L, null));
        assertThat(dataTypes(source(schema, "C"))).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactly(tuple("xsd:string", 10L, null));
        assertThat(dataTypeMessages(schema)).isEmpty();
    }

    // the queries without a limit fail: d (1510 triples) and A (1500) get the data types of 1000 triples and a NOTE with the failed query;
    // C (10 instances, so at most 10 triples by the class size) has no backup below its cap: a MESSAGE and no data types
    @Test
    void failedFullQueryIsRepeatedWithTheLimitsUnderTheCap() {
        endpoint.failWhen(query -> isDataTypeQuery(query) && limit(query) == null);

        Schema schema = run("full-fails", request(null));

        // the 1000 triples of the sample can be of both data types
        assertThat(property(schema).getDataTypes()).isNotEmpty().allMatch(dataType -> dataType.getTripleCountBase() == 1000L);
        assertThat(sum(property(schema).getDataTypes())).isEqualTo(1000L);
        assertThat(dataTypes(source(schema, "A"))).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactly(tuple("xsd:long", 1000L, 1000L));
        assertThat(dataTypes(source(schema, "C"))).isEmpty();
        assertThat(dataTypeMessages(schema)).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getRelatedEntity,
                        SchemaExtractorMessage::getQueryName, SchemaExtractorMessage::getMessage)
                .containsExactlyInAnyOrder(tuple(NOTE, null, "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT", null),
                        tuple(NOTE, NS + "A", "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE", null),
                        tuple(MESSAGE, NS + "C", "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE", NOT_FOUND));
        assertThat(dataTypeQueryLimits(null)).containsExactly("-", "1000");
        assertThat(dataTypeQueryLimits(NS + "A")).containsExactly("-", "1000");
        assertThat(dataTypeQueryLimits(NS + "C")).containsExactly("-");
    }

    // every data type query fails: the MESSAGE names the smallest failed query
    @Test
    void withoutASuccessfulQueryTheSmallestFailedQueryIsReported() {
        endpoint.failWhen(SchemaExtractorDataTypesTest::isDataTypeQuery);

        Schema schema = run("all-fail", request(null));

        assertThat(property(schema).getDataTypes()).isEmpty();
        assertThat(dataTypes(source(schema, "A"))).isEmpty();
        assertThat(dataTypes(source(schema, "C"))).isEmpty();
        assertThat(dataTypeMessages(schema)).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getRelatedEntity,
                        SchemaExtractorMessage::getQueryName, message -> limit(message.getQuery()), SchemaExtractorMessage::getMessage)
                .containsExactlyInAnyOrder(tuple(MESSAGE, null, "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_WITH_LIMITS", "1000", NOT_FOUND),
                        tuple(MESSAGE, NS + "A", "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_WITH_LIMITS", "1000", NOT_FOUND),
                        tuple(MESSAGE, NS + "C", "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE", null, NOT_FOUND));
    }

    // sampleLimitForDataTypeCalculation 1200 (below the 1510 literals of d): the limited query is asked first; it fails, the next lower limit 1000 works;
    // for C the cap (10) is below the limit asked, so the exact query is asked (before #514 it was limited to 1200)
    @Test
    void failedLimitedQueryIsRepeatedWithTheLowerLimits() {
        endpoint.failWhen(query -> isDataTypeQuery(query) && limit(query) != null && Long.parseLong(limit(query)) > 1000);

        Schema schema = run("limit-1200-fails", request(1200L));

        assertThat(sum(property(schema).getDataTypes())).isEqualTo(1000L);
        assertThat(property(schema).getDataTypes()).isNotEmpty().allMatch(dataType -> dataType.getTripleCountBase() == 1000L);
        assertThat(dataTypes(source(schema, "A"))).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactly(tuple("xsd:long", 1000L, 1000L));
        assertThat(dataTypes(source(schema, "C"))).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactly(tuple("xsd:string", 10L, null));
        assertThat(dataTypeMessages(schema)).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getRelatedEntity,
                        SchemaExtractorMessage::getQueryName, message -> limit(message.getQuery()))
                .containsExactlyInAnyOrder(tuple(NOTE, null, "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_WITH_LIMITS", "1200"),
                        tuple(NOTE, NS + "A", "FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_WITH_LIMITS", "1200"));
        assertThat(dataTypeQueryLimits(null)).containsExactly("1200", "1000");
        assertThat(dataTypeQueryLimits(NS + "A")).containsExactly("1200", "1000");
        assertThat(dataTypeQueryLimits(NS + "C")).containsExactly("-");
    }

    // the data type query reports values without a data type: the language tag query runs with the limit of the successful data type query;
    // if it fails, a NOTE names it and the data types found stay
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void languageTagQueryUsesTheSuccessfulLimit(boolean languageTagQueryFails) {
        endpoint.failWhen(query -> isDataTypeQuery(query) && limit(query) == null);
        endpoint.respondWhen(SchemaExtractorDataTypesTest::isDataTypeQuery, "{\"head\":{\"vars\":[\"dataType\",\"instances\"]},\"results\":{\"bindings\":["
                + "{\"dataType\":{\"type\":\"uri\",\"value\":\"http://www.w3.org/2001/XMLSchema#integer\"},\"instances\":{\"type\":\"literal\",\"value\":\"993\"}},"
                + "{\"instances\":{\"type\":\"literal\",\"value\":\"7\"}}]}}");
        if (languageTagQueryFails) {
            endpoint.failWhen(SchemaExtractorDataTypesTest::isLanguageTagQuery);
        } else {
            endpoint.respondWhen(SchemaExtractorDataTypesTest::isLanguageTagQuery,
                    "{\"head\":{\"vars\":[\"instances\"]},\"results\":{\"bindings\":[{\"instances\":{\"type\":\"literal\",\"value\":\"7\"}}]}}");
        }

        Schema schema = run("language-tags-" + (languageTagQueryFails ? "fail" : "work"), request(null));

        List<String> languageTagQueries = endpoint.getExecutedQueries().stream().filter(query -> isLanguageTagQuery(query) && query.contains("<" + NS + "d>"))
                .filter(query -> !query.contains(NS + "C")).toList();
        assertThat(languageTagQueries).isNotEmpty().allMatch(query -> "1000".equals(limit(query)));
        List<org.assertj.core.groups.Tuple> expected = new ArrayList<>(List.of(tuple("xsd:integer", 993L, 1000L)));
        if (!languageTagQueryFails) {
            expected.add(tuple("rdf:langString", 7L, 1000L));
        }
        assertThat(property(schema).getDataTypes()).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactlyElementsOf(expected);
        assertThat(dataTypes(source(schema, "A"))).extracting(DataType::getDataType, DataType::getTripleCount, DataType::getTripleCountBase)
                .containsExactlyElementsOf(expected);
        assertThat(dataTypeMessages(schema)).filteredOn(message -> message.getQueryName().contains("LANG_STRING"))
                .extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getRelatedEntity, SchemaExtractorMessage::getQueryName)
                .containsExactlyInAnyOrderElementsOf(languageTagQueryFails
                        ? List.of(tuple(NOTE, null, "FIND_PROPERTY_DATA_TYPE_LANG_STRING_WITH_LIMITS"), tuple(NOTE, NS + "A", "FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE_WITH_LIMITS"))
                        : List.of());
    }

    // The limit cap of a source class: the source triple count extrapolated to the property (property triple count x source triple count / count base,
    // at most the property triple count) if the source count is limit based, otherwise the smaller of the property triple count and the class
    // instance count (the known one); every data type query fails, so the limits tried show the cap. "-" is the query without a limit.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            // sample limit; property triples; source triples; source count base; class instances; other classification property; limits tried
            ";1510;300;1000;1500;false;-",                                   // cap 453
            ";20000;600;1000;5;false;-,10000,1000",                          // cap 12000: the extrapolation, not the class size
            ";20000000;900;1000;;false;-,1000000,100000,10000,1000",         // cap 18M
            ";5000;2000;1000;;false;-,1000",                                 // 10000, at most the property triple count 5000
            ";20000;600;;50000;false;-,10000,1000",                          // exact source count: min(20000, 50000)
            ";20000;600;;1500;false;-,1000",                                 // min(20000, 1500)
            ";20000;600;;1500;true;-,10000,1000",                            // the class with another classification property is not used
            ";;600;1000;15000;false;-,10000,1000",                           // no property triple count: the class size
            ";15000;;;;false;-,10000,1000",                                  // no class size: the property triple count
            ";;;;;false;-,1000000,100000,10000,1000",                        // no cap
            "100000;20000;600;1000;;false;-,10000,1000",                     // the limit asked is above the cap 12000: the exact query first
            "100000;20000000;900;1000;;false;100000,10000,1000"})            // the limit asked is under the cap 18M: the limits below it
    void sourceClassLimitCap(Long sampleLimit, Long propertyTriples, Long sourceTriples, Long sourceCountBase, Long classInstances,
                             boolean otherClassificationProperty, String limitsTried) {
        endpoint.failWhen(SchemaExtractorDataTypesTest::isDataTypeQuery);
        Schema schema = new Schema();
        if (classInstances != null) {
            SchemaClass clazz = new SchemaClass();
            clazz.setFullName(NS + "A");
            clazz.setClassificationProperty(otherClassificationProperty ? NS + "kind" : RDF.type.getURI());
            clazz.setInstanceCount(classInstances);
            schema.getClasses().add(clazz);
        }
        SchemaExtractorPropertyNodeInfo property = new SchemaExtractorPropertyNodeInfo();
        property.setPropertyName(NS + "d");
        property.setTripleCount(propertyTriples);
        SchemaExtractorClassNodeInfo sourceClass = new SchemaExtractorClassNodeInfo(NS + "A", sourceTriples, RDF.type.getURI(), false);
        sourceClass.setTripleCountBase(sourceCountBase);
        property.getSourceClasses().add(sourceClass);

        extractor().determinePropertySourceDataTypes(schema, property, request(sampleLimit), 1);

        assertThat(dataTypeQueryLimits(NS + "A")).containsExactly(limitsTried.split(","));
        assertThat(schema.getMessages()).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getMessage)
                .containsExactly(tuple(MESSAGE, NOT_FOUND));
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        Schema schema = extractor().extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    private static SchemaExtractor extractor() {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        return extractor;
    }

    private static boolean isDataTypeQuery(String query) {
        return query.contains("datatype(?value)");
    }

    private static boolean isLanguageTagQuery(String query) {
        return query.contains("lang(?value)");
    }

    private static String limit(String query) {
        Matcher matcher = LIMIT.matcher(query);
        return matcher.find() ? matcher.group(1) : null;
    }

    // the limits of the data type queries asked for the property (sourceClass null) or in a source class, in order, each once ("-" without a limit)
    private List<String> dataTypeQueryLimits(String sourceClass) {
        return endpoint.getExecutedQueries().stream().filter(query -> isDataTypeQuery(query) && query.contains("<" + NS + "d>"))
                .filter(query -> sourceClass == null ? !query.contains(RDF.type.getURI()) : query.contains("<" + sourceClass + ">"))
                .map(query -> limit(query) == null ? "-" : limit(query)).distinct().toList();
    }

    // a class link without data types has none in the schema (null)
    private static List<DataType> dataTypes(SchemaPropertyLinkedClassDetails link) {
        return link.getDataTypes() == null ? List.of() : link.getDataTypes();
    }

    private static long sum(List<DataType> dataTypes) {
        return dataTypes.stream().mapToLong(DataType::getTripleCount).sum();
    }

    private static List<SchemaExtractorMessage> dataTypeMessages(Schema schema) {
        return schema.getMessages().stream().filter(message -> message.getFunctionalityType() == DATATYPE && (NS + "d").equals(message.getEntity())).toList();
    }

    private SchemaExtractorRequestDto request(Long sampleLimit) {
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
        request.setCalculateDataTypes(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.propertyLevelAndClassContext);
        request.setSampleLimitForDataTypeCalculation(sampleLimit);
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
        Property d = model.createProperty(NS + "d");
        for (int i = 1; i <= 1500; i++) {
            model.createResource(NS + "a" + i).addProperty(RDF.type, classA).addLiteral(d, (long) i);
        }
        for (int i = 1; i <= 10; i++) {
            model.createResource(NS + "c" + i).addProperty(RDF.type, classC).addProperty(d, "c" + i);
        }
        return model;
    }

    private static SchemaProperty property(Schema schema) {
        return schema.getProperties().stream().filter(property -> (NS + "d").equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property d not found"));
    }

    private static SchemaPropertyLinkedClassDetails source(Schema schema, String localName) {
        return property(schema).getSourceClasses().stream().filter(link -> (NS + localName).equals(link.getClassFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("source class not found: " + localName));
    }

    // Writes the data types and the messages, if -Ddatatypes.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("datatypes.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).forEach(property -> {
            property.getDataTypes().forEach(dataType -> lines.add(property.getFullName() + " " + dataType.getDataType() + " " + dataType.getTripleCount()
                    + "/" + dataType.getTripleCountBase()));
            property.getSourceClasses().forEach(link -> dataTypes(link).forEach(dataType -> lines.add("    source " + link.getClassFullName() + " "
                    + dataType.getDataType() + " " + dataType.getTripleCount() + "/" + dataType.getTripleCountBase())));
        });
        schema.getMessages().stream().map(message -> message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " "
                + message.getRelatedEntity() + " " + message.getQueryName() + " " + limit(String.valueOf(message.getQuery())) + " " + message.getMessage())
                .sorted().forEach(lines::add);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
