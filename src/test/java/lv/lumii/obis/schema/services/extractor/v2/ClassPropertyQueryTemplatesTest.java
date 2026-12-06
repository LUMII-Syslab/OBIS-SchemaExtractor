package lv.lumii.obis.schema.services.extractor.v2;

import org.apache.jena.query.QueryFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The templates of the class-to-property and property-property checks must parse with all placeholders bound - both the built-in templates
 * and the ones in build/queries.properties (a template that does not parse is silently replaced by the built-in one, or the query fails).
 * The optional placeholders (VALUES clauses, filters, LIMIT clause) are checked both filled and empty.
 */
class ClassPropertyQueryTemplatesTest {

    // Maven runs the tests in target/test-classes (see pom.xml) and sets "basedir" to the project folder; an IDE usually runs them in the project folder
    private static final Path QUERIES_FILE = Path.of(System.getProperty("basedir", "."), "build", "queries.properties");

    private static final Map<String, String> PLACEHOLDERS = Map.ofEntries(
            Map.entry("<property>", "<http://example.org/p>"),
            Map.entry("<property2>", "<http://example.org/q>"),
            Map.entry("<classificationProperty>", "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>"),
            Map.entry("<sourceClass>", "<http://example.org/A>"),
            Map.entry("<targetClass>", "<http://example.org/B>"),
            Map.entry("<class>", "<http://example.org/A>"),
            Map.entry("<limit>", "1000"),
            Map.entry("<valuesClause>", "VALUES ?property { <http://example.org/p> <http://example.org/q> } "),
            Map.entry("<classValuesClause>", "VALUES ?class { <http://example.org/A> <http://example.org/B> } "),
            Map.entry("<instanceValuesClause>", "VALUES ?x { <http://example.org/a1> <http://example.org/a2> }"),
            Map.entry("<instance>", "<http://example.org/a1>"),
            Map.entry("<objectFilter>", "FILTER(!isLiteral(?x))"),
            Map.entry("<instanceFilter>", "FILTER(isIRI(?x))"),
            Map.entry("<limitClause>", "LIMIT 1000"));

