package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaClass;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedClassDetails;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedPropertyDetails;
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
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Property list expansion against an in-memory SPARQL endpoint: a property list read from the endpoint is extended by the properties found
 * by the class based class-to-property checks without VALUES and by the property-property relation discovery; the added properties get a second
 * class-to-property pass only with checkClassPropertyRelationsForNewProperties.
 * Data: A (a1, a2) and B (b1); a1 has d1 .. d10 (literals) and a1 -link-> b1; b1 -extra-> "e"; u1 (no class) -ref-> a1, u1 -hidden-> u4,
 * u4 (no class) -deep-> "d". The property list answer is replaced by a list without extra, hidden and deep (LISTED), so:
 * extra is found by the class based check of B (if it runs without VALUES) or as a follower of link; hidden as a common subject property of ref;
 * deep only as a follower of hidden (a property found by the discovery).
 * With -Dexpansion.dump.dir=folder every scenario writes its properties, class marks and messages to a file, so that two builds can be compared.
 */
class SchemaExtractorPropertyListExpansionTest {

    private static final String NS = "http://example.org/exp#";
    private static final String MARKER = "FAIL_";
    private static final String PROPERTY_LIST_QUERY = "WHERE {?x ?property ?y} GROUP BY ?property";
    private static final List<String> DATA = List.of("d1", "d2", "d3", "d4", "d5", "d6", "d7", "d8", "d9", "d10");
    private static final List<String> LISTED = listed();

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

    // the property list query finds every property: nothing is added, the classes keep their marks
    @Test
    void completePropertyListIsNotExpanded() {
        Schema schema = run("healthy", request(true));

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(all());
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(clazz(schema, "A").getIncomingPropertiesOK()).isEqualTo(7);
        assertThat(property(schema, "extra").getSourceClassesOK()).isEqualTo(7);
        assertThat(linkedClass(property(schema, "extra").getSourceClasses(), "B").getDataTripleCount()).isEqualTo(1L);
    }

