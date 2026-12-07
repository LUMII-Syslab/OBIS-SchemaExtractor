package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.model.v2.SchemaProperty;
import lv.lumii.obis.schema.model.v2.SchemaPropertyLinkedPropertyDetails;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Property-property relation checks against an in-memory SPARQL endpoint, where selected
 * queries fail. P is the reference property, Q the other property.
 * Data: s1..s3 -a-> o1..o3; s1, s2, w0..w3 -b-> literal; o1, o2 -c-> t1, t2; x1 -d-> o1; s1 -m-> o1, s2 -m-> literal;
 * g0..g1499 -big-> h0..h1499 and -e-> literal; w0..w3 -sm-> k0..k3; s1 and a blank node -r-> literal; s1 rdf:type K.
 * With -Dpp.dump.dir=folder every scenario writes its relations, quality marks, limits, messages and the executed property-property
 * queries to a file, so that two builds can be compared with a plain diff.
 */
class SchemaExtractorPropertyRelationChecksTest {

    private static final String NS = "http://example.org/pp#";
    private static final int BIG_SIZE = 1500;
    private static final String OUTGOING = "outgoing";
    private static final String INCOMING = "incoming";
    private static final String FOLLOWERS = "followers";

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
    void healthyEndpointGivesCompleteRelationsWithoutPairChecks() {
        Schema schema = run("healthy", request());

        assertLinks(property(schema, "a"), OUTGOING, link("a", 3L, null), link("b", 2L, null), link("m", 2L, null), link("r", 1L, null), link(RDF.type.getURI(), 1L, null));
        assertLinks(property(schema, "a"), INCOMING, link("a", 3L, null), link("d", 1L, null), link("m", 1L, null));
        assertLinks(property(schema, "a"), FOLLOWERS, link("c", 2L, null));
        schema.getProperties().forEach(property -> {
            assertThat(quality(property, OUTGOING)).as(property.getFullName()).isEqualTo(7);
            assertThat(quality(property, INCOMING)).as(property.getFullName()).isEqualTo(7);
            assertThat(quality(property, FOLLOWERS)).as(property.getFullName()).isEqualTo(7);
            assertThat(property.getOutgoingLimit()).isNull();
        });
        // a data property has an empty object population: complete without queries
        assertThat(property(schema, "b").getIncomingProperties()).isEmpty();
        assertThat(endpoint.getExecutedQueries()).noneMatch(query -> query.contains("[] " + iri("b") + " ?x"));
        assertThat(endpoint.getExecutedQueries()).noneMatch(SchemaExtractorPropertyRelationChecksTest::isPairCheck);
    }

