package lv.lumii.obis.schema.services.extractor.v2;

import org.apache.jena.query.QueryFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The templates of the class-to-property checks must parse with all placeholders bound - both the built-in templates and the ones
 * in build/queries.properties (a template that does not parse is silently replaced by the built-in one, or the query fails).
 */
class ClassPropertyQueryTemplatesTest {

    // Maven runs the tests in target/test-classes (see pom.xml) and sets "basedir" to the project folder; an IDE usually runs them in the project folder
    private static final Path QUERIES_FILE = Path.of(System.getProperty("basedir", "."), "build", "queries.properties");

    private static final Map<String, String> PLACEHOLDERS = Map.of(
            "<property>", "<http://example.org/p>",
            "<classificationProperty>", "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>",
            "<sourceClass>", "<http://example.org/A>",
            "<targetClass>", "<http://example.org/B>",
            "<class>", "<http://example.org/A>",
            "<limit>", "1000",
            "<valuesClause>", "VALUES ?property { <http://example.org/p> <http://example.org/q> } ",
            "<classValuesClause>", "VALUES ?class { <http://example.org/A> <http://example.org/B> } ",
            "<instanceValuesClause>", "VALUES ?x { <http://example.org/a1> <http://example.org/a2> }");

    @ParameterizedTest
    @EnumSource(value = SchemaExtractorQueries.class, names = {
            "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT", "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_DISTINCT", "FIND_PROPERTY_SOURCES_WITHOUT_TRIPLE_COUNT",
            "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES", "FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT",
            "FIND_PROPERTY_SOURCE_TRIPLE_COUNT", "FIND_PROPERTY_SOURCE_TRIPLE_COUNT_DISTINCT", "CHECK_CLASS_AS_PROPERTY_SOURCE",
            "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS", "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT",
            "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS", "FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT",
            "FIND_INSTANCE_OUTGOING_PROPERTIES", "FIND_INSTANCE_OUTGOING_PROPERTIES_DISTINCT",
            "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT", "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_DISTINCT", "FIND_PROPERTY_TARGETS_WITHOUT_TRIPLE_COUNT",
            "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES", "FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT",
            "FIND_PROPERTY_TARGET_TRIPLE_COUNT", "FIND_PROPERTY_TARGET_TRIPLE_COUNT_DISTINCT", "CHECK_CLASS_AS_PROPERTY_TARGET",
            "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS", "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT",
            "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS", "FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT",
            "FIND_INSTANCE_INCOMING_PROPERTIES", "FIND_INSTANCE_INCOMING_PROPERTIES_DISTINCT",
            "FIND_PROPERTY_SUBJECTS_INSTANCES", "FIND_PROPERTY_OBJECTS_INSTANCES", "FIND_CLASS_INSTANCES", "FIND_CLASS_INSTANCES_WITH_LIMIT", "FIND_CLASS_IRI_INSTANCES_WITH_LIMIT",
            "CHECK_PROPERTY_BLANK_SUBJECTS", "CHECK_PROPERTY_BLANK_OBJECTS", "CHECK_CLASS_BLANK_INSTANCES"})
    void templatesParseWithBoundPlaceholders(SchemaExtractorQueries query) throws IOException {
        assertParses(query.name() + " (built-in)", query.getSparqlQuery());
        assertParses(query.name() + " (empty VALUES)", query.getSparqlQuery().replace("<valuesClause>", "").replace("<classValuesClause>", ""));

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
        assertThat(boundQuery).as(description).doesNotContain("Clause>");
        assertThatCode(() -> QueryFactory.create(boundQuery)).as(description + ": " + boundQuery).doesNotThrowAnyException();
    }
}