    // the property-property discovery adds hidden (common subject of ref), extra (follower of link) and deep (follower of hidden, found by the discovery);
    // without the second pass they have no class links (the first pass had no class based checks), and the classes lose their 7
    @Test
    void propertyRelationDiscoveryAddsPropertiesUntilNoNewOneIsFound() {
        listOnly();

        Schema schema = run("pp-discovery", request(true));

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(all());
        assertThat(property(schema, "hidden").getTripleCount()).isEqualTo(1L);
        assertThat(property(schema, "deep").getTripleCount()).isEqualTo(1L);
        assertThat(relatedNames(property(schema, "ref").getOutgoingProperties())).contains(NS + "hidden");
        assertThat(relatedNames(property(schema, "hidden").getFollowers())).containsExactly(NS + "deep");
        assertThat(relatedNames(property(schema, "link").getFollowers())).contains(NS + "extra");
        // the pairs are resolved over the whole list: deep is a common subject property of itself only
        assertThat(relatedNames(property(schema, "deep").getOutgoingProperties())).containsExactly(NS + "deep");
        assertThat(property(schema, "deep").getHasOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(property(schema, "extra").getSourceClasses()).isEmpty();
        assertThat(property(schema, "extra").getSourceClassesOK()).isNull();
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isNull();
        assertThat(clazz(schema, "B").getOutgoingPropertiesOK()).isNull();
        // hidden can have non-literal objects: the incoming property lists are not complete either
        assertThat(clazz(schema, "A").getIncomingPropertiesOK()).isNull();
    }

    // with checkClassPropertyRelationsForNewProperties the added properties get the class-to-property checks and the class context enrichment
    @Test
    void secondClassPassChecksTheAddedProperties() {
        listOnly();
        SchemaExtractorRequestDto request = request(true);
        request.setCheckClassPropertyRelationsForNewProperties(true);

        Schema schema = run("pp-discovery-second-pass", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(all());
        assertThat(property(schema, "extra").getSourceClassesOK()).isEqualTo(7);
        assertThat(linkedClass(property(schema, "extra").getSourceClasses(), "B").getTripleCount()).isEqualTo(1L);
        assertThat(linkedClass(property(schema, "extra").getSourceClasses(), "B").getDataTripleCount()).isEqualTo(1L);
        assertThat(property(schema, "hidden").getSourceClasses()).isEmpty();
        assertThat(property(schema, "hidden").getSourceClassesOK()).isEqualTo(7);
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(clazz(schema, "B").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(clazz(schema, "A").getIncomingPropertiesOK()).isEqualTo(7);
    }

    // the property based source class checks fail for all 13 listed properties: the class based checks run without VALUES and find extra at B;
    // extra keeps this link (without the class context enrichment); B and A were covered by their full class based checks and keep their 7
    @Test
    void classBasedChecksWithoutValuesAddProperties() {
        listOnly();
        failSourceClassChecks();

        Schema schema = run("cp-discovery", request(false));

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(withExtra());
        SchemaPropertyLinkedClassDetails b = linkedClass(property(schema, "extra").getSourceClasses(), "B");
        assertThat(b.getTripleCount()).isEqualTo(1L);
        assertThat(b.getDataTripleCount()).isNull();
        assertThat(linkedClass(property(schema, "d1").getSourceClasses(), "A").getDataTripleCount()).isEqualTo(1L);
        assertThat(property(schema, "extra").getSourceClassesOK()).isNull();
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(clazz(schema, "B").getOutgoingPropertiesOK()).isEqualTo(7);
    }

    // the class based checks of A fail too (A is resolved by the pair checks): A was not covered for other properties and loses its 7
    @Test
    void classNotCoveredByTheClassBasedChecksLosesItsMark() {
        listOnly();
        failSourceClassChecks();
        failClassBasedChecksOfA();

        Schema schema = run("cp-discovery-uncovered", request(false));

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(withExtra());
        assertThat(linkedClass(property(schema, "extra").getSourceClasses(), "B").getTripleCount()).isEqualTo(1L);
        assertThat(property(schema, "d1").getSourceClassesOK()).isEqualTo(7);
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isNull();
        assertThat(clazz(schema, "B").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(pairChecks("A", "extra")).isZero();
    }

    // the second pass checks the pair (A, extra) individually (A was not covered), not (B, extra) (B was covered and found the link)
    @Test
    void secondClassPassChecksThePairsOfUncoveredClasses() {
        listOnly();
        failSourceClassChecks();
        failClassBasedChecksOfA();
        SchemaExtractorRequestDto request = request(false);
        request.setCheckClassPropertyRelationsForNewProperties(true);

        Schema schema = run("cp-discovery-second-pass", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(withExtra());
        assertThat(pairChecks("A", "extra")).isEqualTo(1);
        assertThat(pairChecks("B", "extra")).isZero();
        SchemaPropertyLinkedClassDetails b = linkedClass(property(schema, "extra").getSourceClasses(), "B");
        assertThat(b.getTripleCount()).isEqualTo(1L);
        assertThat(b.getDataTripleCount()).isEqualTo(1L);
        assertThat(property(schema, "extra").getSourceClasses()).hasSize(1);
        assertThat(property(schema, "extra").getSourceClassesOK()).isEqualTo(7);
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
        assertThat(clazz(schema, "B").getOutgoingPropertiesOK()).isEqualTo(7);
    }

    // the console shows the discovery rounds: the listed properties, then the properties found by them (extra: hidden, extra),
    // then the properties found by those (extra(2): deep); the procedures of the second class-to-property pass have the prefix "Extra CP analysis: "
    // (the first pass resolves every class-property pair by the property based check, so it has no individual pair checks)
    @Test
    void consoleShowsTheDiscoveryRoundsAndTheSecondClassPass() {
        listOnly();
        SchemaExtractorRequestDto request = request(true);
        request.setCheckClassPropertyRelationsForNewProperties(true);

        List<String> lines;
        try (ExtractorConsoleCapture console = new ExtractorConsoleCapture()) {
            run("console-rounds", request);
            lines = console.lines();
        }

        List<String> expected = new ArrayList<>();
        for (int position = 1; position <= LISTED.size(); position++) {
            expected.add("test - determinePropertyFollowers " + position + " of " + LISTED.size());
        }
        expected.addAll(List.of("test - determinePropertyFollowers extra 1 of 2", "test - determinePropertyFollowers extra 2 of 2",
                "test - determinePropertyFollowers extra(2) 1 of 1"));
        assertThat(lines).filteredOn(line -> line.startsWith("test - determinePropertyFollowers "))
                .extracting(line -> line.substring(0, line.indexOf(" ["))).containsExactlyElementsOf(expected);
        assertThat(lines).contains("test - determinePropertyOutgoingProperties extra(2) 1 of 1 [" + NS + "deep]",
                "test - determinePropertyIncomingProperties extra(2) 1 of 1 [" + NS + "deep]");
        assertThat(lines).filteredOn(line -> line.contains("directSourceClassCheckForProperties") || line.contains("checkIndividualClassToPropertyPairs"))
                .containsExactly("test - directSourceClassCheckForProperties",
                        "test - Extra CP analysis: directSourceClassCheckForProperties", "test - Extra CP analysis: checkIndividualClassToPropertyPairs");
    }

    // a property list from the request is not expanded
    @Test
    void includedPropertiesAreNotExpanded() {
        SchemaExtractorRequestDto request = request(true);
        for (String propertyName : LISTED) {
            request.getIncludedProperties().add(new SchemaExtractorRequestedPropertyDto(propertyName));
        }

        Schema schema = run("included", request);

        assertThat(propertyNames(schema)).containsExactlyInAnyOrderElementsOf(LISTED);
        assertThat(relatedNames(property(schema, "ref").getOutgoingProperties())).doesNotContain(NS + "hidden");
        assertThat(clazz(schema, "A").getOutgoingPropertiesOK()).isEqualTo(7);
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        return schema;
    }

    // the property list query answers the LISTED properties with their triple counts
    private void listOnly() {
        StringBuilder bindings = new StringBuilder();
        for (String propertyName : LISTED) {
            long count = propertyName.equals(RDF.type.getURI()) ? 3 : 1;
            if (bindings.length() > 0) {
                bindings.append(',');
            }
            bindings.append("{\"property\":{\"type\":\"uri\",\"value\":\"").append(propertyName)
                    .append("\"},\"instances\":{\"type\":\"literal\",\"datatype\":\"http://www.w3.org/2001/XMLSchema#integer\",\"value\":\"")
                    .append(count).append("\"}}");
        }
        endpoint.respondWhen(query -> query.contains(PROPERTY_LIST_QUERY),
                "{\"head\":{\"vars\":[\"property\",\"instances\"]},\"results\":{\"bindings\":[" + bindings + "]}}");
    }

    // the property based source class checks (also their instance based backups) fail: the subject of the property is classified
    // (?x, or the instance in the single instance form); the class list query has no property (?y), the target checks classify ?y,
    // the source value counts (class context enrichment) have a literal filter. The subject lists of the instance based backups (with and
    // without triple counts) fail too, as the classes of the listed subjects are asked without the property.
    private void failSourceClassChecks() {
        Pattern sourceCheck = Pattern.compile("(\\?x|<" + Pattern.quote(NS) + "[a-z0-9]+>) <" + Pattern.quote(RDF.type.getURI()) + "> \\?class");
        endpoint.failWhen(query -> query.contains("> ?y") && sourceCheck.matcher(query).find() && !query.contains("isLiteral"));
        Pattern subjectList = Pattern.compile("SELECT (DISTINCT )?\\?x( \\(COUNT\\([^)]*\\) (as|AS) \\?instances\\))? WHERE \\{ \\?x <[^>]+> \\?y ?\\. \\}");
        endpoint.failWhen(query -> subjectList.matcher(query).find());
    }

    // the class based outgoing property checks of A (full, LIMIT and instance based) fail
    private void failClassBasedChecksOfA() {
        endpoint.failWhen(query -> query.contains("?property ?y") && (query.contains("<" + NS + "A>") || query.contains("<" + NS + "a1>") || query.contains("<" + NS + "a2>")));
    }

    // the individual checks of a class as a source of a property
    private long pairChecks(String className, String propertyName) {
        return endpoint.getExecutedQueries().stream().filter(query -> query.contains("<" + NS + className + ">") && query.contains("<" + NS + propertyName + ">")
                && query.contains("LIMIT 1") && query.startsWith("SELECT ?x WHERE")).count();
    }

    private static List<String> listed() {
        List<String> names = new ArrayList<>();
        names.add(RDF.type.getURI());
        DATA.forEach(name -> names.add(NS + name));
        names.add(NS + "link");
        names.add(NS + "ref");
        return names;
    }

    private static List<String> withExtra() {
        List<String> names = new ArrayList<>(LISTED);
        names.add(NS + "extra");
        return names;
    }

    private static List<String> all() {
        List<String> names = withExtra();
        names.add(NS + "hidden");
        names.add(NS + "deep");
        return names;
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

    private static SchemaPropertyLinkedClassDetails linkedClass(List<SchemaPropertyLinkedClassDetails> linkedClasses, String localName) {
        return linkedClasses.stream().filter(linkedClass -> linkedClass.getClassFullName().equals(NS + localName)).findFirst().orElseThrow();
    }

    private static List<String> relatedNames(List<SchemaPropertyLinkedPropertyDetails> links) {
        return links.stream().map(SchemaPropertyLinkedPropertyDetails::getPropertyName).toList();
    }

    private SchemaExtractorRequestDto request(boolean propertyRelations) {
        SchemaExtractorRequestDto request = new SchemaExtractorRequestDto("test");
        request.setEndpointUrl(endpoint.getUrl());
        request.setCalculateSubClassRelations(false);
        request.setCalculateMultipleInheritanceSuperclasses(false);
        request.setMinimalAnalyzedClassSize(1);
        request.setRequireClasses(true);
        request.setValidateClassesList(false);
        request.setValidatePropertiesList(false);
        request.setCalculatePropertyPropertyRelations(propertyRelations);
        request.setPropertyPropertyLinkCheckBackupMode(SchemaExtractorRequestDto.PropertyRelationsCheckMode.limitsPlusSimple);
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
        Resource classB = model.createResource(NS + "B");
        Property link = model.createProperty(NS + "link");
        Property extra = model.createProperty(NS + "extra");
        Property ref = model.createProperty(NS + "ref");
        Property hidden = model.createProperty(NS + "hidden");
        Property deep = model.createProperty(NS + "deep");
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB).addProperty(extra, "e");
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(link, b1);
        for (String name : DATA) {
            a1.addProperty(model.createProperty(NS + name), "v");
        }
        model.createResource(NS + "a2").addProperty(RDF.type, classA);
        Resource u4 = model.createResource(NS + "u4").addProperty(deep, "d");
        model.createResource(NS + "u1").addProperty(ref, a1).addProperty(hidden, u4);
        return model;
    }

    // Writes the properties (with their class links and related properties), the class marks and the messages, if -Dexpansion.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("expansion.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        for (SchemaProperty property : schema.getProperties()) {
            lines.add("property " + property.getFullName() + " triples=" + property.getTripleCount() + " sourceOK=" + property.getSourceClassesOK()
                    + " targetOK=" + property.getTargetClassesOK() + " outOK=" + property.getHasOutgoingPropertiesOK() + " inOK=" + property.getHasIncomingPropertiesOK()
                    + " followersOK=" + property.getHasFollowersOK());
            property.getSourceClasses().forEach(c -> lines.add("source " + property.getFullName() + " " + c.getClassFullName() + " " + c.getTripleCount() + "/" + c.getTripleCountBase()
                    + " data=" + c.getDataTripleCount()));
            property.getTargetClasses().forEach(c -> lines.add("target " + property.getFullName() + " " + c.getClassFullName() + " " + c.getTripleCount() + "/" + c.getTripleCountBase()));
            property.getOutgoingProperties().forEach(p -> lines.add("outgoing " + property.getFullName() + " " + p.getPropertyName() + " " + p.getTripleCount()));
            property.getIncomingProperties().forEach(p -> lines.add("incoming " + property.getFullName() + " " + p.getPropertyName() + " " + p.getTripleCount()));
            property.getFollowers().forEach(p -> lines.add("follower " + property.getFullName() + " " + p.getPropertyName() + " " + p.getTripleCount()));
        }
        schema.getClasses().forEach(c -> lines.add("class " + c.getFullName() + " outOK=" + c.getOutgoingPropertiesOK() + " inOK=" + c.getIncomingPropertiesOK()));
        schema.getMessages().forEach(m -> lines.add("message " + m.getMessageLevel() + " " + m.getFunctionalityType() + " " + m.getEntity() + " " + m.getRelatedEntity()
                + " " + m.getQueryName() + " " + m.getMessage()));
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines.stream().sorted().collect(Collectors.toList()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