    @Test
    void failedFullQueryOfSmallPropertyIsCompletedByItsInstances() {
        endpoint.failWhen(fullQuery(OUTGOING, "a"));

        Schema schema = run("small-complete", request());

        assertLinks(property(schema, "a"), OUTGOING, link("a", 3L, null), link("b", 2L, null), link("m", 2L, null), link("r", 1L, null), link(RDF.type.getURI(), 1L, null));
        assertThat(quality(property(schema, "a"), OUTGOING)).isEqualTo(7);
        assertThat(messages(schema, NOTE, "a")).extracting(SchemaExtractorMessage::getQueryName).containsExactly("FIND_PROPERTY_OUTGOING_PROPERTIES");
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> isInstanceQuery(query) && query.contains(iri("s3")) && query.contains(" ?property ?y ."));
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.PropertyRelationsCheckMode.class)
    void partialInstanceCoverageAndPairResolution(SchemaExtractorRequestDto.PropertyRelationsCheckMode mode) {
        // a: s2 and s3 fail (1 of 3 covered, 33%); m: s2 fails (1 of 2); sm: w1..w3 fail (1 of 4, 25%)
        endpoint.failWhen(fullQuery(OUTGOING, "a")).failWhen(fullQuery(OUTGOING, "m")).failWhen(fullQuery(OUTGOING, "sm"));
        endpoint.failWhen(query -> isOutgoingInstanceQuery(query) && (query.contains(iri("s2")) || query.contains(iri("s3"))
                || query.contains(iri("w1")) || query.contains(iri("w2")) || query.contains(iri("w3"))));
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(mode);

        Schema schema = run("partial-" + mode, request);

        // at least 30% covered: the counts are kept with the covered instance count as the count base
        assertThat(link(property(schema, "a"), OUTGOING, "b")).isEqualTo(link("b", 1L, 1L));
        assertThat(link(property(schema, "m"), OUTGOING, "a")).isEqualTo(link("a", 1L, 1L));
        // less than 30% covered: the relations are kept without counts
        assertThat(link(property(schema, "sm"), OUTGOING, "b")).isEqualTo(link("b", null, null));
        // the first failed single instance query is reported once per reference property and relation type
        assertThat(messages(schema, NOTE, "a")).filteredOn(message -> isType(message, "STRUCT_INSTANCE")).extracting(SchemaExtractorMessage::getQueryName, SchemaExtractorMessage::getMessage)
                .containsExactly(tuple("FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES", "Context: common subjects for properties"));
        if (mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits) {
            // a, m and sm stay incomplete: a and m keep the instance based 5, sm gets 2 (2 unresolved pairs of 10 properties)
            assertThat(quality(property(schema, "a"), OUTGOING)).isEqualTo(5);
            assertThat(quality(property(schema, "m"), OUTGOING)).isEqualTo(5);
            assertThat(quality(property(schema, "sm"), OUTGOING)).isEqualTo(2);
            assertThat(endpoint.getExecutedQueries()).noneMatch(SchemaExtractorPropertyRelationChecksTest::isPairCheck);
        } else {
            // the pairs (a, sm) and (m, sm) are checked individually: all pairs are resolved
            assertThat(quality(property(schema, "a"), OUTGOING)).isEqualTo(7);
            assertThat(quality(property(schema, "sm"), OUTGOING)).isEqualTo(7);
            assertThat(endpoint.getExecutedQueries()).anyMatch(query -> isPairCheck(query) && query.contains(iri("a")) && query.contains(iri("sm")));
        }
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.PropertyRelationsCheckMode.class)
    void largePropertyUsesLimitsAndFailedPairCheckLowersQuality(SchemaExtractorRequestDto.PropertyRelationsCheckMode mode) {
        // big: the full query fails, LIMIT 1000 works (3000 is above the 1500 subjects); sm: all its queries fail; the pair check (big, sm) fails
        endpoint.failWhen(fullQuery(OUTGOING, "big")).failWhen(fullQuery(OUTGOING, "sm"));
        endpoint.failWhen(query -> isOutgoingInstanceQuery(query) && query.contains(NS + "w"));
        endpoint.failWhen(query -> isPairCheck(query) && query.contains(iri("big")) && query.contains(iri("sm")));
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(mode);

        Schema schema = run("limits-" + mode, request);

        assertThat(property(schema, "big").getOutgoingLimit()).isEqualTo(1000L);
        assertLinks(property(schema, "big"), OUTGOING, link("big", 1000L, 1000L), link("e", 1000L, 1000L));
        assertThat(endpoint.getExecutedQueries()).noneMatch(query -> query.contains(iri("big")) && query.contains("LIMIT 3000"));
        if (mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits) {
            assertThat(quality(property(schema, "big"), OUTGOING)).isEqualTo(3);
        } else {
            assertThat(quality(property(schema, "big"), OUTGOING)).isEqualTo(4);
            assertThat(quality(property(schema, "sm"), OUTGOING)).isEqualTo(2);
            assertThat(schema.getMessages()).anyMatch(message -> message.getMessageLevel() == MESSAGE && isType(message, "STRUCT_PP")
                    && List.of(NS + "big", NS + "sm").contains(message.getEntity()) && List.of(NS + "big", NS + "sm").contains(message.getRelatedEntity()));
        }
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.PropertyRelationsCheckMode.class)
    void limitBasedPropertyWithAllOutsidePairsFailedGetsFourAfterThePairChecks(SchemaExtractorRequestDto.PropertyRelationsCheckMode mode) {
        // the outgoing full and instance queries of every property fail, big has its LIMIT 1000 discovery (3); every pair check with big fails,
        // so no pair of big outside its discovery is resolved
        endpoint.failWhen(query -> query.contains("?p2") && (query.contains("?x <" + NS) || query.contains("?x <" + RDF.type.getURI())) && !query.contains("LIMIT"));
        endpoint.failWhen(SchemaExtractorPropertyRelationChecksTest::isOutgoingInstanceQuery);
        endpoint.failWhen(query -> isPairCheck(query) && query.contains(iri("big")));
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(mode);

        Schema schema = run("limits-pairs-failed-" + mode, request);

        assertThat(property(schema, "big").getOutgoingLimit()).isEqualTo(1000L);
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits || isPairCheck(query) && query.contains(iri("big")));
        // the remaining pairs were tried (limitsPlusSimple, limitsPlus): 4; not tried (limits): 3
        assertThat(quality(property(schema, "big"), OUTGOING)).isEqualTo(mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits ? 3 : 4);
    }

    @Test
    void failedLimitQueriesAreReplacedByIriInstanceSample() {
        endpoint.failWhen(query -> query.contains("?p2") && query.contains("?x " + iri("big") + " []"));

        Schema schema = run("sample", request());

        assertThat(property(schema, "big").getOutgoingLimit()).isNull();
        assertLinks(property(schema, "big"), OUTGOING, link("big", 1000L, 1000L), link("e", 1000L, 1000L));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains(iri("big")) && query.contains("FILTER(isIRI(?x))") && query.contains("LIMIT 1000"));
    }

    @Test
    void failedIriSampleIsRetriedWithoutFilter() {
        endpoint.failWhen(query -> query.contains("?p2") && query.contains("?x " + iri("big") + " []"));
        endpoint.failWhen(query -> query.contains(iri("big")) && query.contains("FILTER(isIRI(?x))"));

        Schema schema = run("sample-retry", request());

        // 1500 subjects (less than 2000): read without LIMIT, the first 1000 are used
        assertLinks(property(schema, "big"), OUTGOING, link("big", 1000L, 1000L), link("e", 1000L, 1000L));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.startsWith("SELECT DISTINCT ?x WHERE { ?x " + iri("big") + " ?y")
                && !query.contains("isIRI") && !query.contains("LIMIT"));
    }

    @Test
    void smallPropertyWithBlankSubjectUsesIriSample() {
        endpoint.failWhen(fullQuery(OUTGOING, "r"));

        Schema schema = run("blank", request());

        // the blank node subject is found by the blank node check: s1 is the only IRI subject (1 of 2)
        assertLinks(property(schema, "r"), OUTGOING, link("a", 1L, 1L), link("b", 1L, 1L), link("m", 1L, 1L), link("r", 1L, 1L), link(RDF.type.getURI(), 1L, 1L));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains(iri("r")) && query.contains("isBlank"));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains(iri("r")) && query.contains("FILTER(isIRI(?x))"));
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.PropertyRelationsCheckMode.class)
    void newlyConfirmedPairsAreCountedOnlyInLimitsPlus(SchemaExtractorRequestDto.PropertyRelationsCheckMode mode) {
        // b and sm: full and instance queries fail; the count of sm -> b fails
        endpoint.failWhen(fullQuery(OUTGOING, "b")).failWhen(fullQuery(OUTGOING, "sm"));
        endpoint.failWhen(SchemaExtractorPropertyRelationChecksTest::isOutgoingInstanceQuery);
        endpoint.failWhen(query -> query.startsWith("SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x WHERE { ?x " + iri("sm"))
                && query.contains("?x " + iri("b") + " []"));
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(mode);

        Schema schema = run("counts-" + mode, request);

        switch (mode) {
            case limits -> {
                assertThat(property(schema, "b").getOutgoingProperties()).extracting(SchemaPropertyLinkedPropertyDetails::getPropertyName).doesNotContain(NS + "sm");
                assertThat(endpoint.getExecutedQueries()).noneMatch(SchemaExtractorPropertyRelationChecksTest::isPairCheck);
            }
            case limitsPlusSimple -> {
                assertThat(link(property(schema, "b"), OUTGOING, "sm")).isEqualTo(link("sm", null, null));
                assertThat(link(property(schema, "sm"), OUTGOING, "b")).isEqualTo(link("b", null, null));
                assertThat(endpoint.getExecutedQueries()).noneMatch(query -> query.startsWith("SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x WHERE { ?x " + iri("b")));
            }
            case limitsPlus -> {
                // both directions are counted; the failed direction stays without a count and is reported as a NOTE
                assertThat(link(property(schema, "b"), OUTGOING, "sm")).isEqualTo(link("sm", 4L, null));
                assertThat(link(property(schema, "sm"), OUTGOING, "b")).isEqualTo(link("b", null, null));
                assertThat(messages(schema, NOTE, "sm")).filteredOn(message -> isType(message, "COUNT")).hasSize(1).allMatch(message -> (NS + "b").equals(message.getRelatedEntity()));
                assertThat(messages(schema, MESSAGE, "b")).noneMatch(message -> isType(message, "COUNT"));
            }
        }
        // the self pairs come from the known non-empty populations, without a pair check
        assertThat(link(property(schema, "sm"), OUTGOING, "sm")).isNotNull();
        assertThat(endpoint.getExecutedQueries()).noneMatch(query -> isPairCheck(query) && query.contains("?x " + iri("sm") + " [] . ?x " + iri("sm")));
    }

    @Test
    void followersAreDirectionalAndUseObjectInstances() {
        endpoint.failWhen(fullQuery(FOLLOWERS, "a")).failWhen(fullQuery(FOLLOWERS, "m"));

        Schema schema = run("followers", request());

        assertLinks(property(schema, "a"), FOLLOWERS, link("c", 2L, null));
        assertLinks(property(schema, "m"), FOLLOWERS, link("c", 1L, null));
        assertThat(quality(property(schema, "a"), FOLLOWERS)).isEqualTo(7);
        // a has no literal objects: no literal filter; m has a literal object: the literals are filtered out
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.startsWith("SELECT DISTINCT ?x WHERE { ?y " + iri("a") + " ?x . ") && !query.contains("isLiteral"));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.startsWith("SELECT DISTINCT ?x WHERE { ?y " + iri("m") + " ?x . FILTER(!isLiteral(?x))"));
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.PropertyRelationsCheckMode.class)
    void followerPairsAreCheckedInBothDirectionsSeparately(SchemaExtractorRequestDto.PropertyRelationsCheckMode mode) {
        // all follower queries of c fail (c objects t1, t2 have no properties)
        endpoint.failWhen(query -> query.contains("?p2") && query.contains("[] " + iri("c") + " ?x"));
        endpoint.failWhen(query -> isInstanceQuery(query) && query.contains(iri("t1")));
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(mode);

        Schema schema = run("follower-pairs-" + mode, request);

        assertThat(property(schema, "c").getFollowers()).isEmpty();
        if (mode != SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits) {
            assertThat(quality(property(schema, "c"), FOLLOWERS)).isEqualTo(7);
            assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.equals("SELECT * WHERE { [] " + iri("c") + " ?x. ?x " + iri("c") + " [] } LIMIT 1"));
            assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.equals("SELECT * WHERE { [] " + iri("c") + " ?x. ?x " + iri("a") + " [] } LIMIT 1"));
        }
    }

    @Test
    void incomingInstanceCheckSkipsLiteralObjects() {
        endpoint.failWhen(fullQuery(INCOMING, "m"));

        Schema schema = run("incoming", request());

        assertLinks(property(schema, "m"), INCOMING, link("a", 1L, null), link("d", 1L, null), link("m", 1L, null));
        assertThat(quality(property(schema, "m"), INCOMING)).isEqualTo(7);
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains("?y ?property " + iri("o1")));
    }

    @Test
    void singleSubjectInstanceCheckBindsTheInstanceDirectly() {
        // d has the single subject x1: its instance check is a single instance query, without VALUES
        endpoint.failWhen(fullQuery(OUTGOING, "d"));

        Schema schema = run("single-subject", request());

        assertLinks(property(schema, "d"), OUTGOING, link("d", 1L, null));
        assertThat(quality(property(schema, "d"), OUTGOING)).isEqualTo(7);
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> isInstanceQuery(query) && query.contains(iri("x1") + " ?property ?y"))
                .noneMatch(query -> query.contains("VALUES ?x") && query.contains(iri("x1")));
    }

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorRequestDto.PropertyRelationsCheckMode.class)
    void incomingPairIsFilteredOnlyIfBothPropertiesCanHaveLiterals(SchemaExtractorRequestDto.PropertyRelationsCheckMode mode) {
        addPropertiesWithCommonLiterals();
        failIncomingDiscovery();
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(mode);

        Schema schema = run("incoming-pairs-" + mode, request);

        if (mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits) {
            assertThat(endpoint.getExecutedQueries()).noneMatch(SchemaExtractorPropertyRelationChecksTest::isPairCheck);
            return;
        }
        // m, n and q have literal objects: their pairs are checked with the literal filter; n shares only a literal with m and q
        assertThat(incomingPairChecks("m", "n")).singleElement().asString().contains("FILTER(!isLiteral(?x))");
        assertThat(incomingPairChecks("m", "q")).singleElement().asString().contains("FILTER(!isLiteral(?x))");
        assertThat(link(property(schema, "m"), INCOMING, "n")).isNull();
        assertThat(link(property(schema, "q"), INCOMING, "n")).isNull();
        // a and d have no literal objects: no filter, also in the pairs with m, independently of the order of the pair
        assertThat(incomingPairChecks("a", "d")).singleElement().asString().doesNotContain("FILTER");
        assertThat(incomingPairChecks("a", "m")).singleElement().asString().doesNotContain("FILTER");
        assertThat(incomingPairChecks("m", "sm")).singleElement().asString().doesNotContain("FILTER");
        for (String other : List.of("a", "c", "d", "m", "n", "q", "sm")) {
            assertThat(quality(property(schema, other), INCOMING)).as(other).isEqualTo(7);
        }
        if (mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limitsPlus) {
            // the common literal of m and q is not counted
            assertThat(link(property(schema, "m"), INCOMING, "q")).isEqualTo(link("q", 1L, null));
            assertThat(link(property(schema, "q"), INCOMING, "m")).isEqualTo(link("m", 1L, null));
            assertThat(incomingPairCounts("m", "q")).hasSize(2).allMatch(query -> query.contains("FILTER(!isLiteral(?x))"));
            assertThat(link(property(schema, "a"), INCOMING, "m")).isEqualTo(link("m", 1L, null));
            assertThat(link(property(schema, "m"), INCOMING, "a")).isEqualTo(link("a", 1L, null));
            assertThat(incomingPairCounts("a", "m")).hasSize(2).noneMatch(query -> query.contains("FILTER"));
        } else {
            assertThat(link(property(schema, "m"), INCOMING, "q")).isEqualTo(link("q", null, null));
            assertThat(incomingPairCounts("m", "q")).isEmpty();
        }
    }

    // the console shows the position of every reference property in the discovery ("N of M"), the start of every pair completion and,
    // after every 10 individual pair checks, their number and total; the total is the number of the checks made
    @Test
    void consoleShowsTheProgressOfTheDiscoveryAndOfThePairChecks() {
        // no relation discovery query and no instance query works: all pairs of the properties with objects (subjects) are checked
        endpoint.failWhen(query -> query.contains("?p2"));
        endpoint.failWhen(SchemaExtractorPropertyRelationChecksTest::isInstanceQuery);
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(SchemaExtractorRequestDto.PropertyRelationsCheckMode.limitsPlusSimple);

        Schema schema;
        List<String> lines;
        try (ExtractorConsoleCapture console = new ExtractorConsoleCapture()) {
            schema = run("console-progress", request);
            lines = console.lines();
        }

        int total = schema.getProperties().size();
        for (String procedure : List.of("OutgoingProperties", "IncomingProperties", "Followers")) {
            assertThat(lines).filteredOn(line -> line.startsWith("test - determineProperty" + procedure + " ")).as(procedure)
                    .extracting(line -> line.substring(0, line.indexOf(" [")))
                    .containsExactlyElementsOf(IntStream.rangeClosed(1, total).mapToObj(position -> "test - determineProperty" + procedure + " " + position + " of " + total).toList());
        }
        assertThat(lines).filteredOn(line -> line.startsWith("test - Starting "))
                .containsExactly("test - Starting outgoing pair completion", "test - Starting incoming pair completion", "test - Starting following pair completion");
        assertPairCheckProgress(lines, List.of("outgoing", "incoming", "following"));
    }

    // the outgoing full and instance queries fail, the LIMIT based discovery works: the links found by it (mirrored to the other property)
    // are not checked again, the progress total is the number of the remaining checks
    @Test
    void pairCheckProgressTotalLeavesOutTheLinksOfTheLimitBasedDiscovery() {
        endpoint.failWhen(query -> query.contains("?p2") && (query.contains("?x <" + NS) || query.contains("?x <" + RDF.type.getURI())) && !query.contains("LIMIT"));
        endpoint.failWhen(SchemaExtractorPropertyRelationChecksTest::isOutgoingInstanceQuery);
        SchemaExtractorRequestDto request = request();
        request.setPropertyPropertyLinkCheckBackupMode(SchemaExtractorRequestDto.PropertyRelationsCheckMode.limitsPlusSimple);

        List<String> lines;
        try (ExtractorConsoleCapture console = new ExtractorConsoleCapture()) {
            run("console-progress-limits", request);
            lines = console.lines();
        }

        assertPairCheckProgress(lines, List.of("outgoing"));
    }

    // the progress lines of the individual pair checks of each direction: after every 10 checks, with the number of the checks made as the total;
    // the given directions have at least 10 checks
    private void assertPairCheckProgress(List<String> lines, List<String> directions) {
        // all pair checks, also of rdf:type with itself
        List<String> pairChecks = endpoint.getExecutedQueries().stream().filter(query -> query.startsWith("SELECT * WHERE {") && query.endsWith("LIMIT 1")).toList();
        Map<String, Long> checks = Map.of(
                "outgoing", pairChecks.stream().filter(query -> query.startsWith("SELECT * WHERE { ?x <")).count(),
                "following", pairChecks.stream().filter(query -> query.contains("?x. ?x <")).count(),
                "incoming", pairChecks.stream().filter(query -> query.startsWith("SELECT * WHERE { [] <") && !query.contains("?x. ?x <")).count());
        checks.forEach((direction, count) -> {
            if (directions.contains(direction)) {
                assertThat(count).as(direction).isGreaterThanOrEqualTo(10);
            }
            List<String> expected = new ArrayList<>();
            for (long checked = 10; checked <= count; checked += 10) {
                expected.add("test - " + checked + " of " + count + " " + direction + " pairs checking done");
            }
            assertThat(lines).filteredOn(line -> line.endsWith(" " + direction + " pairs checking done")).as(direction).containsExactlyElementsOf(expected);
        });
    }

    @Test
    void incomingPairCountsInDistinctMode() {
        addPropertiesWithCommonLiterals();
        failIncomingDiscovery();
        SchemaExtractorRequestDto request = request();
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.yes);

        Schema schema = run("incoming-pairs-distinct", request);

        assertThat(link(property(schema, "m"), INCOMING, "q")).isEqualTo(link("q", 1L, null));
        assertThat(incomingPairCounts("m", "q")).hasSize(2)
                .allMatch(query -> query.startsWith("SELECT (COUNT(*) as ?instances) WHERE { { SELECT DISTINCT ?x ?y") && query.contains("FILTER(!isLiteral(?x))"));
        assertThat(link(property(schema, "m"), INCOMING, "a")).isEqualTo(link("a", 1L, null));
        assertThat(incomingPairCounts("a", "m")).hasSize(2)
                .allMatch(query -> query.startsWith("SELECT (COUNT(*) as ?instances) WHERE { { SELECT DISTINCT ?x ?y") && !query.contains("FILTER"));
    }

    @Test
    void unknownLiteralCountIsTreatedAsPossibleLiterals() {
        addPropertiesWithCommonLiterals();
        failIncomingDiscovery();
        // m: the literal count and the literal check fail (count unknown; the URL value count fails too, otherwise the literal count would be
        // estimated from the triple count); q: only the literal count fails (estimated from the triple count 2 and the URL value count 1)
        endpoint.failWhen(query -> query.contains("?x " + iri("m") + " ?y. FILTER(isLiteral(?y))"));
        endpoint.failWhen(query -> query.contains("COUNT") && query.contains("?x " + iri("m") + " ?y. FILTER(!isLiteral(?y))"));
        endpoint.failWhen(query -> query.contains("COUNT") && query.contains("?x " + iri("q") + " ?y. FILTER(isLiteral(?y))"));

        Schema schema = run("incoming-pairs-unknown", request());

        assertThat(property(schema, "m").getDataTripleCount()).isNull();
        assertThat(property(schema, "q").getDataTripleCount()).isEqualTo(1L);
        assertThat(incomingPairChecks("m", "n")).singleElement().asString().contains("FILTER(!isLiteral(?x))");
        assertThat(incomingPairChecks("m", "q")).singleElement().asString().contains("FILTER(!isLiteral(?x))");
        assertThat(incomingPairChecks("a", "m")).singleElement().asString().doesNotContain("FILTER");
        assertThat(incomingPairChecks("a", "q")).singleElement().asString().doesNotContain("FILTER");
        assertThat(link(property(schema, "m"), INCOMING, "q")).isEqualTo(link("q", 1L, null));
        assertThat(link(property(schema, "m"), INCOMING, "n")).isNull();
    }

    @Test
    void failedIncomingPairQueriesAreReportedWithTheExecutedTemplate() {
        addPropertiesWithCommonLiterals();
        failIncomingDiscovery();
        // the checks of (m, n) and (a, c) and all counts of (m, q) and (a, m) fail
        endpoint.failWhen(query -> isPairCheck(query) && isIncomingPair(query, "m", "n"));
        endpoint.failWhen(query -> isPairCheck(query) && isIncomingPair(query, "a", "c"));
        endpoint.failWhen(query -> query.contains("COUNT") && (isIncomingPair(query, "m", "q") || isIncomingPair(query, "a", "m")));

        Schema schema = run("incoming-pairs-failed", request());

        assertThat(schema.getMessages()).filteredOn(message -> message.getMessageLevel() == MESSAGE && isType(message, "STRUCT_PP") && message.getQueryName().startsWith("CHECK_")).extracting(SchemaExtractorMessage::getQueryName)
                .containsExactlyInAnyOrder("CHECK_PROPERTY_INCOMING_PROPERTY_NONLITERAL", "CHECK_PROPERTY_INCOMING_PROPERTY");
        assertThat(schema.getMessages()).filteredOn(message -> message.getMessageLevel() == MESSAGE && isType(message, "COUNT")).extracting(SchemaExtractorMessage::getQueryName)
                .containsExactlyInAnyOrder("CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_NONLITERAL", "CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_NONLITERAL",
                        "CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES", "CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES");
        assertThat(link(property(schema, "m"), INCOMING, "q")).isEqualTo(link("q", null, null));
        assertThat(link(property(schema, "a"), INCOMING, "m")).isEqualTo(link("m", null, null));
    }

    @Test
    void distinctModeUsesDistinctTemplates() {
        endpoint.failWhen(fullQuery(OUTGOING, "b")).failWhen(fullQuery(OUTGOING, "sm"));
        endpoint.failWhen(SchemaExtractorPropertyRelationChecksTest::isOutgoingInstanceQuery);
        SchemaExtractorRequestDto request = request();
        request.setExactCountCalculations(SchemaExtractorRequestDto.DistinctQueryMode.yes);

        Schema schema = run("distinct", request);

        assertThat(link(property(schema, "b"), OUTGOING, "sm")).isEqualTo(link("sm", 4L, null));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.startsWith("SELECT (COUNT(*) as ?instances) WHERE { { SELECT DISTINCT ?x ?y WHERE {"));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains("SELECT DISTINCT ?x ?property ?y") && isInstanceQuery(query));
    }

    @Test
    void includedPropertiesRestrictAllQueries() {
        endpoint.failWhen(fullQuery(OUTGOING, "a"));
        SchemaExtractorRequestDto request = request();
        for (String name : List.of("a", "b", "c", "d", "m")) {
            request.getIncludedProperties().add(new SchemaExtractorRequestedPropertyDto(NS + name));
        }

        Schema schema = run("included", request);

        assertLinks(property(schema, "a"), OUTGOING, link("a", 3L, null), link("b", 2L, null), link("m", 2L, null));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> query.contains("?p2") && query.contains("VALUES ?p2 {"));
        assertThat(endpoint.getExecutedQueries()).anyMatch(query -> isInstanceQuery(query) && query.contains("VALUES ?property {"));
    }

    @Test
    void groupedResultWithUnboundKeyAndZeroCountIsEmpty() {
        // an unbound key with the count 0 is read as an empty result (as for the class-to-property checks), not as a failure
        endpoint.respondWhen(fullQuery(INCOMING, "c"), "{ \"head\": { \"vars\": [ \"p2\", \"instances\" ] }, \"results\": { \"bindings\": [ "
                + "{ \"instances\": { \"type\": \"literal\", \"datatype\": \"http://www.w3.org/2001/XMLSchema#integer\", \"value\": \"0\" } } ] } }");

        Schema schema = run("unbound-zero", request());

        assertThat(property(schema, "c").getIncomingProperties()).isEmpty();
        assertThat(quality(property(schema, "c"), INCOMING)).isEqualTo(7);
        assertThat(messages(schema, NOTE, "c")).isEmpty();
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
        request.setCalculatePropertyPropertyRelations(true);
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
        Property a = model.createProperty(NS + "a");
        Property b = model.createProperty(NS + "b");
        Property c = model.createProperty(NS + "c");
        Property d = model.createProperty(NS + "d");
        Property m = model.createProperty(NS + "m");
        Property big = model.createProperty(NS + "big");
        Property e = model.createProperty(NS + "e");
        Property sm = model.createProperty(NS + "sm");
        Property r = model.createProperty(NS + "r");

        Resource o1 = model.createResource(NS + "o1").addProperty(c, model.createResource(NS + "t1"));
        Resource o2 = model.createResource(NS + "o2").addProperty(c, model.createResource(NS + "t2"));
        Resource o3 = model.createResource(NS + "o3");
        model.createResource(NS + "s1").addProperty(RDF.type, model.createResource(NS + "K"))
                .addProperty(a, o1).addProperty(b, "1").addProperty(m, o1).addProperty(r, "2");
        model.createResource(NS + "s2").addProperty(a, o2).addProperty(b, "2").addProperty(m, "lit");
        model.createResource(NS + "s3").addProperty(a, o3);
        model.createResource(NS + "x1").addProperty(d, o1);
        for (int i = 0; i < BIG_SIZE; i++) {
            model.createResource(NS + "g" + i).addProperty(big, model.createResource(NS + "h" + i)).addProperty(e, "v" + i);
        }
        for (int i = 0; i < 4; i++) {
            model.createResource(NS + "w" + i).addProperty(sm, model.createResource(NS + "k" + i)).addProperty(b, "w" + i);
        }
        model.createResource().addProperty(r, "1");
        return model;
    }

    // y0 -n-> z1 and the literal of m; y1 -q-> o1 and the literal of m: m and q have the common objects o1 and the literal, n only the literal
    private void addPropertiesWithCommonLiterals() {
        Property n = data.createProperty(NS + "n");
        Property q = data.createProperty(NS + "q");
        data.createResource(NS + "y0").addProperty(n, data.createResource(NS + "z1")).addProperty(n, "lit");
        data.createResource(NS + "y1").addProperty(q, data.createResource(NS + "o1")).addProperty(q, "lit");
    }

    // no incoming relation query and no instance query works: all incoming pairs are left for the individual checks
    private void failIncomingDiscovery() {
        endpoint.failWhen(query -> query.contains("?p2 ?x"));
        endpoint.failWhen(query -> isInstanceQuery(query) && query.contains("?y ?property "));
    }

    // a query about the common objects of two properties, in any order
    private static boolean isIncomingPair(String query, String localName, String otherLocalName) {
        return List.of(List.of(localName, otherLocalName), List.of(otherLocalName, localName)).stream()
                .anyMatch(pair -> query.matches("(?s).*\\[\\] " + iri(pair.get(0)) + " \\?x .*(\\[\\]|\\?y) " + iri(pair.get(1)) + " \\?x.*"));
    }

    private List<String> incomingPairChecks(String localName, String otherLocalName) {
        return endpoint.getExecutedQueries().stream().filter(query -> isPairCheck(query) && isIncomingPair(query, localName, otherLocalName)).distinct().toList();
    }

    private List<String> incomingPairCounts(String localName, String otherLocalName) {
        return endpoint.getExecutedQueries().stream().filter(query -> query.contains("COUNT") && isIncomingPair(query, localName, otherLocalName)).distinct().toList();
    }

    // the full (not LIMIT) relation query of the reference property
    private static Predicate<String> fullQuery(String type, String localName) {
        String reference = switch (type) {
            case OUTGOING -> "?x " + iri(localName) + " []";
            case INCOMING -> "[] " + iri(localName) + " ?x";
            default -> "[] " + iri(localName) + " ?x }";
        };
        return query -> query.contains("?p2") && query.contains(reference) && !query.contains("LIMIT");
    }

    private static boolean isOutgoingInstanceQuery(String query) {
        return isInstanceQuery(query) && query.contains(" ?property ?y .");
    }

    // the individual existence check of a property pair
    private static boolean isPairCheck(String query) {
        return query.startsWith("SELECT * WHERE {") && query.endsWith("LIMIT 1") && query.contains(NS);
    }

    // an instance check query: a batch with a VALUES ?x clause, or a single instance query - the only grouped
    // query without ?x
    private static boolean isInstanceQuery(String query) {
        return query.contains("VALUES ?x") || ((query.contains("GROUP BY ?class") || query.contains("GROUP BY ?property")) && !query.contains("?x"));
    }

    private static String iri(String localName) {
        return "<" + NS + localName + ">";
    }

    private static boolean isType(SchemaExtractorMessage message, String type) {
        return message.getFunctionalityType() != null && message.getFunctionalityType().name().equalsIgnoreCase(type);
    }

    private static SchemaProperty property(Schema schema, String localName) {
        return schema.getProperties().stream().filter(property -> (NS + localName).equals(property.getFullName())).findFirst()
                .orElseThrow(() -> new AssertionError("property not found: " + localName));
    }

    private static List<SchemaPropertyLinkedPropertyDetails> links(SchemaProperty property, String type) {
        return switch (type) {
            case OUTGOING -> property.getOutgoingProperties();
            case INCOMING -> property.getIncomingProperties();
            default -> property.getFollowers();
        };
    }

    private static Integer quality(SchemaProperty property, String type) {
        return switch (type) {
            case OUTGOING -> property.getHasOutgoingPropertiesOK();
            case INCOMING -> property.getHasIncomingPropertiesOK();
            default -> property.getHasFollowersOK();
        };
    }

    private static Long limit(SchemaProperty property, String type) {
        return switch (type) {
            case OUTGOING -> property.getOutgoingLimit();
            case INCOMING -> property.getIncomingLimit();
            default -> property.getFollowersLimit();
        };
    }

    // name, count and count base of a relation, as a comparable string
    private static String link(String localNameOrIri, Long count, Long countBase) {
        String name = localNameOrIri.startsWith("http") ? localNameOrIri : NS + localNameOrIri;
        return name + " " + count + "/" + countBase;
    }

    private static String link(SchemaProperty property, String type, String localName) {
        return links(property, type).stream().filter(link -> (NS + localName).equals(link.getPropertyName()))
                .map(link -> link(link.getPropertyName(), link.getTripleCount(), link.getTripleCountBase())).findFirst().orElse(null);
    }

    private static void assertLinks(SchemaProperty property, String type, String... expected) {
        assertThat(links(property, type)).extracting(link -> link(link.getPropertyName(), link.getTripleCount(), link.getTripleCountBase()))
                .as(property.getFullName() + " " + type).containsExactlyInAnyOrder(expected);
    }

    private static List<SchemaExtractorMessage> messages(Schema schema, SchemaExtractorMessage.MessageLevel level, String localName) {
        return schema.getMessages().stream().filter(message -> message.getMessageLevel() == level)
                .filter(message -> (NS + localName).equals(message.getEntity())).toList();
    }

    // Writes the property-property results and the executed property-property queries (from the first one, repeated queries collapsed,
    // the known template differences of the two builds normalized), if -Dpp.dump.dir is given
    private void dump(String scenario, Schema schema) {
        String folder = System.getProperty("pp.dump.dir");
        if (folder == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        schema.getProperties().stream().sorted(Comparator.comparing(SchemaProperty::getFullName)).forEach(property -> {
            for (String type : List.of(OUTGOING, INCOMING, FOLLOWERS)) {
                lines.add(property.getFullName() + " " + type + " ok=" + quality(property, type) + " limit=" + limit(property, type));
                links(property, type).stream().map(link -> "    " + link(link.getPropertyName(), link.getTripleCount(), link.getTripleCountBase()))
                        .sorted().forEach(lines::add);
            }
        });
        Function<SchemaExtractorMessage, String> messageText = message -> message.getMessageLevel() + " "
                + (message.getFunctionalityType() == null ? null : message.getFunctionalityType().name().toUpperCase()) + " " + message.getEntity()
                + " " + message.getRelatedEntity() + " " + message.getQueryName() + " " + message.getMessage();
        schema.getMessages().stream().map(messageText).sorted().forEach(lines::add);
        // the queries are sorted: the two builds can process the properties in a different order
        List<String> queries = new ArrayList<>();
        boolean started = false;
        String previous = null;
        for (String query : endpoint.getExecutedQueries()) {
            started = started || query.contains("?p2");
            // the template texts are normalized (blank node checks, the COUNT form, spacing), so that builds whose templates differ there give the same dump
            String normalized = query.replace("SELECT (1 AS ?found) WHERE", "SELECT ?x WHERE").replaceAll("(?i)\\(COUNT\\(\\*\\) AS \\?instances\\)", "(COUNT(?x) as ?instances)")
                    .replaceAll("\\s+", " ").replaceAll(" \\.", ".").replaceAll("\\}\\s+(?=\\})", "}")
                    .replaceAll("^SELECT \\?y WHERE \\{ \\?x (<[^>]+>) \\?y\\. FILTER\\(isBlank\\(\\?y\\)\\) \\}", "SELECT ?x WHERE { ?y $1 ?x. FILTER(isBlank(?x)) }")
                    .trim();
            if (started && !normalized.equals(previous)) {
                queries.add("Q " + normalized);
            }
            previous = normalized;
        }
        queries.stream().sorted().forEach(lines::add);
        try {
            Files.createDirectories(Path.of(folder));
            Files.write(Path.of(folder, scenario + ".txt"), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
