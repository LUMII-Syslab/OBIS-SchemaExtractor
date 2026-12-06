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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The instance based check of the property classes (used when the property based class queries fail) against an in-memory SPARQL endpoint,
 * where selected queries fail: the property instances are listed with their triple counts, so that their classes can be asked without the
 * property triples (the class membership counts of a batch with the same triple count, the classes of a single instance), multiplied by the
 * triple count. The query names are used as strings, so that the class compiles also on a build without the new queries.
 * Data: A (a1, a2), B (b1, b2), D (d1); a1, a2 -p-> b1, b2 (all triple counts 2); a1 -r-> b1, b2, a2 -r-> b1 (triple counts 2 and 1);
 * d1 -s-> b1, b2, a1.
 * With -Dinstances.dump.dir=folder every scenario writes its source and target classes, its messages and the kinds of its executed instance
 * queries to a file, so that two builds can be compared with a diff.
 */
class SchemaExtractorPropertyInstanceClassesTest {

    private static final String NS = "http://example.org/instcls#";
    private static final String MARKER = "FAIL_";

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

    // the subjects (objects) of p have the same triple count: their class membership counts are asked without p and multiplied by it
    @Test
    void sameTripleCountsUseClassMembershipCounts() {
        failPropertyBasedClassQueries("p");

        Schema schema = run("same-counts", request());

        assertThat(linkedClasses(property(schema, "p").getSourceClasses())).containsExactly(tuple(NS + "A", 4L, null, null));
        assertThat(linkedClasses(property(schema, "p").getTargetClasses())).containsExactly(tuple(NS + "B", 4L, null, null));
        assertThat(property(schema, "p").getSourceClassesOK()).isEqualTo(7);
        assertThat(property(schema, "p").getTargetClassesOK()).isEqualTo(7);
        assertThat(instanceQueries()).contains("membership [a1, a2]", "membership [b1, b2]").noneMatch(kind -> kind.startsWith("joined"));
    }

    // the subjects (objects) of r have different triple counts: the class triple counts of the instances are asked with r
    @Test
    void differentTripleCountsUseTheClassTripleCountQuery() {
        failPropertyBasedClassQueries("r");

        Schema schema = run("different-counts", request());

        assertThat(linkedClasses(property(schema, "r").getSourceClasses())).containsExactly(tuple(NS + "A", 3L, null, null));
        assertThat(linkedClasses(property(schema, "r").getTargetClasses())).containsExactly(tuple(NS + "B", 3L, null, null));
        assertThat(instanceQueries()).contains("joined [a1, a2]", "joined [b1, b2]").noneMatch(kind -> kind.startsWith("membership"));
    }

    // the class membership query fails: the class triple count query of the same batch is asked
    @Test
    void failedMembershipQueryIsReplacedByTheClassTripleCountQuery() {
        failPropertyBasedClassQueries("p");
        endpoint.failWhen(query -> "membership".equals(kind(query)));

        Schema schema = run("membership-failed", request());

        assertThat(linkedClasses(property(schema, "p").getSourceClasses())).containsExactly(tuple(NS + "A", 4L, null, null));
        assertThat(linkedClasses(property(schema, "p").getTargetClasses())).containsExactly(tuple(NS + "B", 4L, null, null));
        assertThat(instanceQueries()).contains("membership [a1, a2]", "joined [a1, a2]", "membership [b1, b2]", "joined [b1, b2]");
        assertThat(instanceMessages(schema, "p")).isEmpty();
    }

    // a single subject: its classes are asked without s, its triple count 3 is known from the subject list
    @Test
    void singleInstanceWithAKnownTripleCount() {
        failPropertyBasedClassQueries("s");

        Schema schema = run("single-known-count", request());

        assertThat(linkedClasses(property(schema, "s").getSourceClasses())).containsExactly(tuple(NS + "D", 3L, null, null));
        assertThat(instanceQueries()).contains("single classes [d1]").noneMatch(kind -> kind.startsWith("lookup"));
    }

