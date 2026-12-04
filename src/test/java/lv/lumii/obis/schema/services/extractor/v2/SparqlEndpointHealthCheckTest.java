package lv.lumii.obis.schema.services.extractor.v2;

import lv.lumii.obis.schema.model.v2.Schema;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorRequestDto;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Health check requests against an in-memory SPARQL endpoint: every health check is a new query
 * (a time stamp and a sequence number in the selected literal) and is sent with "Cache-Control: no-cache, no-store", so that no cache
 * (of the endpoint or of a proxy) can answer it; the regular queries are sent without this header.
 */
class SparqlEndpointHealthCheckTest {

    private static final String NS = "http://example.org/health#";
    private static final Pattern TOKEN_QUERY = Pattern.compile(
            "SELECT \\(\"(\\d{4}-\\d{2}-\\d{2}T[^\"]+Z)-(\\d+)\" AS \\?probe\\) WHERE \\{\\?a \\?b \\?c\\} LIMIT 1");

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
    void everyHealthCheckIsANewQueryWithIncreasingSequenceNumber() {
        SparqlEndpointProcessor processor = new SparqlEndpointProcessor();
        SchemaExtractorRequestDto request = request();

        assertThat(processor.checkEndpointHealthQuery(request)).isTrue();
        assertThat(processor.checkEndpointHealthQuery(request)).isTrue();

        List<String> queries = endpoint.getHealthCheckQueries();
        assertThat(queries).hasSize(2).doesNotHaveDuplicates().allMatch(query -> TOKEN_QUERY.matcher(query.trim()).matches());
        assertThat(sequenceNumber(queries.get(1))).isGreaterThan(sequenceNumber(queries.get(0)));
        assertThat(endpoint.getCacheControlHeaders()).containsExactly("health no-cache, no-store", "health no-cache, no-store");
    }

    @Test
    void healthChecksOfAnExtractionAreNewQueriesWithoutCacheAndRegularQueriesKeepTheirHeaders() {
        SchemaExtractorRequestDto request = request();
        // a failing query makes the processor check the endpoint health before its retry
        endpoint.failWhen(text -> text.contains("FAIL_FIND_PROPERTY_MAX_CARDINALITY"));
        String template = SchemaExtractorQueries.FIND_PROPERTY_MAX_CARDINALITY.getSparqlQuery();
        request.getQueries().put("FIND_PROPERTY_MAX_CARDINALITY",
                template.replaceFirst("(?i)WHERE\\s*\\{", "WHERE { FILTER(\"FAIL_FIND_PROPERTY_MAX_CARDINALITY\" != \"\") "));

        SchemaExtractor extractor = new SchemaExtractor();
        extractor.setSparqlEndpointProcessor(new SparqlEndpointProcessor());
        extractor.setObjectConversionService(new ObjectConversionService());
        Schema schema = extractor.extractSchema(request);

        assertThat(schema.getProperties()).anyMatch(property -> (NS + "p").equals(property.getFullName()));
        // the initial GET / POST probes and the checks before the retries of the failed query
        List<String> queries = endpoint.getHealthCheckQueries();
        assertThat(queries).hasSizeGreaterThanOrEqualTo(3).doesNotHaveDuplicates().allMatch(query -> TOKEN_QUERY.matcher(query.trim()).matches());
        List<String> headers = endpoint.getCacheControlHeaders();
        assertThat(headers).filteredOn(header -> header.startsWith("health ")).hasSize(queries.size()).containsOnly("health no-cache, no-store");
        assertThat(headers).filteredOn(header -> header.startsWith("query ")).isNotEmpty().containsOnly("query -");
    }

    private static long sequenceNumber(String query) {
        Matcher matcher = TOKEN_QUERY.matcher(query.trim());
        assertThat(matcher.matches()).isTrue();
        return Long.parseLong(matcher.group(2));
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
        request.setComputeBlankNodeStatistics(SchemaExtractorRequestDto.BlankNodeMode.no);
        request.setCalculateImportanceIndexes(SchemaExtractorRequestDto.ImportantIndexesMode.no);
        request.setCalculateClosedClassSets(false);
        request.setCalculateCardinalities(SchemaExtractorRequestDto.CalculatePropertyFeatureMode.propertyLevelOnly);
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
        Resource classA = model.createResource(NS + "A");
        Property p = model.createProperty(NS + "p");
        Resource b1 = model.createResource(NS + "b1");
        model.createResource(NS + "a1").addProperty(RDF.type, classA).addProperty(p, b1);
        model.createResource(NS + "a2").addProperty(RDF.type, classA).addProperty(p, b1);
        return model;
    }
}
