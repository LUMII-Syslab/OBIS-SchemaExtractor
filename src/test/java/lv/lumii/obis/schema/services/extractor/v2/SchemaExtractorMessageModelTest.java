package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedClassDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedLabelDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedPropertyDto;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.*;
import static lv.lumii.obis.schema.services.extractor.v2.SchemaExtractorQueries.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Extractor message model against an in-memory SPARQL endpoint, where selected queries fail.
 * A query fails by its name: its template gets a marker, and the endpoint rejects the queries with a marker. Every message has to be listed
 * in message-catalogue.tsv (query name, severity, functionality, message text - the columns A, B, C, F of the maintainer's query catalogue).
 * With -Dmessages.dump.dir=folder every scenario writes its messages and its schema to files, so that two builds can be compared with a diff;
 * with -Dmessages.exhaustive=true every query of SchemaExtractorQueries is failed alone.
 */
class SchemaExtractorMessageModelTest {

    private static final String NS = "http://example.org/msg#";
    private static final int BIG_SIZE = 1500;
    private static final String MARKER = "FAIL_";
    private static final Set<SchemaExtractorQueries> DISCOVERY = Set.of(FIND_CLASSES_WITH_INSTANCE_COUNT, FIND_CLASSES_WITH_INSTANCE_COUNT_DISTINCT,
            FIND_PROPERTIES_WITH_TRIPLE_COUNT, FIND_PROPERTIES_WITH_TRIPLE_COUNT_DISTINCT);

    private Model data;
    private InMemorySparqlEndpoint endpoint;

    @BeforeEach
    void startEndpoint() throws Exception {
        data = buildData();
        endpoint = new InMemorySparqlEndpoint(data);
        endpoint.failWhen(query -> query.contains(MARKER));
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.close();
    }

    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void healthyEndpointGivesNoFailureMessages(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        Schema schema = run("healthy-" + mode, request(mode));

        // only the observations about the properties without classes
        assertThat(schema.getMessages()).allMatch(message -> message.getMessageLevel() == INFO && message.getMessage().endsWith("class for a property"));
        assertThat(schema.getHasErrors()).isFalse();
        assertThat(schema.getHasWarnings()).isFalse();
        assertThat(schema.getHasMessages()).isFalse();
        assertThat(schema.getHasNotes()).isEqualTo(!schema.getMessages().isEmpty());
    }

    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void allQueriesExceptDiscoveryFail(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = request(mode);
        fail(request, Arrays.stream(SchemaExtractorQueries.values()).filter(query -> !DISCOVERY.contains(query)).toList());

        Schema schema = run("all-except-discovery-" + mode, request);

        assertThat(schema.getHasErrors()).isFalse();
        assertThat(schema.getHasWarnings()).isTrue();
        assertThat(schema.getHasMessages()).isTrue();
        assertThat(schema.getHasNotes()).isTrue();
        assertThat(schema.getMessages()).noneMatch(message -> List.of("OK", "WARNING_LOW", "WARNING_HIGH").contains(message.getMessageLevel().name()));
    }

    // the class links are known from the property based check, all other queries fail
    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void allQueriesExceptDiscoveryAndClassLinksFail(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = request(mode);
        fail(request, Arrays.stream(SchemaExtractorQueries.values()).filter(query -> !DISCOVERY.contains(query) && !isPropertyClassesQuery(query)).toList());

        run("all-except-class-links-" + mode, request);
    }

    // the same, but the existence checks work: the counts and the statistics fail
    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void onlyExistenceChecksWork(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = request(mode);
        fail(request, Arrays.stream(SchemaExtractorQueries.values()).filter(query -> !DISCOVERY.contains(query)
                && !(query.name().startsWith("CHECK_") && !query.getSparqlQuery().contains("COUNT("))).toList());

        Schema schema = run("existence-only-" + mode, request);

        assertThat(schema.getMessages()).extracting(SchemaExtractorMessage::getMessage).contains("Property source triple count unavailable", "Property target triple count unavailable",
                "Property follower triple count unavailable", "Property common subject triple count unavailable");
    }

    // the existence checks and the class links work: the pair, intersection and property relation counts fail
    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void classLinksAndExistenceChecksWork(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = request(mode);
        fail(request, Arrays.stream(SchemaExtractorQueries.values()).filter(query -> !DISCOVERY.contains(query) && !isPropertyClassesQuery(query)
                && !(query.name().startsWith("CHECK_") && !query.getSparqlQuery().contains("COUNT("))).toList());

        Schema schema = run("class-links-and-existence-" + mode, request);

        assertThat(schema.getMessages()).extracting(SchemaExtractorMessage::getMessage).contains("Count information not available for property source and target pair");
    }

    private static boolean isPropertyClassesQuery(SchemaExtractorQueries query) {
        return query.name().matches("FIND_PROPERTY_(SOURCES|TARGETS)_WITH_TRIPLE_COUNT(_DISTINCT)?");
    }

    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void allGroupedAndCountQueriesFailAndTheBackupsWork(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = request(mode);
        fail(request, Arrays.stream(SchemaExtractorQueries.values()).filter(query -> !DISCOVERY.contains(query) && query.getSparqlQuery().contains("GROUP BY")).toList());

        run("grouped-" + mode, request);
    }

    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void failedClassDiscoveryIsReportedByStage(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = request(mode);
        request.setRequireClasses(false);
        SchemaExtractorQueries counted = mode == SchemaExtractorRequestDto.DistinctQueryMode.yes ? FIND_CLASSES_WITH_INSTANCE_COUNT_DISTINCT : FIND_CLASSES_WITH_INSTANCE_COUNT;
        SchemaExtractorQueries count = mode == SchemaExtractorRequestDto.DistinctQueryMode.yes ? FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT : FIND_INSTANCE_COUNT_FOR_CLASS;
        fail(request, List.of(counted, count));

        Schema schema = run("class-discovery-" + mode, request);

        boolean distinct = mode == SchemaExtractorRequestDto.DistinctQueryMode.yes;
        assertThat(messages(schema, counted)).extracting(SchemaExtractorMessage::getMessageLevel, this::type)
                .contains(distinct ? tuple(NOTE, "DISTINCT") : tuple(WARNING, "STRUCT"));
        assertThat(messages(schema, count)).isNotEmpty().allMatch(message -> message.getMessageLevel() == MESSAGE && type(message).equals(distinct ? "DISTINCT" : "COUNT"));
    }

    @Test
    void failedClassNameBackupIsTheOnlyError() {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        request.setRequireClasses(false);
        fail(request, List.of(FIND_CLASSES_WITH_INSTANCE_COUNT, FIND_CLASSES));

        Schema schema = run("class-discovery-terminal", request);

        assertThat(schema.getMessages()).filteredOn(message -> message.getMessageLevel() == ERROR).extracting(SchemaExtractorMessage::getQueryName, this::type)
                .containsOnly(tuple("FIND_CLASSES", "STRUCT"));
        assertThat(schema.getHasErrors()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(SchemaExtractorRequestDto.DistinctQueryMode.class)
    void failedPropertyDiscoveryIsReportedByStage(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = request(mode);
        boolean distinct = mode == SchemaExtractorRequestDto.DistinctQueryMode.yes;
        SchemaExtractorQueries count = distinct ? FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT : FIND_TRIPLE_COUNT_FOR_PROPERTY;
        fail(request, List.of(FIND_PROPERTIES_WITH_TRIPLE_COUNT, FIND_PROPERTIES_WITH_TRIPLE_COUNT_DISTINCT, FIND_PROPERTIES, FIND_PROPERTIES_FOR_CLASS, count));

        Schema schema = run("property-discovery-" + mode, request);

        assertThat(messages(schema, FIND_PROPERTIES)).extracting(SchemaExtractorMessage::getMessageLevel).containsOnly(WARNING);
        assertThat(messages(schema, count)).isNotEmpty().allMatch(message -> message.getMessageLevel() == (distinct ? NOTE : WARNING));
    }

    // the property discovery from classes, where every outgoing property query of a class fails (with and without counts, also with LIMITs)
    @Test
    void failedPropertySlicesAreReported() {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        fail(request, List.of(FIND_PROPERTIES_WITH_TRIPLE_COUNT, FIND_PROPERTIES, FIND_PROPERTIES_FOR_CLASS, FIND_PROPERTIES_FOR_CLASS_WITH_LIMIT,
                FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS, FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS));

        Schema schema = run("property-discovery-slices", request);

        assertThat(messages(schema, FIND_PROPERTIES_FOR_CLASS_WITH_LIMIT)).isNotEmpty().allMatch(message -> message.getMessageLevel() == WARNING)
                .extracting(SchemaExtractorMessage::getMessage).containsOnly("Outgoing properties for the class could not be determined.");
    }

    // the property discovery from classes, where the incoming property queries of a class fail (the query without counts also with LIMITs, if limitsFail)
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedIncomingPropertyDiscoveryIsReported(boolean limitsFail) {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        List<SchemaExtractorQueries> failing = new ArrayList<>(List.of(FIND_PROPERTIES_WITH_TRIPLE_COUNT, FIND_PROPERTIES, FIND_INCOMING_PROPERTIES_FOR_CLASS,
                FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS, FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS));
        if (limitsFail) {
            failing.add(FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT);
        }
        fail(request, failing);

        Schema schema = run("property-discovery-incoming-" + (limitsFail ? "fails" : "limited"), request);

        // one message for every class
        assertThat(messages(schema, limitsFail ? FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT : FIND_INCOMING_PROPERTIES_FOR_CLASS)).isNotEmpty()
                .allMatch(message -> message.getMessageLevel() == MESSAGE).extracting(SchemaExtractorMessage::getEntity).doesNotHaveDuplicates();
    }

    @Test
    void validationObservationsAreNotes() {
        // the statistics queries return less than the name queries
        endpoint.respondWhen(query -> query.contains("?class (COUNT(?x) as ?instances) WHERE { ?x " + iri(RDF.type.getURI()) + " ?class. }"),
                row("class", NS + "A", "instances", 3));
        endpoint.respondWhen(query -> query.equals("SELECT ?property (COUNT(?x) as ?instances) WHERE { ?x ?property ?y. } GROUP BY ?property"),
                row("property", NS + "p", "instances", 3));

        Schema schema = run("validation", request(SchemaExtractorRequestDto.DistinctQueryMode.no));

        assertThat(schema.getMessages()).filteredOn(message -> message.getMessage() != null && message.getMessage().startsWith("Found "))
                .isNotEmpty().allMatch(message -> message.getMessageLevel() == NOTE && type(message).equals("STRUCT"));
        // the number of the classes is in extra, the text is the same in every run (A is in the statistics, AB, B and Top are not)
        assertThat(messages(schema, FIND_CLASSES)).extracting(SchemaExtractorMessage::getMessage, SchemaExtractorMessage::getExtra)
                .containsExactly(tuple("Found more classes than FIND_CLASSES_WITH_INSTANCE_COUNT", "count=3"));
    }

    @Test
    void invalidUrisAreWarnings() {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        request.getIncludedClasses().add(new SchemaExtractorRequestedClassDto("not a uri"));
        request.getIncludedClasses().add(new SchemaExtractorRequestedClassDto(NS + "A"));
        request.getIncludedProperties().add(new SchemaExtractorRequestedPropertyDto("not a property"));
        request.getIncludedProperties().add(new SchemaExtractorRequestedPropertyDto(NS + "p"));

        Schema schema = run("invalid-uri", request);

        assertThat(schema.getMessages()).filteredOn(message -> "INVALID_URI".equals(type(message)))
                .extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getMessage, SchemaExtractorMessage::getEntity, SchemaExtractorMessage::getQuery)
                .containsExactlyInAnyOrder(tuple(WARNING, "Invalid URI", "not a uri", null), tuple(WARNING, "Invalid URI", "not a property", null));
        assertThat(schema.getHasErrors()).isFalse();
    }

    @Test
    void requestedClassAndPropertyCountsAreReportedByQuery() {
        for (SchemaExtractorRequestDto.DistinctQueryMode mode : List.of(SchemaExtractorRequestDto.DistinctQueryMode.no, SchemaExtractorRequestDto.DistinctQueryMode.yes)) {
            SchemaExtractorRequestDto request = request(mode);
            request.setRequireClasses(false);
            request.getIncludedClasses().add(new SchemaExtractorRequestedClassDto(NS + "A"));
            request.getIncludedProperties().add(new SchemaExtractorRequestedPropertyDto(NS + "p"));
            fail(request, List.of(FIND_INSTANCE_COUNT_FOR_CLASS, FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT, FIND_TRIPLE_COUNT_FOR_PROPERTY, FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT));

            run("requested-counts-" + mode, request);
        }
    }

    @Test
    void propertyWithoutClassesNamesTheEmptyQueryOrTheDiagnosticName() {
        // s has an untyped subject: its empty direct answer is named; t: all direct queries fail, the class based checks complete the empty class set
        endpoint.failWhen(query -> query.contains(iri(NS + "t")) && query.contains("?class"));
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);

        Schema schema = run("no-classes", request);

        assertThat(schema.getMessages()).filteredOn(message -> "No source class for a property".equals(message.getMessage()))
                .allMatch(message -> message.getMessageLevel() == INFO && type(message).equals("STRUCT") && message.getQuery() == null)
                .extracting(SchemaExtractorMessage::getEntity, SchemaExtractorMessage::getQueryName)
                .contains(tuple(NS + "s", "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT"), tuple(NS + "t", "No_Source_Class_For_Property"));
    }

    @Test
    void unboundZeroAnswerIsAnEmptyAnswer() {
        // a single row with an unbound class and the count 0 is an empty answer (not a failed query): the message names the query, as for no rows
        endpoint.respondWhen(query -> query.contains(iri(NS + "s")) && query.contains("?class") && query.contains("COUNT"),
                "{ \"head\": { \"vars\": [ \"class\", \"instances\" ] }, \"results\": { \"bindings\": [ "
                        + "{ \"instances\": { \"type\": \"literal\", \"datatype\": \"" + XSD.integer.getURI() + "\", \"value\": \"0\" } } ] } }");

        Schema schema = run("no-classes-unbound", request(SchemaExtractorRequestDto.DistinctQueryMode.no));

        assertThat(schema.getMessages()).filteredOn(message -> "No source class for a property".equals(message.getMessage()) && (NS + "s").equals(message.getEntity()))
                .extracting(SchemaExtractorMessage::getQueryName).containsExactly("FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT");
    }

    @Test
    void failedClassQueriesOfSmallClassReportTheFirstFailedInstanceWithText() {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        fail(request, List.of(FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT, FIND_PROPERTY_SOURCES_WITHOUT_TRIPLE_COUNT, FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES,
                FIND_CLASSES_FOR_SINGLE_INSTANCE, FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS, FIND_INSTANCE_OUTGOING_PROPERTIES,
                FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES));

        Schema schema = run("small-class-instances", request);

        assertThat(messages(schema, FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES)).filteredOn(message -> (NS + "A").equals(message.getEntity()))
                .extracting(SchemaExtractorMessage::getMessageLevel, this::type, SchemaExtractorMessage::getMessage)
                .containsExactly(tuple(NOTE, "STRUCT_INSTANCE", "Retrieval of instance (outgoing) properties not successful. "
                        + "Instance-based options for determining the properties of an instance collection may be limited."));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void firstFailedClassLimitIsANoteOnlyIfTheSampleIsUsable(boolean sampleWorks) {
        addBigData();
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        List<SchemaExtractorQueries> failed = new ArrayList<>(List.of(FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT, FIND_PROPERTY_SOURCES_WITHOUT_TRIPLE_COUNT,
                FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS, FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS));
        if (!sampleWorks) {
            failed.add(FIND_CLASS_INSTANCES);
            // the LIMIT and IRI forms of FIND_CLASS_INSTANCES have their own templates; they fail too
            Arrays.stream(SchemaExtractorQueries.values()).filter(query -> List.of("FIND_CLASS_INSTANCES_WITH_LIMIT", "FIND_CLASS_IRI_INSTANCES_WITH_LIMIT").contains(query.name())).forEach(failed::add);
        }
        fail(request, failed);

        Schema schema = run("class-limit-" + sampleWorks, light(request));

        assertThat(messages(schema, FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS))
                .extracting(SchemaExtractorMessage::getMessageLevel, this::type, SchemaExtractorMessage::getEntity)
                .containsExactly(tuple(sampleWorks ? NOTE : MESSAGE, "STRUCT", NS + "Big"));
        List<SchemaExtractorMessage> enumerations = schema.getMessages().stream()
                .filter(message -> "Class sample enumeration not successful. The instance-based fallback can not be used.".equals(message.getMessage())
                        && (NS + "Big").equals(message.getEntity())).toList();
        assertThat(enumerations).hasSize(sampleWorks ? 0 : 1).allMatch(message -> message.getMessageLevel() == NOTE && type(message).equals("STRUCT_INSTANCE"));
    }

    @Test
    void laterFailedLimitIsSilent() {
        addBigData();
        // the LIMIT 1000 works, so there is no message about the LIMIT queries; the retried (IRI) enumeration is not needed
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        fail(request, List.of(FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT, FIND_PROPERTY_SOURCES_WITHOUT_TRIPLE_COUNT, FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS,
                FIND_PROPERTY_OUTGOING_PROPERTIES, FIND_PROPERTY_INCOMING_PROPERTIES, FIND_PROPERTY_FOLLOWERS));
        endpoint.failWhen(query -> query.contains("LIMIT 3000"));

        Schema schema = run("later-limit", light(request));

        assertThat(schema.getMessages()).noneMatch(message -> message.getQueryName() != null && message.getQueryName().endsWith("_WITH_LIMITS"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"usable", "enumeration", "instances"})
    void firstFailedPropertyRelationLimitIsANoteOnlyIfTheSampleIsUsable(String sample) {
        addBigData();
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        List<SchemaExtractorQueries> failed = new ArrayList<>(List.of(FIND_PROPERTY_OUTGOING_PROPERTIES, FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS));
        if (sample.equals("enumeration")) {
            failed.add(FIND_PROPERTY_SUBJECTS_INSTANCES_FOR_RELATIONS);
        } else if (sample.equals("instances")) {
            failed.addAll(List.of(FIND_INSTANCE_OUTGOING_PROPERTIES, FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES));
        }
        fail(request, failed);

        Schema schema = run("pp-limit-" + sample, light(request));

        assertThat(messages(schema, FIND_PROPERTY_OUTGOING_PROPERTIES)).isNotEmpty().allMatch(message -> message.getMessageLevel() == NOTE && type(message).equals("STRUCT_PP"));
        assertThat(messages(schema, FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS)).filteredOn(message -> (NS + "big").equals(message.getEntity()))
                .extracting(SchemaExtractorMessage::getMessageLevel, this::type).containsExactly(tuple(sample.equals("usable") ? NOTE : MESSAGE, "STRUCT_PP"));
        assertThat(messages(schema, FIND_PROPERTY_SUBJECTS_INSTANCES_FOR_RELATIONS)).filteredOn(message -> (NS + "big").equals(message.getEntity()))
                .hasSize(sample.equals("enumeration") ? 1 : 0).allMatch(message -> message.getMessageLevel() == NOTE && type(message).equals("STRUCT_INSTANCE"));
        if (sample.equals("instances")) {
            assertThat(messages(schema, FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES)).filteredOn(message -> (NS + "big").equals(message.getEntity()))
                    .extracting(SchemaExtractorMessage::getMessageLevel, this::type, SchemaExtractorMessage::getMessage)
                    .containsExactly(tuple(NOTE, "STRUCT_INSTANCE", "Context: common subjects for properties"));
        }
    }

    @Test
    void pairCountMessagesNameTheReverseDirection() {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        fail(request, List.of(FIND_PROPERTY_INCOMING_PROPERTIES, FIND_PROPERTY_INCOMING_PROPERTIES_WITH_LIMITS, FIND_PROPERTY_OBJECTS_INSTANCES_FOR_RELATIONS));
        // m and n have literal objects; the counts of one direction fail
        endpoint.failWhen(query -> query.contains("COUNT") && query.contains("[] " + iri(NS + "m") + " ?x") && query.contains("[] " + iri(NS + "n") + " ?x")
                && query.indexOf(iri(NS + "m")) < query.indexOf(iri(NS + "n")));
        endpoint.failWhen(query -> query.contains("COUNT") && query.contains("[] " + iri(NS + "p") + " ?x") && query.contains("[] " + iri(NS + "o") + " ?x"));

        Schema schema = run("pair-counts", light(request));

        assertThat(schema.getMessages()).filteredOn(message -> message.getMessageLevel() == NOTE && "COUNT".equals(type(message)))
                .extracting(SchemaExtractorMessage::getEntity, SchemaExtractorMessage::getRelatedEntity, SchemaExtractorMessage::getMessage)
                .contains(tuple(NS + "m", NS + "n", "Query for exact property incoming property triple count (with non-literal filter) not successful. "
                        + "Using an estimate instead (from the reverse direction)."));
        assertThat(schema.getMessages()).filteredOn(message -> message.getMessageLevel() == MESSAGE && "COUNT".equals(type(message)))
                .extracting(SchemaExtractorMessage::getMessage).hasSize(2).containsOnly("Property common object triple count unavailable");
    }

    // a class pair message names the source class (related entity) and the target class (related entity 2); a missing pair count is
    // reported for the failed count query, an assumed pair for the failed existence check
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void classPairMessagesNameBothClasses(boolean existenceCheckWorks) {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        List<SchemaExtractorQueries> failing = new ArrayList<>(List.of(FIND_PROPERTY_SOURCE_TARGET_PAIRS, FIND_PROPERTY_SOURCE_TARGET_PAIRS_DISTINCT,
                FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_SOURCE, FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_SOURCE_DISTINCT,
                FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_CLASSES, FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_CLASSES_DISTINCT));
        if (!existenceCheckWorks) {
            failing.add(CHECK_PROPERTY_SOURCE_TARGET_PAIR);
        }
        fail(request, failing);
        light(request).setCalculateSourceAndTargetPairs(true);

        Schema schema = run("class-pairs-" + (existenceCheckWorks ? "existence" : "assumed"), request);

        SchemaExtractorQueries reportedQuery = existenceCheckWorks ? FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_CLASSES : CHECK_PROPERTY_SOURCE_TARGET_PAIR;
        String text = existenceCheckWorks ? "Count information not available for property source and target pair"
                : "Property source and target pair can not be checked. Source and target pair possibility is assumed for property.";
        assertThat(messages(schema, reportedQuery)).filteredOn(message -> (NS + "p").equals(message.getEntity()))
                .extracting(SchemaExtractorMessage::getMessageLevel, SchemaExtractorMessage::getFunctionalityType, SchemaExtractorMessage::getRelatedEntity,
                        SchemaExtractorMessage::getRelatedEntity2, SchemaExtractorMessage::getMessage)
                .contains(tuple(MESSAGE, existenceCheckWorks ? SchemaExtractorMessage.FunctionalityType.COUNT : SchemaExtractorMessage.FunctionalityType.STRUCT_PAIRS,
                        NS + "A", NS + "B", text));
        assertThat(schema.getMessages()).filteredOn(message -> text.equals(message.getMessage())).isNotEmpty()
                .allMatch(message -> reportedQuery.name().equals(message.getQueryName()) && message.getRelatedEntity() != null && message.getRelatedEntity2() != null);
    }

    @Test
    void failedFollowerCountIsAMessage() {
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        fail(request, List.of(FIND_PROPERTY_FOLLOWERS, FIND_PROPERTY_FOLLOWERS_WITH_LIMITS, FIND_PROPERTY_OBJECTS_INSTANCES_FOR_RELATIONS, CHECK_PROPERTY_FOLLOWER_TRIPLES));

        Schema schema = run("follower-counts", light(request));

        assertThat(messages(schema, CHECK_PROPERTY_FOLLOWER_TRIPLES)).isNotEmpty()
                .allMatch(message -> message.getMessageLevel() == MESSAGE && "Property follower triple count unavailable".equals(message.getMessage()));
    }

    // the unionBased importance index checks: Z intersects the important classes X and Y, so for q, the sources, targets
    // and pairs of Z are checked against both of them and, after the failure, against the first of them alone
    @Test
    void failedPrincipalClassChecksAreImportanceIndexNotes() {
        addPrincipalClassData();
        SchemaExtractorRequestDto request = request(SchemaExtractorRequestDto.DistinctQueryMode.no);
        List<SchemaExtractorQueries> principalChecks = List.of(CHECK_PRINCIPAL_SOURCE, CHECK_PRINCIPAL_TARGET, CHECK_PRINCIPAL_TARGET_FOR_SOURCE, CHECK_PRINCIPAL_SOURCE_FOR_TARGET);
        fail(request, principalChecks);

        Schema schema = run("principal-classes", request);

        for (SchemaExtractorQueries query : principalChecks) {
            assertThat(messages(schema, query)).as(query.name()).allMatch(message -> message.getMessageLevel() == NOTE && "IMPORTANCE_INDEX".equals(type(message)));
            // the check with both classes and the check with the first class
            assertThat(messages(schema, query)).as(query.name()).filteredOn(message -> (NS + "q").equals(message.getEntity())).hasSizeGreaterThanOrEqualTo(2);
        }
    }

    @ParameterizedTest
    @EnumSource(SchemaExtractorQueries.class)
    @EnabledIfSystemProperty(named = "messages.exhaustive", matches = "true")
    void everyQueryFailsAlone(SchemaExtractorQueries query) {
        for (SchemaExtractorRequestDto.DistinctQueryMode mode : SchemaExtractorRequestDto.DistinctQueryMode.values()) {
            SchemaExtractorRequestDto request = request(mode);
            fail(request, List.of(query));
            run("single-" + query.name() + "-" + mode, request);
        }
    }

    private Schema run(String scenario, SchemaExtractorRequestDto request) {
        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);
        dump(scenario, schema);
        assertMessagesInCatalogue(schema);
        return schema;
    }

    private void fail(SchemaExtractorRequestDto request, Collection<SchemaExtractorQueries> queries) {
        for (SchemaExtractorQueries query : queries) {
            String template = query.getSparqlQuery().replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"" + MARKER + query.name() + "\" != \"\") ");
            assertThat(template).as(query.name()).contains(MARKER);
            request.getQueries().put(query.name(), template);
        }
    }

    private void assertMessagesInCatalogue(Schema schema) {
        Set<String> catalogue = new HashSet<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                Objects.requireNonNull(getClass().getResourceAsStream("/message-catalogue.tsv")), StandardCharsets.UTF_8))) {
            reader.lines().map(line -> line.split("\t", -1)).forEach(columns -> catalogue.add(columns[0] + " " + columns[1] + " " + columns[2] + " " + columns[3]));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        assertThat(schema.getMessages().stream().map(this::catalogueKey).filter(key -> !catalogue.contains(key)).distinct().toList()).as("messages not in the catalogue").isEmpty();
    }

    private String catalogueKey(SchemaExtractorMessage message) {
        String text = message.getMessage() == null ? "" : message.getMessage();
        // the LIMIT and IRI forms of FIND_CLASS_INSTANCES have their own query names; the catalogue lists them as FIND_CLASS_INSTANCES
        String queryName = message.getQueryName() == null ? "" : message.getQueryName().replaceAll("^FIND_CLASS_(IRI_)?INSTANCES_WITH_LIMIT$", "FIND_CLASS_INSTANCES");
        return queryName + " " + message.getMessageLevel() + " " + type(message) + " " + text;
    }

    private SchemaExtractorRequestDto request(SchemaExtractorRequestDto.DistinctQueryMode mode) {
        SchemaExtractorRequestDto request = new SchemaExtractorRequestDto("test");
        request.setEndpointUrl(endpoint.getUrl());
        request.setCalculateSubClassRelations(true);
        request.setCalculateMultipleInheritanceSuperclasses(true);
        request.setMinimalAnalyzedClassSize(1);
        request.setRequireClasses(true);
        request.setValidateClassesList(true);
        request.setValidatePropertiesList(true);
        request.setCalculatePropertyPropertyRelations(true);
        request.setCalculateSourceAndTargetPairs(true);
        request.setCalculateDomainsAndRanges(true);
        request.setIncludeDistinctSubjectsAndObjects(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.yes);
        request.setComputeBlankNodeStatistics(SchemaExtractorRequestDto.BlankNodeMode.full);
        request.setCalculateImportanceIndexes(SchemaExtractorRequestDto.ImportantIndexesMode.unionBased);
        request.setCalculateClosedClassSets(true);
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.propertyLevelAndClassContext);
        request.setCalculateDataTypes(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.propertyLevelAndClassContext);
        request.setCalculateInstanceNamespaces(mode == SchemaExtractorRequestDto.DistinctQueryMode.yes
                ? SchemaExtractorRequestDto.InstanceNamespacesMode.overview : SchemaExtractorRequestDto.InstanceNamespacesMode.detailed);
        request.setSampleLimitForInstanceNamespacesCalculation(1000L);
        request.setAddIntersectionClasses(SchemaExtractorRequestDto.ShowIntersectionClassesMode.yes);
        request.setExactCountCalculations(mode);
        request.setCalculateDistinctTriples(true);
        request.setCrossCheckTargetClassesOnNonLiteralPropertyObjectCheckFailure(false);
        request.getIncludedLabels().add(new SchemaExtractorRequestedLabelDto(RDFS.label.getURI()));
        request.getIncludedLabels().add(new SchemaExtractorRequestedLabelDto(RDFS.comment.getURI(), List.of("en")));
        request.setDelayOnFailure(0L);
        request.setWaitingTimeForEndpoint(1L);
        request.setEnableLogging(false);
        request.setLogNoClassesForProperty(SchemaExtractorRequestDto.NoClassesLoggingOptions.yes);
        return request;
    }

    // without the enrichments that are not related to the class-property and property-property checks
    private static SchemaExtractorRequestDto light(SchemaExtractorRequestDto request) {
        request.setCalculateSubClassRelations(false);
        request.setCalculateMultipleInheritanceSuperclasses(false);
        request.setValidateClassesList(false);
        request.setValidatePropertiesList(false);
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
        request.setCalculateDistinctTriples(false);
        request.getIncludedLabels().clear();
        return request;
    }

    // A and Top (a1..a3), B (b1, b2 and a blank node), AB (a1, a2, b1): p A -> B, o A -> b1, m and n IRI and literal objects (a common IRI and a common literal), d typed
    // and language literals, r a blank subject and a blank object, s and t untyped subjects
    private static Model buildData() {
        Model model = ModelFactory.createDefaultModel();
        Resource classA = model.createResource(NS + "A").addProperty(RDFS.label, "A").addProperty(RDFS.comment, "class A", "en");
        Resource classB = model.createResource(NS + "B");
        Resource classAB = model.createResource(NS + "AB");
        Resource classTop = model.createResource(NS + "Top");
        Property p = model.createProperty(NS + "p");
        Property o = model.createProperty(NS + "o");
        Property m = model.createProperty(NS + "m");
        Property n = model.createProperty(NS + "n");
        Property d = model.createProperty(NS + "d");
        Property r = model.createProperty(NS + "r");
        Resource b1 = model.createResource(NS + "b1").addProperty(RDF.type, classB).addProperty(RDF.type, classAB);
        Resource b2 = model.createResource(NS + "b2").addProperty(RDF.type, classB);
        Resource a1 = model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(RDF.type, classAB).addProperty(p, b1).addProperty(d, "text", "en");
        Resource a2 = model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(RDF.type, classAB).addProperty(p, b2);
        Resource a3 = model.createResource(NS + "a3").addProperty(RDF.type, classA).addProperty(p, b1).addProperty(o, b1);
        a1.addProperty(RDF.type, classTop);
        a2.addProperty(RDF.type, classTop);
        a3.addProperty(RDF.type, classTop);
        a2.addProperty(d, model.createTypedLiteral(5));
        a3.addProperty(d, "plain");
        a1.addProperty(m, b1).addProperty(m, "lit");
        a2.addProperty(n, b1).addProperty(n, "lit");
        model.createResource().addProperty(RDF.type, classB).addProperty(r, model.createResource());
        a3.addProperty(r, model.createResource(NS + "x1"));
        model.createResource(NS + "u1").addProperty(model.createProperty(NS + "s"), "x").addProperty(model.createProperty(NS + "t"), "y");
        return model;
    }

    // Big (1500 instances) -big-> literal, -link-> h0..h1499
    private void addBigData() {
        Resource classBig = data.createResource(NS + "Big");
        Property big = data.createProperty(NS + "big");
        Property link = data.createProperty(NS + "link");
        for (int i = 0; i < BIG_SIZE; i++) {
            data.createResource(NS + "g" + i).addProperty(RDF.type, classBig).addProperty(big, "v" + i).addProperty(link, data.createResource(NS + "h" + i));
        }
    }

    // S (s), X (x1..x4), Y (y1..y4), Z (x1, y1, z1): s -q-> every instance of X, Y and Z, and every one of them -q-> s
    private void addPrincipalClassData() {
        Resource classS = data.createResource(NS + "S");
        Resource classX = data.createResource(NS + "X");
        Resource classY = data.createResource(NS + "Y");
        Resource classZ = data.createResource(NS + "Z");
        Property q = data.createProperty(NS + "q");
        Resource s = data.createResource(NS + "s").addProperty(RDF.type, classS);
        List<Resource> instances = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            instances.add(data.createResource(NS + "x" + i).addProperty(RDF.type, classX));
            instances.add(data.createResource(NS + "y" + i).addProperty(RDF.type, classY));
        }
        instances.add(data.createResource(NS + "z1"));
        for (String inZ : List.of("x1", "y1", "z1")) {
            data.createResource(NS + inZ).addProperty(RDF.type, classZ);
        }
        for (Resource instance : instances) {
            s.addProperty(q, instance);
            instance.addProperty(q, s);
        }
    }

    private static String iri(String iri) {
        return "<" + iri + ">";
    }

    // a SPARQL JSON answer with one row
    private static String row(String name, String iri, String countName, int count) {
        return "{ \"head\": { \"vars\": [ \"" + name + "\", \"" + countName + "\" ] }, \"results\": { \"bindings\": [ { \"" + name + "\": { \"type\": \"uri\", \"value\": \"" + iri
                + "\" }, \"" + countName + "\": { \"type\": \"literal\", \"datatype\": \"" + XSD.integer.getURI() + "\", \"value\": \"" + count + "\" } } ] } }";
    }

    private static List<SchemaExtractorMessage> messages(Schema schema, SchemaExtractorQueries query) {
        Predicate<SchemaExtractorMessage> sameQuery = message -> query.name().equals(message.getQueryName());
        return schema.getMessages().stream().filter(sameQuery).toList();
    }

    private String type(SchemaExtractorMessage message) {
        return message.getFunctionalityType() == null ? "" : message.getFunctionalityType().name();
    }

    // Writes the messages (sorted, with the query name differences of the two builds normalized) and the schema without the messages, if -Dmessages.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("messages.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = schema.getMessages().stream()
                .map(message -> catalogueKey(message) + " | " + message.getEntity() + " | " + message.getRelatedEntity() + " | " + message.getRelatedEntity2()
                        + " | " + (message.getQuery() == null ? "no query" : "query"))
                .sorted().toList();
        List<SchemaExtractorMessage> messages = new ArrayList<>(schema.getMessages());
        schema.getMessages().clear();
        String json = new ObjectConversionService().getJsonFromObject(schema).replaceAll("http://[^/:]+:\\d+/sparql", "http://endpoint/sparql").replaceAll("\"(Start|End)DateTime\" : \"[^\"]*\"", "");
        schema.getMessages().addAll(messages);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".messages.txt"), lines, StandardCharsets.UTF_8);
            Files.writeString(Path.of(folder, scenario + ".schema.json"), json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