    // the lists with triple counts and all batches fail: the classes of every instance are asked alone, its triple count once
    @Test
    void missingTripleCountsAreAskedOncePerInstance() {
        failPropertyBasedClassQueries("p");
        SchemaExtractorRequestDto request = request();
        failCountedLists(request);
        endpoint.failWhen(query -> query.contains("VALUES ?x"));

        Schema schema = run("lookups", request);

        assertThat(linkedClasses(property(schema, "p").getSourceClasses())).containsExactly(tuple(NS + "A", 4L, null, null));
        assertThat(linkedClasses(property(schema, "p").getTargetClasses())).containsExactly(tuple(NS + "B", 4L, null, null));
        assertThat(instanceQueries()).contains("single classes [a1]", "lookup [a1]", "single classes [b2]", "lookup [b2]");
        // raw executed queries (a failed query would be repeated): every triple count is asked once
        assertThat(endpoint.getExecutedQueries()).filteredOn(query -> "lookup".equals(kind(query)) && query.contains(iri("a1"))).hasSize(1);
        assertThat(instanceMessages(schema, "p")).isEmpty();
    }

    // the triple count of a1 is not found: a1 counts once in A (a lower bound, estimated); recounted with CPRels
    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.FineTuneTripleCountsMode.class, names = {"None", "CPRels"})
    void failedTripleCountLookupGivesAnEstimatedLowerBound(SchemaExtractorRequestDto.FineTuneTripleCountsMode fineTune) {
        failPropertyBasedClassQueries("p");
        SchemaExtractorRequestDto request = request();
        request.setFineTuneTripleCounts(fineTune);
        failCountedLists(request);
        endpoint.failWhen(query -> query.contains("VALUES ?x"));
        endpoint.failWhen(query -> "lookup".equals(kind(query)) && query.contains(iri("a1")));

        Schema schema = run("lookup-failed-" + fineTune, request);

        if (fineTune == SchemaExtractorRequestDto.FineTuneTripleCountsMode.None) {
            assertThat(linkedClasses(property(schema, "p").getSourceClasses())).containsExactly(tuple(NS + "A", 3L, null, Boolean.TRUE));
        } else {
            assertThat(linkedClasses(property(schema, "p").getSourceClasses())).containsExactly(tuple(NS + "A", 4L, null, null));
        }
        assertThat(property(schema, "p").getSourceClassesOK()).isEqualTo(7);
        assertThat(instanceMessages(schema, "p")).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getFunctionalityType,
                SchemaExtractorMessage::getQueryName).containsExactly(tuple(NOTE, STRUCT_INSTANCE, "FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT_INSTANCE"));
    }

    // both subject lists fail: one NOTE with the list with triple counts, the other list in the message note
    @Test
    void failedInstanceListsAreReportedWithTheCountedQuery() {
        failPropertyBasedClassQueries("p");
        SchemaExtractorRequestDto request = request();
        failCountedLists(request);
        fail(request, "FIND_PROPERTY_SUBJECTS_INSTANCES");

        Schema schema = run("lists-failed", request);

        assertThat(instanceMessages(schema, "p")).extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getQueryName,
                        SchemaExtractorMessage::getMessage, SchemaExtractorMessage::getNote)
                .containsExactly(tuple(NOTE, "FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT",
                        "Property subject enumeration not successful. The instance-based fallback can not be used.",
                        "Query FIND_PROPERTY_SUBJECTS_INSTANCES failing, as well"));
    }

    @Test
    void distinctModeUsesTheDistinctQueries() {
        failPropertyBasedClassQueries("p");
        SchemaExtractorRequestDto request = request();
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.yes);

        Schema schema = run("distinct", request);

        assertThat(linkedClasses(property(schema, "p").getSourceClasses())).containsExactly(tuple(NS + "A", 4L, null, null));
        assertThat(instanceQueries()).contains("list counted distinct []", "membership distinct [a1, a2]");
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
        Resource classA = model.createResource(NS + "A");
        Resource classB = model.createResource(NS + "B");
        Resource classD = model.createResource(NS + "D");
        Property p = model.createProperty(NS + "p");
        Property r = model.createProperty(NS + "r");
        Property s = model.createProperty(NS + "s");

        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(p, b2).addProperty(r, b1).addProperty(r, b2);
        model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(p, b2).addProperty(r, b1);
        model.createResource(NS + "d1").addProperty(RDF.type, classD).addProperty(s, b1).addProperty(s, b2).addProperty(s, a1);
        return model;
    }

    // the property based class queries of the property fail (with and without counts); the instance based check runs
    private void failPropertyBasedClassQueries(String localName) {
        endpoint.failWhen(query -> query.contains(iri(localName)) && query.contains("?class") && kind(query) == null);
    }

    // the subject and object lists with triple counts fail (the lists without counts are used)
    private static void failCountedLists(SchemaExtractorRequestDto request) {
        for (String queryName : List.of("FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT", "FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT",
                "FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT", "FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT")) {
            fail(request, queryName);
        }
    }

    // the query fails: a marker in its template
    private static void fail(SchemaExtractorRequestDto request, String queryName) {
        String template = request.getQueries().getOrDefault(queryName, SchemaExtractorQueries.valueOf(queryName).getSparqlQuery());
        request.getQueries().put(queryName, template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"" + MARKER + queryName + "\" != \"\") "));
    }

    // The kind of an instance query of the instance based check: an instance list (with or without counts), the classes of a batch
    // (membership: without the property; joined: with it), the classes of a single instance, the triple count of a single instance;
    // null for other queries
    private static String kind(String query) {
        if (query.contains("?class")) {
            if (query.contains("VALUES ?x")) {
                return query.contains("?y") ? "joined" : "membership";
            }
            return query.contains("?x") ? null : (query.contains("?y") ? "single joined" : "single classes");
        }
        if (query.contains("?property") || query.contains("LIMIT") || query.contains("isLiteral")) {
            return null;
        }
        if (query.startsWith("SELECT ?x (COUNT")) {
            return "list counted";
        }
        if (query.startsWith("SELECT DISTINCT ?x WHERE") && query.contains("?y")) {
            return "list";
        }
        if (query.startsWith("SELECT (COUNT") && !query.contains("?x") && !query.contains("<" + RDF.type.getURI() + ">")) {
            return "lookup";
        }
        return null;
    }

    // the kinds of the executed instance queries with their instances, e.g. "membership [a1, a2]"
    private List<String> instanceQueries() {
        List<String> kinds = new ArrayList<>();
        for (String query : endpoint.getExecutedQueries()) {
            String kind = kind(query);
            if (kind != null) {
                List<String> instances = new ArrayList<>();
                for (String localName : List.of("a1", "a2", "b1", "b2", "d1")) {
                    if (query.contains(iri(localName))) {
                        instances.add(localName);
                    }
                }
                kinds.add(kind + (query.contains("DISTINCT ?x)") || query.contains("DISTINCT ?y)") ? " distinct " : " ") + instances);
            }
        }
        return kinds.stream().distinct().sorted().toList();
    }

    private static String iri(String localName) {
        return "<" + NS + localName + ">";
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    // the messages of the instance based check (STRUCT_INSTANCE) about the property
    private static List<SchemaExtractorMessage> instanceMessages(Schema schema, String localName) {
        return schema.getMessages().stream().filter(message -> (NS + localName).equals(message.getEntity()) && message.getFunctionalityType() == STRUCT_INSTANCE).toList();
    }

    private static List<org.assertj.core.groups.Tuple> linkedClasses(List<SchemaPropertyLinkedClassDetails> linkedClasses) {
        return linkedClasses.stream().map(linkedClass -> tuple(linkedClass.getClassFullName(), linkedClass.getTripleCount(), linkedClass.getTripleCountBase(),
                linkedClass.getTripleCountEstimated())).toList();
    }

    // Writes the source and target classes, the messages and the kinds of the executed instance queries, if -Dinstances.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("instances.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        for (SchemaProperty property : schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).toList()) {
            for (SchemaPropertyLinkedClassDetails source : property.getSourceClasses()) {
                lines.add(property.getFullName() + " source " + source.getClassFullName() + " " + source.getTripleCount() + "/" + source.getTripleCountBase()
                        + (source.getTripleCountEstimated() != null ? " estimated" : ""));
            }
            for (SchemaPropertyLinkedClassDetails target : property.getTargetClasses()) {
                lines.add(property.getFullName() + " target " + target.getClassFullName() + " " + target.getTripleCount() + "/" + target.getTripleCountBase()
                        + (target.getTripleCountEstimated() != null ? " estimated" : ""));
            }
            lines.add(property.getFullName() + " ok=" + property.getSourceClassesOK() + "/" + property.getTargetClassesOK());
        }
        List<String> messageLines = new ArrayList<>();
        for (SchemaExtractorMessage message : schema.getMessages()) {
            messageLines.add("M " + message.getMessageLevel() + " " + message.getFunctionalityType() + " " + message.getEntity() + " " + message.getQueryName()
                    + " " + message.getMessage() + (message.getNote() != null ? " / " + message.getNote() : ""));
        }
        messageLines.stream().sorted().forEach(lines::add);
        for (String kind : instanceQueries()) {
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