    private static final List<String> OPTIONAL_PLACEHOLDERS = List.of("<valuesClause>", "<classValuesClause>", "<objectFilter>", "<instanceFilter>", "<limitClause>");

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorQueries.class, names = {
            "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT", "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_DISTINCT", "FIND_PROPERTY_SOURCES_WITHOUT_TRIPLE_COUNT",
            "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES", "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT",
            "FIND_CLASSES_FOR_SINGLE_INSTANCE", "FIND_CLASSES_FOR_SINGLE_INSTANCE_DISTINCT",
            "FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT_INSTANCE", "FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT_INSTANCE_DISTINCT",
            "FIND_CLASS_MEMBERSHIP_COUNTS_FOR_INSTANCES", "FIND_CLASS_MEMBERSHIP_COUNTS_FOR_INSTANCES_DISTINCT",
            "FIND_PROPERTY_SOURCE_TRIPLE_COUNT", "FIND_PROPERTY_SOURCE_TRIPLE_COUNT_DISTINCT", "CHECK_CLASS_AS_PROPERTY_SOURCE",
            "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS", "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT",
            "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS", "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT",
            "FIND_INSTANCE_OUTGOING_PROPERTIES", "FIND_INSTANCE_OUTGOING_PROPERTIES_DISTINCT",
            "FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES", "FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES_DISTINCT",
            "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT", "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_DISTINCT", "FIND_PROPERTY_TARGETS_WITHOUT_TRIPLE_COUNT",
            "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES", "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT",
            "FIND_PROPERTY_TRIPLE_COUNT_FOR_OBJECT_INSTANCE", "FIND_PROPERTY_TRIPLE_COUNT_FOR_OBJECT_INSTANCE_DISTINCT",
            "FIND_PROPERTY_TARGET_TRIPLE_COUNT", "FIND_PROPERTY_TARGET_TRIPLE_COUNT_DISTINCT", "CHECK_CLASS_AS_PROPERTY_TARGET",
            "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS", "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT",
            "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS", "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT",
            "FIND_INSTANCE_INCOMING_PROPERTIES", "FIND_INSTANCE_INCOMING_PROPERTIES_DISTINCT",
            "FIND_SINGLE_INSTANCE_INCOMING_PROPERTIES", "FIND_SINGLE_INSTANCE_INCOMING_PROPERTIES_DISTINCT",
            "FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT", "FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT",
            "FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT", "FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT",
            "FIND_PROPERTY_SUBJECTS_INSTANCES", "FIND_PROPERTY_OBJECTS_INSTANCES", "FIND_CLASS_INSTANCES", "FIND_CLASS_INSTANCES_WITH_LIMIT", "FIND_CLASS_IRI_INSTANCES_WITH_LIMIT",
            "CHECK_PROPERTY_BLANK_SUBJECTS", "CHECK_PROPERTY_BLANK_OBJECTS", "CHECK_CLASS_BLANK_INSTANCES",
            "FIND_PROPERTY_OUTGOING_PROPERTIES", "FIND_PROPERTY_OUTGOING_PROPERTIES_DISTINCT",
            "FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS", "FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS_DISTINCT",
            "CHECK_PROPERTY_OUTGOING_PROPERTY", "CHECK_PROPERTY_OUTGOING_PROPERTY_TRIPLES", "CHECK_PROPERTY_OUTGOING_PROPERTY_TRIPLES_DISTINCT",
            "FIND_PROPERTY_INCOMING_PROPERTIES", "FIND_PROPERTY_INCOMING_PROPERTIES_DISTINCT",
            "FIND_PROPERTY_INCOMING_PROPERTIES_WITH_LIMITS", "FIND_PROPERTY_INCOMING_PROPERTIES_WITH_LIMITS_DISTINCT",
            "CHECK_PROPERTY_INCOMING_PROPERTY", "CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES", "CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_DISTINCT",
            "CHECK_PROPERTY_INCOMING_PROPERTY_NONLITERAL", "CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_NONLITERAL", "CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_DISTINCT_NONLITERAL",
            "FIND_PROPERTY_FOLLOWERS", "FIND_PROPERTY_FOLLOWERS_DISTINCT", "FIND_PROPERTY_FOLLOWERS_WITH_LIMITS", "FIND_PROPERTY_FOLLOWERS_WITH_LIMITS_DISTINCT",
            "CHECK_PROPERTY_FOLLOWER", "CHECK_PROPERTY_FOLLOWER_TRIPLES", "CHECK_PROPERTY_FOLLOWER_TRIPLES_DISTINCT",
            "FIND_PROPERTY_SUBJECTS_INSTANCES_FOR_RELATIONS", "FIND_PROPERTY_OBJECTS_INSTANCES_FOR_RELATIONS",
            "COUNT_PROPERTY_URL_VALUES_LIMITS", "FIND_PROPERTY_VALUE_TRIPLES_WITH_LIMIT", "COUNT_PROPERTY_URL_VALUES_FOR_SOURCE_LIMITS", "FIND_PROPERTY_VALUE_TRIPLES_FOR_SOURCE_WITH_LIMIT"})
    void templatesParseWithBoundPlaceholders(SchemaExtractorQueries query) throws IOException {
        assertParses(query.name() + " (built-in)", query.getSparqlQuery());
        String withoutOptionalParts = query.getSparqlQuery();
        for (String placeholder : OPTIONAL_PLACEHOLDERS) {
            withoutOptionalParts = withoutOptionalParts.replace(placeholder, "");
        }
        assertParses(query.name() + " (empty optional parts)", withoutOptionalParts);

        Properties queriesFile = new Properties();
        try (InputStream in = Files.newInputStream(QUERIES_FILE)) {
            queriesFile.load(in);
        }
        String fileQuery = queriesFile.getProperty(query.name());
        assertThat(fileQuery).as(query.name() + " in " + QUERIES_FILE).isNotNull();
        assertParses(query.name() + " (" + QUERIES_FILE + ")", fileQuery);
    }

    private static void assertParses(String description, String template) {
        String query = template;
        for (Map.Entry<String, String> placeholder : PLACEHOLDERS.entrySet()) {
            query = query.replace(placeholder.getKey(), placeholder.getValue());
        }
        String boundQuery = query;
        assertThat(boundQuery).as(description).doesNotContain("Clause>").doesNotContain("Filter>").doesNotContain("<property2>");
        assertThatCode(() -> QueryFactory.create(boundQuery)).as(description + ": " + boundQuery).doesNotThrowAnyException();
    }
}
