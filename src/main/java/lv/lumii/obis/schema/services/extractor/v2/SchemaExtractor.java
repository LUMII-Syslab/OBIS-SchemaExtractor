package lv.lumii.obis.schema.services.extractor.v2;

import com.google.common.collect.Lists;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import lv.lumii.obis.schema.constants.SchemaConstants;
import lv.lumii.obis.schema.model.v2.*;
import lv.lumii.obis.schema.services.ObjectConversionService;
import lv.lumii.obis.schema.services.SchemaUtil;
import lv.lumii.obis.schema.services.SparqlEndpointException;
import lv.lumii.obis.schema.services.common.SparqlEndpointProcessor;
import lv.lumii.obis.schema.services.common.SparqlQueryBuilder;
import lv.lumii.obis.schema.services.common.dto.QueryResponse;
import lv.lumii.obis.schema.services.common.dto.QueryResponseError;
import lv.lumii.obis.schema.services.common.dto.QueryResult;
import lv.lumii.obis.schema.services.common.dto.QueryResultObject;
import lv.lumii.obis.schema.services.extractor.dto.*;
import lv.lumii.obis.schema.services.extractor.v2.dto.*;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.FileInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static lv.lumii.obis.schema.constants.SchemaConstants.*;
import static lv.lumii.obis.schema.services.extractor.v2.SchemaExtractorQueries.*;
import static org.apache.commons.lang3.BooleanUtils.*;
import static lv.lumii.obis.schema.services.extractor.dto.SchemaExtractorMessage.MessageLevel.*;

@Slf4j
@Service
public class SchemaExtractor {

    private static final Comparator<String> nullSafeStringComparator = Comparator.nullsLast(String::compareTo);
    private static final Comparator<Long> nullSafeLongComparator = Comparator.nullsLast(Long::compareTo);

    private enum LinkedClassType {SOURCE, TARGET, PAIR_SOURCE, PAIR_TARGET}

    private static final List<Long> sampleLimits = List.of(1000000L, 100000L, 10000L, 1000L);

    private static final String PROPERTY_TYPE_PROCESSING = " - calculating property type %d/%d [%s]";
    private static final String PROPERTY_INITIAL_PROCESSING = " - calculating property subjects/objects and blank nodes %d/%d [%s]";
    private static final String PROPERTY_PROCESSING = " - processing property %d/%d [%s]";
    // the prefix of the procedure names in the console during the second class-to-property pass
    private static final String EXTRA_CP_ANALYSIS = "Extra CP analysis: ";

    private static final String INVALID_URI = "invalidURI";

    // Quality marks of the class-to-property checks (sourceClassesOK, targetClassesOK, outgoingPropertiesOK, incomingPropertiesOK) and of the
    // property-property checks (hasOutgoingPropertiesOK, hasIncomingPropertiesOK, hasFollowersOK):
    // 7 - success, 6 - manually checked (reserved), 5 - instance based check with some omissions, 4 - limit based success (outside checked),
    // 3 - limit based success, outside skipped (reserved for the class-to-property checks), 2/1/0 - by the count of failed (unresolved) pair checks
    // (see classPropertyFailureQuality); 1 is also an instance based property-property check with less than 30% of the instances covered
    private static final int QUALITY_OK = 7;
    private static final int QUALITY_INSTANCE_BASED = 5;
    private static final int QUALITY_LIMIT_BASED = 4;
    private static final int QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED = 3;
    private static final int QUALITY_PARTIAL = 1;

    // Count marks of a property in the class-to-property checks (internal): all counts known, some counts known, no counts known
    private static final int COUNTS_OK = 3;
    private static final int COUNTS_PARTIAL = 2;
    private static final int COUNTS_NONE = 0;

    private static final List<Long> classPropertyLimits = List.of(1000L, 3000L, 10000L, 100000L, 1000000L, 10000000L);
    // the LIMITs on the class instances in the property discovery from classes, tried after a failed query of the full class;
    // they are class based check LIMITs too (classPropertyLimits), so that their counts can be reused there
    private static final List<Long> classPropertyDiscoveryLimits = List.of(1000000L, 100000L, 10000L, 3000L, 1000L);
    // properties and classes with at most this many distinct subjects/objects/instances are checked by their instances, if other checks fail
    private static final int SMALL_ENTITY_SIZE = 1000;
    // a query failing in every attempt after a longer run is taken as a sign that the checked assertion holds
    // (the cardinality 1 with estimateCardinalities, a closed source / target with estimateClosedSourceTarget, a domain / range with estimateDomainRange)
    private static final long ESTIMATE_FAILURE_SECONDS = 45;
    // the message text of a cardinality set from a failed query (withdrawn by a class level counterexample, see clearCardinalityInferenceText)
    private static final String CARDINALITY_ESTIMATE_TEXT = "The cardinality has been set on the basis of the query failure";
    // the same for a query whose last attempt answered with an empty HTTP 200 body (not confirmed as an empty answer by an ASK)
    private static final String EMPTY_CARDINALITY_ESTIMATE_TEXT = "Cardinality estimate introduced on the basis of a failed empty response.";
    // the class based checks are restricted to the properties not handled by the property based check, if there are not more of them than this
    private static final int MAX_RESIDUAL_PROPERTIES = 10;

    // per property and per class steps of the class-to-property checks are logged only in the server log files (see logback-spring.xml)
    private static final org.slf4j.Logger detailLog = org.slf4j.LoggerFactory.getLogger(SchemaExtractor.class.getName() + ".detail");

    @Autowired
    @Setter
    @Getter
    protected SparqlEndpointProcessor sparqlEndpointProcessor;

    @Autowired
    @Setter
    @Getter
    private ObjectConversionService objectConversionService;

    @Nonnull
    public Schema extractSchema(@Nonnull SchemaExtractorRequestDto request) {
        validateEndpointHealth(request);

        Schema schema = initializeSchema(request);
        Map<String, String> prefixMap = new HashMap<>();
        Map<String, SchemaExtractorClassNodeInfo> graphOfClasses = new HashMap<>();

        buildClasses(request, schema, graphOfClasses);
        buildProperties(request, schema, graphOfClasses);
        buildInstanceNamespaces(request, schema);
        buildPrefixMap(request, prefixMap);
        buildNamespaceMap(request, schema, prefixMap);
        buildLabels(request, schema, prefixMap);

        return schema;
    }

    protected Schema initializeSchema(@Nonnull SchemaExtractorRequestDto request) {
        Schema schema = new Schema();
        schema.setName((StringUtils.isNotEmpty(request.getGraphName())) ? request.getGraphName() + "_Schema" : "Schema");
        schema.setExecutionParameters(request);
        return schema;
    }

    // Probe both methods independently and start regular queries with GET whenever its health check succeeds.
    protected void validateEndpointHealth(@Nonnull SchemaExtractorRequestDto request) {
        if (request.getSkipCertificateValidation()) {
            log.warn(String.format("HTTPS certificate validation is disabled for the endpoint [ %s ] (skipCertificateValidation=true) - " +
                    "the endpoint identity is not verified", SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName())));
        }
        request.setPostMethod(Boolean.FALSE);
        QueryResponse getResponse = sparqlEndpointProcessor.checkEndpointHealth(request);
        boolean getAvailable = SparqlEndpointProcessor.isHealthy(getResponse);
        request.setPostMethod(Boolean.TRUE);
        QueryResponse postResponse = sparqlEndpointProcessor.checkEndpointHealth(request);
        boolean postAvailable = SparqlEndpointProcessor.isHealthy(postResponse);
        request.setGetMethodAvailable(getAvailable);
        request.setPostMethodAvailable(postAvailable);
        if (getAvailable || postAvailable) {
            request.setPostMethod(!getAvailable);
            log.info(String.format("The endpoint [ %s ] is available - schema extractor execution [ %s ] starts with %s requests (GET available: %s; POST available: %s)",
                    SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName()), request.getCorrelationId(),
                    request.getPostMethod() ? "POST" : "GET", getAvailable, postAvailable));
            return;
        }

        // a certificate problem will not go away by retrying - tell the user what is wrong and how to proceed
        String certificateError = ObjectUtils.firstNonNull(certificateError(getResponse), certificateError(postResponse));
        if (certificateError != null) {
            log.error(certificateError);
            throw new SparqlEndpointException(certificateError);
        }

        String stoppingError = String.format("The endpoint [ %s ] is not available for GET and POST requests, stopping the schema extraction for the request [ %s ]",
                SchemaUtil.getEndpointLinkText(request.getEndpointUrl(), request.getGraphName()), request.getCorrelationId());
        log.error(stoppingError);
        throw new SparqlEndpointException(stoppingError);
    }

    @Nullable
    private static String certificateError(@Nonnull QueryResponse response) {
        return response.getQueryResponseError() != null ? response.getQueryResponseError().getCertificateError() : null;
    }

    protected void buildClasses(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses) {
        log.info(request.getCorrelationId() + " - findAllClassesWithInstanceCount");

        List<SchemaClass> classes = new ArrayList<>();

        // if the request does not include the list of classes - read from the SPARQL endpoint
        if (isTrue(request.getIncludedClasses().isEmpty())) {
            readClassesFromEndpoint(request, schema, classes);
            if (SchemaExtractorRequestDto.DistinctQueryMode.no.equals(request.getExactCountCalculations()) && request.getCalculateDistinctTriples()) {
                calculateDistinctInstancesForClasses(request, schema, classes);
            }
        } else {
            // else read classes from the request
            for (SchemaExtractorRequestedClassDto includedClass : request.getIncludedClasses()) {
                if (!SchemaUtil.isValidURI(includedClass.getClassName())) {
                    log.error(request.getCorrelationId() + " - invalid class URI will not be processed - " + includedClass.getClassName());
                    addInvalidUriMessage(schema, includedClass.getClassName());
                    continue;
                }
                if (!isNotExcludedResource(includedClass.getClassName(), request.getExcludedNamespaces())) {
                    continue;
                }
                if (SchemaUtil.getLongValueFromString(includedClass.getInstanceCount()) > 0L) {
                    addClass(null, includedClass.getClassName(), includedClass.getInstanceCount(), null, classes, request);
                } else {
                    for (String classificationProperty : request.getAllClassificationProperties()) {
                        SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_INSTANCE_COUNT_FOR_CLASS, FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT);
                        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, includedClass.getClassName(), false);
                        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
                            String instancesCountStr = queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                            if (SchemaUtil.getLongValueFromString(instancesCountStr) > 0L) {
                                addClass(null, includedClass.getClassName(), instancesCountStr, classificationProperty, classes, request);
                                break;
                            }
                        } else {
                            addExtractionMessage(schema, MESSAGE, query == FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT ? SchemaExtractorMessage.FunctionalityType.DISTINCT : SchemaExtractorMessage.FunctionalityType.COUNT,
                                    includedClass.getClassName(), null, queryBuilder);
                        }
                    }

                    if (SchemaExtractorRequestDto.DistinctQueryMode.no.equals(request.getExactCountCalculations()) && request.getCalculateDistinctTriples()) {
                        for (SchemaClass clazz : classes) {
                            if (clazz.getDistinctInstances() == null) {
                                readDistinctInstanceCountForClass(request, schema, clazz);
                            }
                        }
                    }
                }
            }
            log.info(request.getCorrelationId() + String.format(" - processed %d classes from the request input", classes.size()));
        }

        if (classes.isEmpty() && request.getRequireClasses()) {
            log.error(request.getCorrelationId() + " - no classes were found, stopping the schema extractor");
            throw new SparqlEndpointException("No classes were found from the endpoint, stopping the schema extractor. If you want to proceed with the schema extraction without classes, please set [requireClasses=false]");
        }

        schema.setClasses(classes);

        // the incoming triple counts of the classes, independent of the property checks
        determineIncomingTripleCountsForClasses(schema, request);

        // check if for all classes distinct triple counts were found
        boolean allClassesHaveDistinctCounts = false;
        if (SchemaExtractorRequestDto.DistinctQueryMode.no.equals(request.getExactCountCalculations()) && request.getCalculateDistinctTriples()) {
            allClassesHaveDistinctCounts = true;
            for (SchemaClass clazz : classes) {
                if (clazz.getDistinctInstances() == null) {
                    allClassesHaveDistinctCounts = false;
                    break;
                }
            }
        }

        if (isTrue(request.getCalculateSubClassRelations())) {

            for (SchemaClass c : classes) {
                Long classInstanceCount = c.getInstanceCount();
                if (allClassesHaveDistinctCounts) {
                    classInstanceCount = c.getDistinctInstances();
                }
                graphOfClasses.put(c.getFullName(), new SchemaExtractorClassNodeInfo(c.getFullName(), classInstanceCount, c.getClassificationProperty(), c.getIsLiteral()));
            }

            // find intersection classes
            log.info(request.getCorrelationId() + " - findIntersectionClassesAndUpdateClassNeighbors");
            findIntersectionClassesAndUpdateClassNeighbors(schema, classes, graphOfClasses, request, allClassesHaveDistinctCounts);

            // sort classes by neighbors  size and instances count (ascending)
            log.info(request.getCorrelationId() + " - sortClassesByNeighborsSizeAndInstanceCountAscending");
            graphOfClasses = sortGraphOfClassesByNeighborsSizeAsc(graphOfClasses);

            // find superclasses
            log.info(request.getCorrelationId() + " - calculateSuperclassRelations");
            processSuperclasses(schema, graphOfClasses, classes, request);

            // validate and update classes for multiple inheritance cases
            if (isTrue(request.getCalculateMultipleInheritanceSuperclasses())) {
                log.info(request.getCorrelationId() + " - updateMultipleInheritanceSuperclasses");
                updateMultipleInheritanceSuperclasses(schema, graphOfClasses, classes, request);
            }

            // add intersection classes to the result schema
            if (SchemaExtractorRequestDto.ShowIntersectionClassesMode.yes.equals(request.getAddIntersectionClasses())) {
                for (SchemaClass clazz : classes) {
                    List<SchemaExtractorIntersectionClassDto> intersectionClasses = graphOfClasses.get(clazz.getFullName()).getNeighbors();
                    clazz.getIntersectionClasses().addAll(intersectionClasses.stream().map(
                            intersectionClass -> new SchemaIntersactionClass(intersectionClass.getClassName(), intersectionClass.getInstanceCount())
                    ).collect(Collectors.toList()));
                }
            }
        }

        if (SchemaExtractorRequestDto.BlankNodeMode.full.equals(request.getComputeBlankNodeStatistics())) {
            validateBlankNodesForClasses(schema, request);
            if (BooleanUtils.isNotFalse(schema.getHasBlankNodeSubjects())) {
                determineBlankValuesForClasses(schema, request);
            }
        }
    }

    // The incoming triple count of a class: the triples (of any property) with an instance of the class as the object. Per classification
    // property one grouped query (with included classes, restricted to them; a class not in the answer has 0); if it fails (INFO),
    // a query per class (MESSAGE if it fails too, the count stays empty)
    private void determineIncomingTripleCountsForClasses(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request) {
        Map<String, Map<String, SchemaClass>> classesByClassificationProperty = new LinkedHashMap<>();
        for (SchemaClass clazz : schema.getClasses()) {
            Map<String, SchemaClass> classesByName = classesByClassificationProperty.get(clazz.getClassificationProperty());
            if (classesByName == null) {
                classesByName = new LinkedHashMap<>();
                classesByClassificationProperty.put(clazz.getClassificationProperty(), classesByName);
            }
            classesByName.put(clazz.getFullName(), clazz);
        }
        for (Map.Entry<String, Map<String, SchemaClass>> entry : classesByClassificationProperty.entrySet()) {
            Map<String, SchemaClass> classesByName = entry.getValue();
            String classValuesClause = StringUtils.EMPTY;
            if (!request.getIncludedClasses().isEmpty()) {
                StringBuilder clause = new StringBuilder("VALUES ?" + SPARQL_QUERY_BINDING_NAME_CLASS + " { ");
                for (SchemaClass clazz : classesByName.values()) {
                    clause.append(isTrue(clazz.getIsLiteral()) ? clazz.getFullName() : SchemaUtil.addAngleBracketsToString(clazz.getFullName())).append(" ");
                }
                classValuesClause = clause.append("} ").toString();
            }
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_INCOMING_TRIPLES_FOR_CLASSES.name()), COUNT_INCOMING_TRIPLES_FOR_CLASSES)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, entry.getKey())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_VALUES, classValuesClause);
            Map<String, Long> counts = readGroupedCounts(sparqlEndpointProcessor.read(request, queryBuilder), SPARQL_QUERY_BINDING_NAME_CLASS, classesByName.keySet(), true);
            if (counts != null) {
                for (SchemaClass clazz : classesByName.values()) {
                    clazz.setIncomingTripleCount(counts.getOrDefault(clazz.getFullName(), 0L));
                }
                continue;
            }
            addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.COUNT, null, null, queryBuilder);
            for (SchemaClass clazz : classesByName.values()) {
                determineIncomingTripleCountForClass(schema, request, clazz);
            }
        }
    }

    private void determineIncomingTripleCountForClass(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaClass clazz) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_INCOMING_TRIPLES_FOR_CLASS.name()), COUNT_INCOMING_TRIPLES_FOR_CLASS)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_FULL, clazz.getFullName(), clazz.getIsLiteral());
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        Long count = !queryResponse.hasErrors() && queryResponse.getResults().size() == 1
                ? parseCount(queryResponse.getResults().get(0).getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT)) : null;
        if (count != null) {
            clazz.setIncomingTripleCount(count);
        } else {
            addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.COUNT, clazz.getFullName(), null, queryBuilder);
        }
    }

    protected void readClassesFromEndpoint(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull List<SchemaClass> classes) {
        log.info(request.getCorrelationId() + " - readClassesFromEndpoint");

        for (String classificationProperty : request.getAllClassificationProperties()) {

            // read all classes with instance counts
            SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_CLASSES_WITH_INSTANCE_COUNT, FIND_CLASSES_WITH_INSTANCE_COUNT_DISTINCT);
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            boolean foundClassWithInstanceCounts = true;
            if (queryResponse.hasErrors() && queryResponse.getResults().isEmpty()) {
                if (query == FIND_CLASSES_WITH_INSTANCE_COUNT_DISTINCT) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.DISTINCT, null, null, queryBuilder, "Reading classes with distinct instance counts not successful");
                } else {
                    addExtractionMessage(schema, WARNING, SchemaExtractorMessage.FunctionalityType.STRUCT, null, null, queryBuilder, "Reading classes with instance counts not successful");
                }
                foundClassWithInstanceCounts = false;
            } else {
                List<SchemaClass> resultClasses = processClassesWithEndpointData(queryResponse.getResults(), request, classificationProperty, schema);
                classes.addAll(resultClasses);
                // validate whether statistics query returned the full list of classes
                if (request.getValidateClassesList()) {
                    validateClassesFromEndpoint(request, schema, classes, classificationProperty, resultClasses.size());
                } else {
                    log.info(request.getCorrelationId() + String.format(" - found total %d classes with classification property %s", resultClasses.size(), classificationProperty));
                }
            }
            // if statistics query returns error then read all classes and read instance count separately for each class
            if (!foundClassWithInstanceCounts) {
                queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_CLASSES.name()), FIND_CLASSES)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty);
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors() && queryResponse.getResults().isEmpty()) {
                    addExtractionMessage(schema, ERROR, SchemaExtractorMessage.FunctionalityType.STRUCT,
                            null, null, queryBuilder,
                            "Reading classes without instance counts not successful");
                } else {
                    int totalClasses = 0;
                    for (QueryResult queryResult : queryResponse.getResults()) {
                        QueryResultObject classNameObject = queryResult.getResultObject(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                        if (classNameObject == null) {
                            continue;
                        }
                        if (!classNameObject.getIsLiteral() && !SchemaUtil.isValidURI(classNameObject.getValue())) {
                            log.error(request.getCorrelationId() + " - invalid class URI will not be processed - " + classNameObject.getValue());
                            addInvalidUriMessage(schema, classNameObject.getValue());
                            continue;
                        }
                        if (!isNotExcludedResource(classNameObject.getValue(), request.getExcludedNamespaces())) {
                            continue;
                        }
                        boolean addedClass = readInstanceCountForClass(request, schema, classNameObject, classificationProperty, classes);
                        if (addedClass) totalClasses++;
                    }
                    log.info(request.getCorrelationId() + String.format(" - found total %d classes with classification property %s", totalClasses, classificationProperty));
                }
            }
        }
        if (!classes.isEmpty()) {
            log.info(request.getCorrelationId() + String.format(" - found total %d classes", classes.size()));
        }
    }

    protected void calculateDistinctInstancesForClasses(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull List<SchemaClass> classes) {
        log.info(request.getCorrelationId() + " - calculateDistinctInstancesForClasses");

        boolean foundClassWithInstanceCounts = true;
        for (String classificationProperty : request.getAllClassificationProperties()) {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_CLASSES_WITH_INSTANCE_COUNT_DISTINCT.name()), FIND_CLASSES_WITH_INSTANCE_COUNT_DISTINCT)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors() && queryResponse.getResults().isEmpty()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                        null, null, queryBuilder);
                foundClassWithInstanceCounts = false;
            } else {
                for (QueryResult queryResult : queryResponse.getResults()) {
                    QueryResultObject classNameObject = queryResult.getResultObject(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                    if (classNameObject == null) {
                        continue;
                    }
                    SchemaClass clazz = findClassByFullName(classes, classNameObject.getFullName());
                    if (clazz != null) {
                        Long distinctCount = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                        if (distinctCount > 0L) {
                            clazz.setDistinctInstances(distinctCount);
                        }
                    }
                }
            }
        }
        if (!foundClassWithInstanceCounts) {
            for (SchemaClass clazz : classes) {
                if (clazz.getDistinctInstances() == null) {
                    readDistinctInstanceCountForClass(request, schema, clazz);
                }
            }
        }
    }

    protected void validateClassesFromEndpoint(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull List<SchemaClass> classes,
                                               @Nonnull String classificationProperty, int classesCountFromStatisticsQuery) {
        log.info(request.getCorrelationId() + " - validateListOfClasses");
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_CLASSES.name()), FIND_CLASSES)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);

        // if cannot find all classes then use the classes found by statistics query
        if (queryResponse.hasErrors() && queryResponse.getResults().isEmpty()) {
            addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.STRUCT,
                    null, null, queryBuilder,
                    "Reading classes without instance count (as a cross-check) not successful");
            log.info(request.getCorrelationId() + String.format(" - found total %d classes with classification property %s", classesCountFromStatisticsQuery, classificationProperty));
        } else {
            // combine results of both queries
            int classesFromSimpleQuery = 0;
            for (QueryResult queryResult : queryResponse.getResults()) {
                QueryResultObject classNameObject = queryResult.getResultObject(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                if (classNameObject == null) {
                    continue;
                }
                if (!classNameObject.getIsLiteral() && !SchemaUtil.isValidURI(classNameObject.getValue())) {
                    log.error(request.getCorrelationId() + " - invalid class URI will not be processed - " + classNameObject.getValue());
                    continue;
                }
                if (!isNotExcludedResource(classNameObject.getValue(), request.getExcludedNamespaces())) {
                    continue;
                }
                if (findClassByFullName(classes, classNameObject.getFullName()) == null) {
                    boolean addedClass = readInstanceCountForClass(request, schema, classNameObject, classificationProperty, classes);
                    if (addedClass) classesFromSimpleQuery++;
                }
            }
            if (classesFromSimpleQuery > 0) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT,
                        null, null, queryBuilder,
                        "Found more classes than FIND_CLASSES_WITH_INSTANCE_COUNT")
                        .setExtra("count=" + classesFromSimpleQuery);
                log.info(request.getCorrelationId() + String.format(" - FIND_CLASSES found %d more classes than FIND_CLASSES_WITH_INSTANCE_COUNT for classification property %s", classesFromSimpleQuery, classificationProperty));
            }
            log.info(request.getCorrelationId() + String.format(" - found total %d classes with classification property %s", classesCountFromStatisticsQuery + classesFromSimpleQuery, classificationProperty));
        }
    }

    protected boolean readInstanceCountForClass(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull QueryResultObject classNameObject,
                                                @Nonnull String classificationProperty, @Nonnull List<SchemaClass> classes) {
        SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_INSTANCE_COUNT_FOR_CLASS, FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT);
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, classNameObject.getFullName(), classNameObject.getIsLiteral());
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
            String instancesCountStr = queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
            if (SchemaUtil.getLongValueFromString(instancesCountStr) > 0L) {
                addClass(classNameObject, classNameObject.getValue(), instancesCountStr, classificationProperty, classes, request);
                return true;
            }
        } else {
            addExtractionMessage(schema, MESSAGE, query == FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT ? SchemaExtractorMessage.FunctionalityType.DISTINCT : SchemaExtractorMessage.FunctionalityType.COUNT,
                    classNameObject.getValue(), null, queryBuilder);
        }
        return false;
    }

    protected void readDistinctInstanceCountForClass(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull SchemaClass clazz) {
        log.info(request.getCorrelationId() + " - findDistinctInstanceCountForClass");
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT.name()), FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, clazz.getFullName(), clazz.getIsLiteral());
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
            Long distinctCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
            if (distinctCount > 0L) {
                clazz.setDistinctInstances(distinctCount);
            }
        } else {
            addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                    clazz.getFullName(), null, queryBuilder);
        }
    }

    protected List<SchemaClass> processClassesWithEndpointData(@Nonnull List<QueryResult> queryResults, @Nonnull SchemaExtractorRequestDto request,
                                                               @Nonnull String classificationProperty, @Nonnull Schema schema) {
        List<SchemaClass> classes = new ArrayList<>();
        for (QueryResult queryResult : queryResults) {
            QueryResultObject classNameObject = queryResult.getResultObject(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
            if (classNameObject == null) {
                continue;
            }
            if (!classNameObject.getIsLiteral() && !SchemaUtil.isValidURI(classNameObject.getValue())) {
                log.error(request.getCorrelationId() + " - invalid class URI will not be processed - " + classNameObject.getValue());
                addInvalidUriMessage(schema, classNameObject.getValue());
                continue;
            }
            if (!isNotExcludedResource(classNameObject.getValue(), request.getExcludedNamespaces())) {
                continue;
            }
            String instancesCountStr = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
            addClass(classNameObject, classNameObject.getValue(), instancesCountStr, classificationProperty, classes, request);
        }
        return classes;
    }

    private void addClass(@Nullable QueryResultObject classNameObject, @Nullable String className, @Nullable String instancesCountStr, @Nullable String classificationProperty,
                          @Nonnull List<SchemaClass> classes, @Nonnull SchemaExtractorRequestDto request) {
        if (StringUtils.isNotEmpty(className) && isNotExcludedResource(className, request.getExcludedNamespaces())) {
            SchemaClass classEntry = new SchemaClass();
            if (classNameObject != null) {
                classEntry.setLocalName(classNameObject.getLocalName());
                classEntry.setFullName(classNameObject.getFullName());
                classEntry.setNamespace(classNameObject.getNamespace());
                classEntry.setDataType(classNameObject.getDataType());
                classEntry.setLanguage(classNameObject.getLanguage());
                classEntry.setIsLiteral(classNameObject.getIsLiteral());
            } else {
                setLocalNameAndNamespace(className, classEntry);
                classEntry.setIsLiteral(false);
            }
            classEntry.setInstanceCount(SchemaUtil.getLongValueFromString(instancesCountStr));
            if (classEntry.getInstanceCount() < request.getMinimalAnalyzedClassSize()) {
                classEntry.setPropertiesInSchema(Boolean.FALSE);
            } else {
                classEntry.setPropertiesInSchema(Boolean.TRUE);
            }
            if (classificationProperty == null) {
                classificationProperty = request.getPrincipalClassificationProperties().contains(RDF_TYPE)
                        ? RDF_TYPE : request.getPrincipalClassificationProperties().stream().findFirst().orElse(RDF_TYPE);
            }
            classEntry.setClassificationProperty(classificationProperty);
            classes.add(classEntry);
        }
    }

    protected void buildProperties(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses) {
        // find all properties with triple count
        log.info(request.getCorrelationId() + " - findAllPropertiesWithTripleCount");

        Map<String, SchemaExtractorPropertyNodeInfo> properties = new HashMap<>();

        // if the request does not include the list of properties - read from the SPARQL endpoint
        if (isTrue(request.getIncludedProperties().isEmpty())) {
            readPropertiesFromEndpoint(request, schema, properties);
            if (SchemaExtractorRequestDto.DistinctQueryMode.no.equals(request.getExactCountCalculations()) && request.getCalculateDistinctTriples()) {
                calculateDistinctTriplesForProperties(request, schema, properties);
            }
        } else {
            // else read properties from the request
            for (SchemaExtractorRequestedPropertyDto includedProperty : request.getIncludedProperties()) {
                if (!SchemaUtil.isValidURI(includedProperty.getPropertyName())) {
                    log.error(request.getCorrelationId() + " - invalid property URI will not be processed - " + includedProperty.getPropertyName());
                    addInvalidUriMessage(schema, includedProperty.getPropertyName());
                    continue;
                }
                if (!isNotExcludedResource(includedProperty.getPropertyName(), request.getExcludedNamespaces())) {
                    continue;
                }
                if (SchemaUtil.getLongValueFromString(includedProperty.getInstanceCount()) > 0L) {
                    addProperty(includedProperty.getPropertyName(), includedProperty.getInstanceCount(), properties, request);
                } else {
                    SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_TRIPLE_COUNT_FOR_PROPERTY, FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT);
                    SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, includedProperty.getPropertyName(), false);
                    QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                    if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
                        String instancesCountStr = queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                        if (SchemaUtil.getLongValueFromString(instancesCountStr) > 0L) {
                            addProperty(includedProperty.getPropertyName(), instancesCountStr, properties, request);
                        }
                    } else {
                        addPropertyTripleCountMessage(schema, includedProperty.getPropertyName(), query, queryBuilder);
                    }
                }
            }
            if (SchemaExtractorRequestDto.DistinctQueryMode.no.equals(request.getExactCountCalculations()) && request.getCalculateDistinctTriples()) {
                for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
                    if (property.getDistinctTriples() == null) {
                        readDistinctTripleCountForProperty(request, schema, property);
                    }
                }
            }
            log.info(request.getCorrelationId() + String.format(" - processed %d properties from the request input", properties.size()));
        }

        // fill properties with additional data
        enrichProperties(properties, schema, graphOfClasses, request);

        // fill schema object with attributes and roles
        formatProperties(properties, schema);
    }

    protected void readPropertiesFromEndpoint(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        log.info(request.getCorrelationId() + " - readPropertiesFromEndpoint");

        // read triple counts for all properties
        SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_PROPERTIES_WITH_TRIPLE_COUNT, FIND_PROPERTIES_WITH_TRIPLE_COUNT_DISTINCT);
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        boolean foundPropertiesWithTripleCounts = true;
        if (queryResponse.hasErrors() && queryResponse.getResults().isEmpty()) {
            addExtractionMessage(schema, WARNING, SchemaExtractorMessage.FunctionalityType.STRUCT,
                    null, null, queryBuilder);
            foundPropertiesWithTripleCounts = false;
        } else {
            properties.putAll(processPropertiesWithEndpointData(queryResponse.getResults(), request, schema));
            // validate whether statistics query returned the full list of properties
            if (request.getValidatePropertiesList()) {
                validatePropertiesFromEndpoint(request, schema, properties);
            }
        }

        // if statistics query returns error then read all properties and read triple count separately for each property
        if (!foundPropertiesWithTripleCounts) {
            Set<String> propertiesList;
            queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_PROPERTIES.name()), FIND_PROPERTIES);
            queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors() || queryResponse.getResults().isEmpty()) {
                addExtractionMessage(schema, WARNING, SchemaExtractorMessage.FunctionalityType.STRUCT,
                        null, null, queryBuilder,
                        "Reading properties without triple counts not successful");
                propertiesList = readPropertiesForClasses(request, schema);
            } else {
                propertiesList = addPropertyNames(queryResponse.getResults(), request, schema);
            }
            for (String propertyName : propertiesList) {
                readTripleCountForProperty(request, schema, propertyName, properties);
            }
        }

        if (properties.isEmpty()) {
            log.error(request.getCorrelationId() + " - no properties were found, stopping the schema extractor");
        } else {
            log.info(request.getCorrelationId() + String.format(" - found total %d properties", properties.size()));
        }
    }

    protected void calculateDistinctTriplesForProperties(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        log.info(request.getCorrelationId() + " - calculateDistinctTriplesForProperties");

        // read triple counts for all properties
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_PROPERTIES_WITH_TRIPLE_COUNT_DISTINCT.name()), FIND_PROPERTIES_WITH_TRIPLE_COUNT_DISTINCT);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        boolean foundPropertiesWithTripleCounts = true;
        if (queryResponse.hasErrors() && queryResponse.getResults().isEmpty()) {
            addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                    null, null, queryBuilder);
            foundPropertiesWithTripleCounts = false;
        } else {
            for (QueryResult queryResult : queryResponse.getResults()) {
                String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
                if (propertyName == null) {
                    continue;
                }
                SchemaExtractorPropertyNodeInfo property = properties.get(propertyName);
                if (property != null) {
                    Long distinctCount = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                    if (distinctCount > 0L) {
                        property.setDistinctTriples(distinctCount);
                    }
                }
            }
        }

        if (!foundPropertiesWithTripleCounts) {
            for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
                if (property.getDistinctTriples() == null) {
                    readDistinctTripleCountForProperty(request, schema, property);
                }
            }
        }
    }

    protected void validatePropertiesFromEndpoint(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        log.info(request.getCorrelationId() + " - validateListOfProperties");
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_PROPERTIES.name()), FIND_PROPERTIES);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        // if cannot find all properties then use the properties found by statistics query
        if (queryResponse.hasErrors() && queryResponse.getResults().isEmpty()) {
            addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.STRUCT,
                    null, null, queryBuilder,
                    "Cross-check reading properties without triple count not successful");
        } else {
            // combine results of both queries
            int propertiesFromSimpleQuery = 0;
            for (QueryResult queryResult : queryResponse.getResults()) {
                String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
                if (!SchemaUtil.isValidURI(propertyName)) {
                    log.error(request.getCorrelationId() + " - invalid property URI will not be processed - " + propertyName);
                    continue;
                }
                if (!isNotExcludedResource(propertyName, request.getExcludedNamespaces())) {
                    continue;
                }
                if (!properties.containsKey(propertyName)) {
                    readTripleCountForProperty(request, schema, propertyName, properties);
                    if (properties.containsKey(propertyName)) propertiesFromSimpleQuery++;
                }
            }
            if (propertiesFromSimpleQuery > 0) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT,
                        null, null, queryBuilder,
                        "Found more properties than FIND_PROPERTIES_WITH_TRIPLE_COUNT")
                        .setExtra("count=" + propertiesFromSimpleQuery);
                log.info(request.getCorrelationId() + String.format(" - FIND_PROPERTIES found %d more properties than FIND_PROPERTIES_WITH_TRIPLE_COUNT", propertiesFromSimpleQuery));
            }
        }
    }

    // The outgoing and the incoming properties of every class (the subjects of an incoming property can be without a class)
    @Nonnull
    protected Set<String> readPropertiesForClasses(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema) {
        Set<String> properties = new HashSet<>();

        for (SchemaClass clazz : schema.getClasses()) {
            properties.addAll(readPropertiesForClass(request, schema, clazz, LinkedClassType.SOURCE));
            properties.addAll(readPropertiesForClass(request, schema, clazz, LinkedClassType.TARGET));
        }

        return properties;
    }

    /*
     * The outgoing (SOURCE) or incoming (TARGET) properties of a class. The full class is tried first, then (after a failure) the class instances
     * with LIMIT 1000000 .. 1000. At each of them the class based check query with triple counts (without VALUES) is tried first; its counts are kept
     * in the class for the class based check of the same scope (reusePropertyDiscoveryCounts). If it fails, the query without counts is used.
     * Messages: if no query succeeds, a WARNING (outgoing) / MESSAGE (incoming) with the smallest failed query; an empty answer gives a MESSAGE
     * (outgoing) / NOTE (incoming); a success of the query without counts after a failed scope gives a MESSAGE with the smallest failed query.
     */
    @Nonnull
    private Set<String> readPropertiesForClass(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull SchemaClass clazz,
                                               @Nonnull LinkedClassType direction) {
        String side = direction == LinkedClassType.SOURCE ? "Outgoing" : "Incoming";
        List<Long> scopes = new ArrayList<>();
        scopes.add(null);
        scopes.addAll(classPropertyDiscoveryLimits);
        SparqlQueryBuilder failedQueryBuilder = null;
        for (Long limit : scopes) {
            SparqlQueryBuilder queryBuilder = buildClassPropertiesQuery(selectClassPropertiesQuery(request, direction, limit != null), clazz, StringUtils.EMPTY, request);
            if (limit != null) {
                queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
            }
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            // every valid property not in an excluded namespace
            Map<String, Long> counts = readGroupedCounts(queryResponse, SPARQL_QUERY_BINDING_NAME_PROPERTY, Collections.emptySet(), Collections.emptySet(), request, true);
            if (counts == null) {
                queryBuilder = classPropertyDiscoveryQuery(request, clazz, limit, direction);
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    failedQueryBuilder = queryBuilder;
                    continue;
                }
            } else {
                setPropertyDiscoveryCounts(clazz, direction, counts, limit);
            }
            if (isEmptyGroupedResult(queryResponse, SPARQL_QUERY_BINDING_NAME_PROPERTY, counts != null)) {
                addExtractionMessage(schema, direction == LinkedClassType.SOURCE ? MESSAGE : NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT,
                        clazz.getFullName(), null, queryBuilder, "Empty results found. Context: property retrieval via classes");
                return new HashSet<>();
            }
            if (counts != null) {
                return new HashSet<>(counts.keySet());
            }
            if (failedQueryBuilder != null) {
                addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT, clazz.getFullName(), null, failedQueryBuilder,
                        direction == LinkedClassType.SOURCE ? "Outgoing properties for the class were checked using a limited sample."
                                : "Incoming properties for the class were checked using a limited sample.")
                        .setExtra("limit=" + limit);
            }
            return addPropertyNames(queryResponse.getResults(), request, schema);
        }
        addExtractionMessage(schema, direction == LinkedClassType.SOURCE ? WARNING : MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT,
                clazz.getFullName(), null, failedQueryBuilder, side + " properties for the class could not be determined.");
        return new HashSet<>();
    }

    // The query without counts in the property discovery from classes
    @Nonnull
    private SparqlQueryBuilder classPropertyDiscoveryQuery(@Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaClass clazz, @Nullable Long limit,
                                                           @Nonnull LinkedClassType direction) {
        SchemaExtractorQueries query;
        if (direction == LinkedClassType.SOURCE) {
            query = limit == null ? FIND_PROPERTIES_FOR_CLASS : FIND_PROPERTIES_FOR_CLASS_WITH_LIMIT;
        } else {
            query = limit == null ? FIND_INCOMING_PROPERTIES_FOR_CLASS : FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT;
        }
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(direction == LinkedClassType.SOURCE ? SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL : SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL,
                        clazz.getFullName(), clazz.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty());
        if (limit != null) {
            queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
        }
        return queryBuilder;
    }

    @Nonnull
    protected Set<String> addPropertyNames(@Nonnull List<QueryResult> queryResults, @Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema) {
        Set<String> properties = new HashSet<>();
        for (QueryResult queryResult : queryResults) {
            String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
            if (StringUtils.isEmpty(propertyName)) continue;
            if (SchemaUtil.isValidURI(propertyName)) {
                if (isNotExcludedResource(propertyName, request.getExcludedNamespaces())) {
                    properties.add(propertyName);
                }
            } else {
                addInvalidUriMessage(schema, propertyName);
            }
        }
        return properties;
    }

    protected void readTripleCountForProperty(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull String propertyName,
                                              @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {

        SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_TRIPLE_COUNT_FOR_PROPERTY, FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT);
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
            String instancesCountStr = queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
            if (SchemaUtil.getLongValueFromString(instancesCountStr) > 0L) {
                addProperty(propertyName, instancesCountStr, properties, request);
            }
        } else {
            addProperty(propertyName, null, properties, request);
            addPropertyTripleCountMessage(schema, propertyName, query, queryBuilder);
        }
    }

    private void addPropertyTripleCountMessage(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorQueries query, @Nonnull SparqlQueryBuilder queryBuilder) {
        if (query == FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.DISTINCT, propertyName, null, queryBuilder, "Distinct triple count for a property failed");
        } else {
            addExtractionMessage(schema, WARNING, SchemaExtractorMessage.FunctionalityType.COUNT, propertyName, null, queryBuilder, "Triple count for a property failed");
        }
    }

    protected void readDistinctTripleCountForProperty(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property) {

        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT.name()), FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
            Long distinctCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
            if (distinctCount > 0L) {
                property.setDistinctTriples(distinctCount);
            }
        } else {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                    property.getPropertyName(), null, queryBuilder);
        }
    }

    @Nonnull
    protected Map<String, SchemaExtractorPropertyNodeInfo> processPropertiesWithEndpointData(@Nonnull List<QueryResult> queryResults, @Nonnull SchemaExtractorRequestDto request,
                                                                                             @Nonnull Schema schema) {
        Map<String, SchemaExtractorPropertyNodeInfo> properties = new HashMap<>();
        for (QueryResult queryResult : queryResults) {
            String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
            if (!SchemaUtil.isValidURI(propertyName)) {
                log.error(request.getCorrelationId() + " - invalid property URI will not be processed - " + propertyName);
                addInvalidUriMessage(schema, propertyName);
                continue;
            }
            String instancesCountStr = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
            addProperty(propertyName, instancesCountStr, properties, request);
        }
        return properties;
    }

    private void addProperty(@Nullable String propertyName, @Nullable String instancesCountStr, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                             @Nonnull SchemaExtractorRequestDto request) {
        if (StringUtils.isNotEmpty(propertyName) && isNotExcludedResource(propertyName, request.getExcludedNamespaces())) {
            if (!properties.containsKey(propertyName)) {
                properties.put(propertyName, new SchemaExtractorPropertyNodeInfo());
            }
            SchemaExtractorPropertyNodeInfo property = properties.get(propertyName);
            property.setPropertyName(propertyName);
            if (instancesCountStr != null) {
                property.setTripleCount(SchemaUtil.getLongValueFromString(instancesCountStr));
            }
        }
    }

    protected void enrichProperties(@Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull Schema schema,
                                    @Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses, @Nonnull SchemaExtractorRequestDto request) {
        int totalCountOfProperties = properties.size();

        Map<String, Long> subjectsMap = null, objectsMap = null, blankNodeObjects = null, blankNodeSubjects = null;

        if (isTrue(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.yes.equals(request.getIncludeDistinctSubjectsAndObjects()))
                || isTrue(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.propertyLevel.equals(request.getIncludeDistinctSubjectsAndObjects()))) {
            subjectsMap = determineDistinctSubjectsForAllProperties(schema, request);
            objectsMap = determineDistinctObjectsForAllProperties(schema, request);
        }
        if (isTrue(SchemaExtractorRequestDto.BlankNodeMode.full.equals(request.getComputeBlankNodeStatistics()))
                && BooleanUtils.isNotFalse(schema.getHasBlankNodeSubjects())) {
            blankNodeSubjects = determineBlankNodeSubjectsForAllProperties(schema, request, properties);
        }
        boolean calculateBlankNodeObjects = false;
        if (isTrue(SchemaExtractorRequestDto.BlankNodeMode.targetsOnly.equals(request.getComputeBlankNodeStatistics()))
                || isTrue(SchemaExtractorRequestDto.BlankNodeMode.full.equals(request.getComputeBlankNodeStatistics()))) {
            validateBlankNodesForProperties(schema, request);
            if (BooleanUtils.isNotFalse(schema.getHasBlankNodeObjects())) {
                blankNodeObjects = determineBlankNodeObjectsForAllProperties(schema, request, properties);
                calculateBlankNodeObjects = true;
            }
        }

        // calculate property type separately (this information later is needed in other calculations)
        int currentPropertyInd = 1;
        for (Map.Entry<String, SchemaExtractorPropertyNodeInfo> entry : properties.entrySet()) {

            SchemaExtractorPropertyNodeInfo property = entry.getValue();

            log.info(request.getCorrelationId() + String.format(PROPERTY_TYPE_PROCESSING, currentPropertyInd++, totalCountOfProperties, property.getPropertyName()));

            determinePropertyValueTripleCounts(schema, property, request, totalCountOfProperties);
            determinePropertyType(property, request);
        }
        // property level distinct subjects/objects and blank nodes are calculated before the class-to-property checks (they use these statistics)
        currentPropertyInd = 1;
        for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
            log.info(request.getCorrelationId() + String.format(PROPERTY_INITIAL_PROCESSING, currentPropertyInd++, totalCountOfProperties, property.getPropertyName()));

            if (isTrue(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.yes.equals(request.getIncludeDistinctSubjectsAndObjects()))
                    || isTrue(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.propertyLevel.equals(request.getIncludeDistinctSubjectsAndObjects()))) {
                if (subjectsMap == null || subjectsMap.isEmpty()) {
                    determineDistinctPropertySubjects(schema, property, request);
                } else {
                    property.setDistinctSubjectsCount(subjectsMap.get(property.getPropertyName()));
                }
                if (objectsMap == null || objectsMap.isEmpty()) {
                    determineDistinctPropertyObjects(schema, property, request);
                } else {
                    property.setDistinctObjectsCount(objectsMap.get(property.getPropertyName()));
                }
            }

            if (isTrue(SchemaExtractorRequestDto.BlankNodeMode.full.equals(request.getComputeBlankNodeStatistics()))
                    && BooleanUtils.isNotFalse(schema.getHasBlankNodeSubjects())) {
                if (blankNodeSubjects == null || blankNodeSubjects.isEmpty()) {
                    determinePropertyBlankNodeSubjects(schema, property, request);
                } else {
                    property.setBlankNodeSubjects(blankNodeSubjects.get(property.getPropertyName()));
                }
            }
            if (calculateBlankNodeObjects && isNotFalse(nonLiteralObjectsExistence(property))) {
                if (blankNodeObjects.isEmpty()) {
                    determinePropertyBlankNodeObjects(schema, property, request);
                } else {
                    property.setBlankNodeObjects(blankNodeObjects.get(property.getPropertyName()));
                }
            }
        }

        // source and target classes of properties: the class-to-property checks are done for all properties and classes together;
        // property-property relations: after the class-to-property checks, for all properties together (the pairs are resolved after the discovery of all properties).
        // A property list read from the endpoint (no includedProperties) is extended by the properties these checks find
        Map<SchemaClass, Boolean> classBlankInstances = new HashMap<>();
        Set<String> propertiesWithoutClassChecks = new HashSet<>();
        if (request.getIncludedProperties().isEmpty()) {
            propertiesWithoutClassChecks = expandAutomaticPropertyMappings(schema, properties, classBlankInstances, subjectsMap, objectsMap,
                    blankNodeSubjects, blankNodeObjects, request);
            totalCountOfProperties = properties.size();
        } else {
            determineClassPropertyLinks(schema, properties, classBlankInstances, request, LinkedClassType.SOURCE);
            determinePropertyTargets(schema, properties, classBlankInstances, request, null, new HashMap<>(), new HashMap<>(), null);
            if (isTrue(request.getCalculatePropertyPropertyRelations())) {
                determinePropertyPropertyRelations(schema, properties, request);
            }
        }

        // enrich property with detailed information
        currentPropertyInd = 1;
        for (Map.Entry<String, SchemaExtractorPropertyNodeInfo> entry : properties.entrySet()) {

            SchemaExtractorPropertyNodeInfo property = entry.getValue();

            log.info(request.getCorrelationId() + String.format(PROPERTY_PROCESSING, currentPropertyInd++, totalCountOfProperties, property.getPropertyName()));

            // an added property without the second class-to-property pass has only the class links found by the first pass: no class context enrichment
            boolean includeClassContext = !propertiesWithoutClassChecks.contains(entry.getKey());

            if (includeClassContext) {
                determinePropertySourceValueTripleCounts(schema, property, request, totalCountOfProperties);

                if (isTrue(request.getCalculateSourceAndTargetPairs()) && !hasConfirmedNoNonLiteralObjects(property)
                        && isNotFalse(nonLiteralObjectsExistence(property))) {
                    determinePropertySourceTargetPairs(schema, property, request, totalCountOfProperties);
                }

                if (isTrue(SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.yes.equals(request.getIncludeDistinctSubjectsAndObjects()))) {
                    determineDistinctPropertySubjectsOnSourceClassLevel(schema, property, request);
                    determineDistinctPropertyObjectsOnTargetClassLevel(schema, property, request);
                }

                if (isTrue(request.getCalculateClosedClassSets())) {
                    determinePropertyClosedSources(schema, property, request, totalCountOfProperties);
                    determinePropertyClosedTargets(schema, property, request, totalCountOfProperties);
                    determinePropertyClosedTargetsOnSourceClassLevel(schema, property, request, totalCountOfProperties);
                    determinePropertyClosedSourcesOnTargetClassLevel(schema, property, request, totalCountOfProperties);
                }
            }

            if (isNotTrue(property.getIsObjectProperty())) {
                switch (request.getCalculateDataTypes()) {
                    case propertyLevelOnly:
                        determinePropertyDataTypes(schema, property, request, totalCountOfProperties);
                        break;
                    case propertyLevelAndClassContext:
                        determinePropertyDataTypes(schema, property, request, totalCountOfProperties);
                        if (includeClassContext) {
                            determinePropertySourceDataTypes(schema, property, request, totalCountOfProperties);
                        }
                        break;
                    case none:
                        // do not calculate data types
                    default:
                        break;
                }

            }

            if (includeClassContext && isTrue(request.getCalculateDomainsAndRanges())) {
                determineDomainsAndRanges(schema, property, schema.getClasses(), request, totalCountOfProperties);
            }

            if (includeClassContext && isFalse(SchemaExtractorRequestDto.ImportantIndexesMode.no.equals(request.getCalculateImportanceIndexes()))) {
                determineImportanceIndexes(schema, property, schema.getClasses(), graphOfClasses, request, totalCountOfProperties);
            }

            switch (request.getCalculateCardinalities()) {
                case propertyLevelOnly:
                    determinePropertyMaxCardinality(schema, property, request, totalCountOfProperties);
                    if (isTrue(nonLiteralObjectsExistence(property))) {
                        determinePropertyInverseMaxCardinality(schema, property, request, totalCountOfProperties);
                    }
                    break;
                case propertyLevelAndClassContext:
                    determinePropertyMaxCardinality(schema, property, request, totalCountOfProperties);
                    if (includeClassContext) {
                        determinePropertySourceMaxCardinality(schema, property, request, totalCountOfProperties);
                        determinePropertySourceMinCardinality(schema, property, request, totalCountOfProperties);
                    }
                    if (isTrue(nonLiteralObjectsExistence(property))) {
                        determinePropertyInverseMaxCardinality(schema, property, request, totalCountOfProperties);
                        if (includeClassContext) {
                            determinePropertyTargetsInverseMinCardinality(schema, property, request, totalCountOfProperties);
                            determinePropertyTargetsInverseMaxCardinality(schema, property, request, totalCountOfProperties);
                        }
                    }
                    break;
                case none:
                    // do not calculate cardinalities
                default:
                    break;
            }
        }
    }

    /*
     * Property list expansion, for a property list read from the endpoint:
     *   1) the class-to-property checks for the listed properties; the class based checks without a VALUES list also keep the links of other properties,
     *   2) the property-property relation discovery (if calculatePropertyPropertyRelations), repeated for every found property until no new one is found,
     *   3) the added properties: a second class-to-property pass that reuses the class based checks of the first one (checkClassPropertyRelationsForNewProperties),
     *      otherwise only the class links found by the first pass are kept (and the class context enrichment is skipped for them),
     *   4) the property-property pairs are resolved for the whole list.
     * The added properties are initialized as the listed ones. Returns the added properties without the second class-to-property pass.
     */
    @Nonnull
    private Set<String> expandAutomaticPropertyMappings(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                        @Nonnull Map<SchemaClass, Boolean> classBlankInstances,
                                                        @Nullable Map<String, Long> subjectsMap, @Nullable Map<String, Long> objectsMap,
                                                        @Nullable Map<String, Long> blankNodeSubjects, @Nullable Map<String, Long> blankNodeObjects,
                                                        @Nonnull SchemaExtractorRequestDto request) {
        Map<String, SchemaExtractorPropertyNodeInfo> originalProperties = new HashMap<>(properties);
        // per class: the best quality of the class based checks without VALUES (they cover every property), and the unresolved pairs of the first pass
        Map<SchemaClass, Integer> sourceCoverage = new HashMap<>();
        Map<SchemaClass, Integer> targetCoverage = new HashMap<>();
        Map<SchemaClass, Integer> sourceUnresolved = new HashMap<>();
        Map<SchemaClass, Integer> targetUnresolved = new HashMap<>();
        determineClassPropertyLinks(schema, originalProperties, classBlankInstances, request, LinkedClassType.SOURCE,
                originalProperties.keySet(), sourceCoverage, sourceUnresolved, null);
        Map<String, SchemaExtractorPropertyNodeInfo> firstTargetProperties = determinePropertyTargets(schema, originalProperties, classBlankInstances, request,
                originalProperties.keySet(), targetCoverage, targetUnresolved, null);

        // the properties found by the class based checks are the class links of the properties not in the list
        Set<String> newPropertyNames = new LinkedHashSet<>();
        for (LinkedClassType direction : List.of(LinkedClassType.SOURCE, LinkedClassType.TARGET)) {
            for (SchemaClass clazz : schema.getClasses()) {
                for (String propertyName : getClassPropertyLinks(clazz, direction).keySet()) {
                    if (!originalProperties.containsKey(propertyName)) {
                        newPropertyNames.add(propertyName);
                    }
                }
            }
        }
        Map<String, SchemaExtractorPropertyNodeInfo> additions = new LinkedHashMap<>();
        for (String propertyName : newPropertyNames) {
            addProperty(propertyName, null, properties, request);
            SchemaExtractorPropertyNodeInfo property = properties.get(propertyName);
            additions.put(propertyName, property);
            initializeDiscoveredProperty(schema, property, properties, subjectsMap, objectsMap, blankNodeSubjects, blankNodeObjects, request);
        }

        boolean checkPropertyRelations = isTrue(request.getCalculatePropertyPropertyRelations());
        if (checkPropertyRelations) {
            discoverPropertyPropertyRelations(schema, properties, additions, subjectsMap, objectsMap, blankNodeSubjects, blankNodeObjects, request);
        }

        Set<String> withoutClassChecks = new HashSet<>();
        if (!additions.isEmpty()) {
            if (isTrue(request.getCheckClassPropertyRelationsForNewProperties())) {
                determineClassPropertyLinks(schema, additions, classBlankInstances, request, LinkedClassType.SOURCE,
                        null, sourceCoverage, sourceUnresolved, originalProperties.size());
                determinePropertyTargets(schema, additions, classBlankInstances, request, null, targetCoverage, targetUnresolved, firstTargetProperties.size());
            } else {
                retainObservedClassLinks(schema, additions, sourceCoverage, request, LinkedClassType.SOURCE);
                retainObservedClassLinks(schema, additions, targetCoverage, request, LinkedClassType.TARGET);
                withoutClassChecks.addAll(additions.keySet());
            }
        }
        if (checkPropertyRelations) {
            completePropertyPropertyRelations(schema, properties, request);
        }
        return withoutClassChecks;
    }

    // Target classes: a property without non-literal objects (known from the counts) has a complete empty target class set (7) without checks;
    // a property whose value sample found no non-literal objects is checked starting from 3 (limit based evidence from the property side).
    // The parameters after the request are those of determineClassPropertyLinks. Returns the checked properties
    @Nonnull
    private Map<String, SchemaExtractorPropertyNodeInfo> determinePropertyTargets(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                                                @Nonnull Map<SchemaClass, Boolean> classBlankInstances, @Nonnull SchemaExtractorRequestDto request,
                                                                                @Nullable Set<String> knownPropertyNames, @Nonnull Map<SchemaClass, Integer> classCoverage,
                                                                                @Nonnull Map<SchemaClass, Integer> classUnresolved, @Nullable Integer firstPassPropertyCount) {
        Map<String, SchemaExtractorPropertyNodeInfo> targetProperties = new HashMap<>();
        for (Map.Entry<String, SchemaExtractorPropertyNodeInfo> entry : properties.entrySet()) {
            SchemaExtractorPropertyNodeInfo property = entry.getValue();
            if (hasConfirmedNoNonLiteralObjects(property)) {
                property.setTargetClassesOK(QUALITY_OK);
            } else {
                if (isFalse(nonLiteralObjectsExistence(property))) {
                    property.setTargetClassesOK(QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED);
                }
                targetProperties.put(entry.getKey(), property);
            }
        }
        determineClassPropertyLinks(schema, targetProperties, classBlankInstances, request, LinkedClassType.TARGET,
                knownPropertyNames, classCoverage, classUnresolved, firstPassPropertyCount);
        for (SchemaExtractorPropertyNodeInfo property : targetProperties.values()) {
            correctSampledTargetAbsence(property);
        }
        return targetProperties;
    }

    // found target classes are evidence of non-literal objects against the value sample
    private void correctSampledTargetAbsence(@Nonnull SchemaExtractorPropertyNodeInfo property) {
        if (isFalse(nonLiteralObjectsExistence(property)) && !property.getTargetClasses().isEmpty()) {
            correctSampledObjectTripleRatio(property);
        }
    }

    // Without the second class-to-property pass, the added properties get the class links found by the first pass (by the class based checks without VALUES).
    // The property list of a class is not known to be complete any more if these checks did not cover the class completely: its quality 7 is removed
    // (target side: only if an added property can have non-literal objects)
    private void retainObservedClassLinks(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> additions,
                                          @Nonnull Map<SchemaClass, Integer> classCoverage, @Nonnull SchemaExtractorRequestDto request,
                                          @Nonnull LinkedClassType direction) {
        boolean scopeGrew = direction == LinkedClassType.SOURCE;
        for (SchemaExtractorPropertyNodeInfo property : additions.values()) {
            if (!hasConfirmedNoNonLiteralObjects(property)) {
                scopeGrew = true;
            }
        }
        for (SchemaClass clazz : schema.getClasses()) {
            if (isFalse(clazz.getPropertiesInSchema()) || !request.getMainClassificationProperties().contains(clazz.getClassificationProperty())) {
                continue;
            }
            if (scopeGrew && classCoverage.getOrDefault(clazz, 0) != QUALITY_OK && getClassQuality(clazz, direction) == QUALITY_OK) {
                if (direction == LinkedClassType.SOURCE) {
                    clazz.setOutgoingPropertiesOK(null);
                } else {
                    clazz.setIncomingPropertiesOK(null);
                }
            }
            for (Map.Entry<String, TripleCount> link : getClassPropertyLinks(clazz, direction).entrySet()) {
                SchemaExtractorPropertyNodeInfo property = additions.get(link.getKey());
                if (property != null && (direction == LinkedClassType.SOURCE || !hasConfirmedNoNonLiteralObjects(property))) {
                    publishClassPropertyLink(clazz, property, link.getValue(), direction);
                }
            }
        }
        if (direction == LinkedClassType.TARGET) {
            for (SchemaExtractorPropertyNodeInfo property : additions.values()) {
                correctSampledTargetAbsence(property);
            }
        }
    }

    // An added property is initialized as the listed ones (triple counts, value counts, type, distinct subjects / objects, blank nodes);
    // the results of the queries for all properties are used where they are available (a successful blank node query has a 0 for every listed property)
    private void initializeDiscoveredProperty(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                              @Nullable Map<String, Long> subjectsMap, @Nullable Map<String, Long> objectsMap,
                                              @Nullable Map<String, Long> blankNodeSubjects, @Nullable Map<String, Long> blankNodeObjects,
                                              @Nonnull SchemaExtractorRequestDto request) {
        String propertyName = property.getPropertyName();
        log.info(request.getCorrelationId() + " - initializeDiscoveredProperty [" + propertyName + "]");
        if (property.getTripleCount() == null) {
            readTripleCountForProperty(request, schema, propertyName, properties);
        }
        if (SchemaExtractorRequestDto.DistinctQueryMode.no.equals(request.getExactCountCalculations()) && isTrue(request.getCalculateDistinctTriples())
                && property.getDistinctTriples() == null) {
            readDistinctTripleCountForProperty(request, schema, property);
        }
        determinePropertyValueTripleCounts(schema, property, request, properties.size());
        determinePropertyType(property, request);

        if (SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.yes.equals(request.getIncludeDistinctSubjectsAndObjects())
                || SchemaExtractorRequestDto.DistinctSubjectsAndObjectsMode.propertyLevel.equals(request.getIncludeDistinctSubjectsAndObjects())) {
            Long subjects = subjectsMap == null ? null : subjectsMap.get(propertyName);
            Long objects = objectsMap == null ? null : objectsMap.get(propertyName);
            if (subjects == null) {
                determineDistinctPropertySubjects(schema, property, request);
            } else {
                property.setDistinctSubjectsCount(subjects);
            }
            if (objects == null) {
                determineDistinctPropertyObjects(schema, property, request);
            } else {
                property.setDistinctObjectsCount(objects);
            }
        }

        if (SchemaExtractorRequestDto.BlankNodeMode.full.equals(request.getComputeBlankNodeStatistics()) && isNotFalse(schema.getHasBlankNodeSubjects())) {
            if (blankNodeSubjects == null || blankNodeSubjects.isEmpty()) {
                determinePropertyBlankNodeSubjects(schema, property, request);
            } else {
                property.setBlankNodeSubjects(blankNodeSubjects.getOrDefault(propertyName, 0L));
            }
        }
        // blankNodeObjects is given (also empty) if the blank node objects are calculated, as in enrichProperties
        if (blankNodeObjects != null && isNotFalse(nonLiteralObjectsExistence(property))) {
            if (blankNodeObjects.isEmpty()) {
                determinePropertyBlankNodeObjects(schema, property, request);
            } else {
                property.setBlankNodeObjects(blankNodeObjects.getOrDefault(propertyName, 0L));
            }
        }
    }

    protected void determinePropertyValueTripleCounts(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyValueTripleCounts [" + property.getPropertyName() + "]");

        determinePropertyValueCounts(schema, property, null, request, true, true);
        determinePropertyObjectTripleRatio(schema, property, null, request);
    }

    // Reads the URL and/or literal value counts of a property (sourceClass == null) or of a property in a source class context.
    // Both counts are read before any failure is handled. If both counts fail, both existence checks are run first
    // (a 0 found by one check makes the other count estimable from the total).
    private void determinePropertyValueCounts(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                              @Nonnull SchemaExtractorRequestDto request, boolean readObjects, boolean readLiterals) {
        SparqlQueryBuilder objectFailure = null;
        SparqlQueryBuilder literalFailure = null;

        if (readObjects) {
            Long objectCount;
            if (sourceClass != null && Long.valueOf(0L).equals(property.getObjectTripleCount())) {
                objectCount = 0L;
            } else {
                SparqlQueryBuilder queryBuilder = propertyValueQuery(request, property, sourceClass,
                        sourceClass == null ? COUNT_PROPERTY_URL_VALUES : COUNT_PROPERTY_URL_VALUES_FOR_SOURCE,
                        sourceClass == null ? COUNT_PROPERTY_URL_VALUES_DISTINCT : COUNT_PROPERTY_URL_VALUES_FOR_SOURCE_DISTINCT);
                objectCount = readPropertyValueCount(request, queryBuilder);
                if (objectCount == null) {
                    objectFailure = queryBuilder;
                }
            }
            if (objectCount != null) {
                storePropertyValueCount(property, sourceClass, false, objectCount);
            }
        }
        if (readLiterals) {
            Long literalCount;
            if (sourceClass != null && Long.valueOf(0L).equals(property.getDataTripleCount())) {
                literalCount = 0L;
            } else {
                SparqlQueryBuilder queryBuilder = propertyValueQuery(request, property, sourceClass,
                        sourceClass == null ? COUNT_PROPERTY_LITERAL_VALUES : COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE,
                        sourceClass == null ? COUNT_PROPERTY_LITERAL_VALUES_DISTINCT : COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE_DISTINCT);
                literalCount = readPropertyValueCount(request, queryBuilder);
                if (literalCount == null) {
                    literalFailure = queryBuilder;
                }
            }
            if (literalCount != null) {
                storePropertyValueCount(property, sourceClass, true, literalCount);
            }
        }

        boolean bothFailed = objectFailure != null && literalFailure != null;
        if (bothFailed) {
            checkPropertyValueCount(schema, property, sourceClass, request, false);
            checkPropertyValueCount(schema, property, sourceClass, request, true);
        }
        if (objectFailure != null) {
            finishFailedPropertyValueCount(schema, property, sourceClass, request, false, bothFailed, objectFailure);
        }
        if (literalFailure != null) {
            finishFailedPropertyValueCount(schema, property, sourceClass, request, true, bothFailed, literalFailure);
        }
    }

    // A failed count is estimated as total - (the other count), if the full total triple count (not a partial count with a count base or an estimated lower bound)
    // and the other count are known; an estimated 0 is not used, if the existence check has found such values.
    // Otherwise the failure is reported and the existence check is run (if it has not been run already).
    private void finishFailedPropertyValueCount(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                                @Nonnull SchemaExtractorRequestDto request, boolean literal, boolean checked, @Nonnull SparqlQueryBuilder failedQuery) {
        Long total;
        if (sourceClass == null) {
            total = nonNegativeCount(property.getTripleCount());
        } else {
            total = sourceClass.getTripleCountBase() == null && !isTrue(sourceClass.getTripleCountEstimated()) ? nonNegativeCount(sourceClass.getTripleCount()) : null;
        }
        Long otherCount = nonNegativeCount(propertyValueCount(property, sourceClass, !literal));
        String relatedEntity = sourceClass == null ? null : sourceClass.getClassName();
        if (nonNegativeCount(propertyValueCount(property, sourceClass, literal)) == null && total != null && otherCount != null && otherCount <= total) {
            long count = total - otherCount;
            if (count > 0 || !hasExplicitPropertyValue(property, sourceClass, literal)) {
                storePropertyValueCount(property, sourceClass, literal, count);
                addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.URL_LITERAL,
                        property.getPropertyName(), relatedEntity, failedQuery,
                        "Direct URL/LITERAL value count failed; the count estimated from the total and the other triple count");
                return;
            }
        }
        addExtractionMessage(schema, sourceClass != null && literal ? INFO : NOTE,
                SchemaExtractorMessage.FunctionalityType.URL_LITERAL, property.getPropertyName(), relatedEntity, failedQuery);
        if (!checked) {
            checkPropertyValueCount(schema, property, sourceClass, request, literal);
        }
    }

    // the stored URL or literal value count of the property (sourceClass == null) or of the property in the source class context
    @Nullable
    private Long propertyValueCount(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass, boolean literal) {
        if (sourceClass == null) {
            return literal ? property.getDataTripleCount() : property.getObjectTripleCount();
        }
        return literal ? sourceClass.getDataTripleCount() : sourceClass.getObjectTripleCount();
    }

    // true if the values are known to exist: a non-zero count (-1 included), or found by the existence check in the source class context
    private boolean hasExplicitPropertyValue(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass, boolean literal) {
        Long count = propertyValueCount(property, sourceClass, literal);
        if (count != null) {
            return count != 0;
        }
        if (sourceClass == null) {
            return false;
        }
        return literal ? sourceClass.isLiteralObjectsKnown() : isTrue(sourceClass.getNonLiteralObjectsExistence());
    }

    @Nonnull
    private SparqlQueryBuilder propertyValueQuery(@Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                  @Nullable SchemaExtractorClassNodeInfo sourceClass, @Nonnull SchemaExtractorQueries regular, @Nonnull SchemaExtractorQueries distinct) {
        SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), regular, distinct);
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        if (sourceClass != null) {
            queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, sourceClass.getClassificationProperty());
        }
        return queryBuilder;
    }

    // only a successful, non-negative numeric count; null otherwise (a failed or malformed response is not used in the estimates)
    @Nullable
    private Long readPropertyValueCount(@Nonnull SchemaExtractorRequestDto request, @Nonnull SparqlQueryBuilder queryBuilder) {
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors() || queryResponse.getResults().size() != 1 || queryResponse.getResults().get(0) == null) {
            return null;
        }
        return parseCount(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
    }

    // a stored count replaces the sampled existence of URL values in the source class context
    private void storePropertyValueCount(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass, boolean literal, long count) {
        if (sourceClass == null) {
            if (literal) {
                property.setDataTripleCount(count);
            } else {
                property.setObjectTripleCount(count);
            }
        } else if (literal) {
            sourceClass.setDataTripleCount(count);
            sourceClass.setLiteralObjectsKnown(false);
        } else {
            sourceClass.setObjectTripleCount(count);
            sourceClass.setNonLiteralObjectsExistence(null);
        }
    }

    // the existence check after a failed count: 0 if there are no values; on the property level -1 (exists, not counted);
    // on the source class level existing values are only marked (no range estimate in the source class context, see hasKnownLiteralObjects)
    private void checkPropertyValueCount(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                         @Nonnull SchemaExtractorRequestDto request, boolean literal) {
        SchemaExtractorQueries query;
        if (sourceClass == null) {
            query = literal ? CHECK_PROPERTY_LITERAL_VALUES : CHECK_PROPERTY_URL_VALUES;
        } else {
            query = literal ? CHECK_PROPERTY_LITERAL_VALUES_FOR_SOURCE : CHECK_PROPERTY_URL_VALUES_FOR_SOURCE;
        }
        SparqlQueryBuilder queryBuilder = propertyValueQuery(request, property, sourceClass, query, query);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors()) {
            if (queryResponse.getResults().isEmpty()) {
                storePropertyValueCount(property, sourceClass, literal, 0L);
            } else if (sourceClass == null) {
                storePropertyValueCount(property, null, literal, -1L);
            } else if (literal) {
                sourceClass.setLiteralObjectsKnown(true);
            } else {
                sourceClass.setNonLiteralObjectsExistence(true);
            }
        } else if (sourceClass == null) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.URL_LITERAL,
                    property.getPropertyName(), null, queryBuilder,
                    literal ? "Existence of literal objects for a property has not been established by a direct query"
                            : "Existence of non-literal objects for a property has not been established by a direct query");
        } else {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.URL_LITERAL,
                    property.getPropertyName(), sourceClass.getClassName(), queryBuilder);
        }
    }

    // The share of URL values (objectTripleRatio) in a sample of the property values (sourceClass == null) or of the property values in the source class context,
    // if a value count is not known. In the source class context a known 0 count is enough: the other kind of values exists (unless the source triple count is 0).
    // The sample limits are tried from the largest to the smallest; if all of them fail, the values of the smallest sample are read and counted here.
    private void determinePropertyObjectTripleRatio(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                                    @Nonnull SchemaExtractorRequestDto request) {
        Long objectCount = nonNegativeCount(propertyValueCount(property, sourceClass, false));
        Long literalCount = nonNegativeCount(propertyValueCount(property, sourceClass, true));
        if (objectCount != null && literalCount != null) {
            return;
        }

        boolean noObjects = Long.valueOf(0L).equals(objectCount);
        boolean noLiterals = Long.valueOf(0L).equals(literalCount);
        if (sourceClass != null && (noObjects || noLiterals)) {
            if (!Long.valueOf(0L).equals(sourceClass.getTripleCount())) {
                if (noObjects) {
                    sourceClass.setLiteralObjectsExistence(true);
                } else {
                    sourceClass.setNonLiteralObjectsExistence(true);
                }
            }
            return;
        }

        SchemaExtractorQueries query = sourceClass == null ? COUNT_PROPERTY_URL_VALUES_LIMITS : COUNT_PROPERTY_URL_VALUES_FOR_SOURCE_LIMITS;
        String relatedEntity = sourceClass == null ? null : sourceClass.getClassName();
        Long smallestLimit = sampleLimits.get(sampleLimits.size() - 1);
        for (Long limit : sampleLimits) {
            SparqlQueryBuilder queryBuilder = propertyValueQuery(request, property, sourceClass, query, query)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (!queryResponse.hasErrors() && queryResponse.getResults().size() == 1 && queryResponse.getResults().get(0) != null) {
                QueryResult queryResult = queryResponse.getResults().get(0);
                Long size = parseCount(queryResult.getValue("sampleSize"));
                Long objects = parseCount(queryResult.getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                if (size != null && (size == 0 || (objects != null && objects <= size))) {
                    if (size > 0) {
                        storePropertyValueSample(property, sourceClass, size, objects);
                    }
                    return;
                }
            }
            if (limit.equals(smallestLimit)) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.URL_LITERAL,
                        property.getPropertyName(), relatedEntity, queryBuilder);
            }
        }

        query = sourceClass == null ? FIND_PROPERTY_VALUE_TRIPLES_WITH_LIMIT : FIND_PROPERTY_VALUE_TRIPLES_FOR_SOURCE_WITH_LIMIT;
        SparqlQueryBuilder queryBuilder = propertyValueQuery(request, property, sourceClass, query, query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, smallestLimit.toString());
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors()) {
            return;
        }
        long size = 0;
        long objects = 0;
        for (QueryResult queryResult : queryResponse.getResults()) {
            QueryResultObject value = queryResult == null ? null : queryResult.getResultObject(SPARQL_QUERY_BINDING_NAME_Y);
            if (value == null || value.getIsLiteral() == null) {
                continue;
            }
            size++;
            if (!value.getIsLiteral()) {
                objects++;
            }
        }
        if (size > 0) {
            storePropertyValueSample(property, sourceClass, size, objects);
        }
    }

    // The sampled existence of URL / literal values is set only where no count (and, in the source class context, no existence check) has given it
    private void storePropertyValueSample(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass, long size, long objects) {
        BigDecimal ratio = BigDecimal.valueOf(objects).divide(BigDecimal.valueOf(size), 2, RoundingMode.HALF_UP);
        boolean hasLiterals = objects < size;
        boolean hasObjects = objects > 0;
        if (sourceClass == null) {
            property.setObjectTripleRatio(ratio);
            if (property.getDataTripleCount() == null) {
                property.setLiteralObjectsExistence(hasLiterals);
            }
            if (property.getObjectTripleCount() == null) {
                property.setNonLiteralObjectsExistence(hasObjects);
            }
        } else {
            sourceClass.setObjectTripleRatio(ratio);
            if (sourceClass.getDataTripleCount() == null && !sourceClass.isLiteralObjectsKnown()) {
                sourceClass.setLiteralObjectsExistence(hasLiterals);
            }
            if (sourceClass.getObjectTripleCount() == null && isNotTrue(sourceClass.getNonLiteralObjectsExistence())) {
                sourceClass.setNonLiteralObjectsExistence(hasObjects);
            }
        }
    }

    // URL values of the property: known by the count (-1: exist, not counted), otherwise by the value sample (null if unknown)
    @Nullable
    private Boolean nonLiteralObjectsExistence(@Nonnull SchemaExtractorPropertyNodeInfo property) {
        Long count = property.getObjectTripleCount();
        if (count != null) {
            return count != 0;
        }
        return property.getNonLiteralObjectsExistence();
    }

    protected void determinePropertyType(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determinePropertyType [" + property.getPropertyName() + "]");

        if (property.getTripleCount() != null && property.getTripleCount().equals(property.getObjectTripleCount())) {
            property.setIsObjectProperty(Boolean.TRUE);
        }
        if (property.getTripleCount() != null && property.getTripleCount().equals(property.getDataTripleCount())) {
            property.setIsObjectProperty(Boolean.FALSE);
        } else {
            property.setIsObjectProperty(null);
        }
    }

    /*
     * Class-to-property checks for one direction:
     *   SOURCE - property source classes and class outgoing properties (sourceClassesOK, outgoingPropertiesOK),
     *   TARGET - property target classes and class incoming properties (targetClassesOK, incomingPropertiesOK).
     * Each pass is done for all properties or classes before the next one starts:
     *   1) property based check, 2) class based check, 3) class based check with LIMITs, 4) individual class-property pairs, 5) quality marks.
     * The found links are kept in the class maps (SchemaClass.outgoingProperties / incomingProperties) and at the end are copied
     * to the property source / target class lists used by the further property enrichment.
     */
    protected void determineClassPropertyLinks(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                               @Nonnull Map<SchemaClass, Boolean> classBlankInstances, @Nonnull SchemaExtractorRequestDto request,
                                               @Nonnull LinkedClassType direction) {
        determineClassPropertyLinks(schema, properties, classBlankInstances, request, direction, null, new HashMap<>(), new HashMap<>(), null);
    }

    /*
     * The property list expansion adds:
     *   knownPropertyNames - first pass: the class based checks without a VALUES list (also the queries retried without it) also keep the links of the valid
     *                        properties not in this set (the property list); classCoverage gets the class quality reached by these answers, classUnresolved
     *                        the unresolved pairs of the class;
     *   firstPassPropertyCount - second pass, for the added properties: after the property based check, the class based checks of the first pass are reused
     *                        (classCoverage, not repeated), then the pairs are checked and the quality marks include the unresolved pairs of the first pass.
     */
    private void determineClassPropertyLinks(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                             @Nonnull Map<SchemaClass, Boolean> classBlankInstances, @Nonnull SchemaExtractorRequestDto request,
                                             @Nonnull LinkedClassType direction, @Nullable Set<String> knownPropertyNames,
                                             @Nonnull Map<SchemaClass, Integer> classCoverage, @Nonnull Map<SchemaClass, Integer> classUnresolved,
                                             @Nullable Integer firstPassPropertyCount) {
        // the checked classes, by classification property and class name
        List<SchemaClass> classes = new ArrayList<>();
        Map<String, Map<String, SchemaClass>> classesByClassification = new HashMap<>();
        for (SchemaClass clazz : schema.getClasses()) {
            if (isNotFalse(clazz.getPropertiesInSchema()) && request.getMainClassificationProperties().contains(clazz.getClassificationProperty())) {
                classes.add(clazz);
                classesByClassification.computeIfAbsent(clazz.getClassificationProperty(), key -> new HashMap<>()).put(clazz.getFullName(), clazz);
            }
        }
        // the properties and the classes for which a failed single instance query is already reported (only the first one is reported);
        // separate sets, as a class and a property can have the same IRI
        Set<String> reportedProperties = new HashSet<>();
        Set<String> reportedClasses = new HashSet<>();
        // property name -> the property based query with an empty answer (named in the message about a property without classes)
        Map<String, SchemaExtractorQueries> emptyClassQueries = new HashMap<>();

        // 1) property based check
        directClassCheckForProperties(schema, properties, classesByClassification, classBlankInstances, reportedProperties, emptyClassQueries, request, direction,
                firstPassPropertyCount != null);
        restrictPropertyDiscoveryCounts(properties, classes, direction);
        Map<SchemaClass, Integer> classFailures = new HashMap<>();
        Map<String, Integer> propertyFailures = new HashMap<>();
        Map<SchemaClass, Integer> classSkippedPairChecks = new HashMap<>();
        Map<String, Integer> propertySkippedPairChecks = new HashMap<>();
        if (firstPassPropertyCount != null) {
            // second pass: 2), 3) are reused from the first pass, then 4), 5)
            reuseClassSideCoverage(properties, classes, classCoverage, direction);
            checkIndividualClassPropertyPairs(schema, properties, classes, classFailures, propertyFailures, classSkippedPairChecks, propertySkippedPairChecks,
                    classCoverage, request, direction);
            setClassPropertyQualityMarks(properties, classes, classFailures, propertyFailures, classSkippedPairChecks, propertySkippedPairChecks,
                    classCoverage, classUnresolved, firstPassPropertyCount, direction);
            publishClassPropertyLinks(schema, properties, classes, emptyClassQueries, request, direction);
            return;
        }
        Set<String> handledProperties = findHandledProperties(properties, classes, request, direction);
        if (handledProperties.size() == properties.size()) {
            classes.forEach(clazz -> setClassQuality(clazz, direction, QUALITY_OK));
            publishClassPropertyLinks(schema, properties, classes, emptyClassQueries, request, direction);
            return;
        }

        // 2) class based check, restricted to the not handled properties if there are at most 10 of them
        Set<String> checkedProperties = new HashSet<>(properties.keySet());
        checkedProperties.removeAll(handledProperties);
        boolean residualPropertiesOnly = checkedProperties.size() <= MAX_RESIDUAL_PROPERTIES;
        if (!residualPropertiesOnly) {
            checkedProperties = properties.keySet();
        }
        String propertyValuesClause = (residualPropertiesOnly || !request.getIncludedProperties().isEmpty())
                ? buildValuesClause(checkedProperties, SPARQL_QUERY_BINDING_NAME_PROPERTY) : StringUtils.EMPTY;
        // the class based checks without VALUES (also a query retried without its VALUES) cover all properties: in the property list expansion,
        // they also find the properties not in the list, and classCoverage gets the class coverage they reach
        checkPropertiesByClass(schema, classes, checkedProperties, propertyValuesClause, classBlankInstances, reportedClasses, knownPropertyNames, classCoverage,
                request, direction);
        if (classes.stream().allMatch(clazz -> getClassQuality(clazz, direction) == QUALITY_OK)) {
            properties.values().forEach(property -> setPropertyQuality(property, direction, QUALITY_OK));
            publishClassPropertyLinks(schema, properties, classes, emptyClassQueries, request, direction);
            return;
        }

        // 3) class based check with LIMITs, if some property has an incomplete class set or (almost) no counts
        Map<String, Integer> countsMarks = determineCountsMarks(classes, request, direction);
        if (properties.values().stream().anyMatch(property -> getPropertyQuality(property, direction) < QUALITY_OK
                || countsMarks.getOrDefault(property.getPropertyName(), COUNTS_OK) < COUNTS_PARTIAL)) {
            checkPropertiesByClassWithLimits(schema, classes, checkedProperties, propertyValuesClause, classBlankInstances, reportedClasses, knownPropertyNames,
                    classCoverage, request, direction);
        }

        // 4) individual class-property pairs
        checkIndividualClassPropertyPairs(schema, properties, classes, classFailures, propertyFailures, classSkippedPairChecks, propertySkippedPairChecks,
                null, request, direction);
        // the unresolved pairs of the classes, for the second pass
        for (SchemaClass clazz : classes) {
            classUnresolved.put(clazz, classFailures.getOrDefault(clazz, 0) + classSkippedPairChecks.getOrDefault(clazz, 0));
        }

        // 5) quality marks
        setClassPropertyQualityMarks(properties, classes, classFailures, propertyFailures, classSkippedPairChecks, propertySkippedPairChecks,
                null, null, null, direction);
        publishClassPropertyLinks(schema, properties, classes, emptyClassQueries, request, direction);
    }

    // The class quality reached by the answers of the class based checks without VALUES (7 - a full or complete instance based check, 5 - partly
    // instance based, 4 - LIMIT or instance sample based) is the coverage of the class for any property; only in the property list expansion
    private void recordUnrestrictedClassSideCoverage(@Nonnull SchemaClass clazz, int quality, @Nullable Set<String> knownPropertyNames,
                                                     @Nonnull Map<SchemaClass, Integer> classCoverage) {
        if (knownPropertyNames != null) {
            classCoverage.merge(clazz, quality, Math::max);
        }
    }

    // Second pass: the class based checks of the first pass (without VALUES) also cover the added properties. If all classes were covered completely (7)
    // the class sets of the added properties are complete; if all were covered at least by LIMIT or sample based checks, they are at least 4
    private void reuseClassSideCoverage(@Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull List<SchemaClass> classes,
                                        @Nonnull Map<SchemaClass, Integer> classCoverage, @Nonnull LinkedClassType direction) {
        boolean complete = true;
        boolean sampled = true;
        for (SchemaClass clazz : classes) {
            int coverage = classCoverage.getOrDefault(clazz, 0);
            complete = complete && coverage == QUALITY_OK;
            sampled = sampled && coverage >= QUALITY_LIMIT_BASED;
        }
        if (complete || sampled) {
            for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
                setPropertyQuality(property, direction, Math.max(getPropertyQuality(property, direction), complete ? QUALITY_OK : QUALITY_LIMIT_BASED));
            }
        }
    }

    protected void directClassCheckForProperties(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                 @Nonnull Map<String, Map<String, SchemaClass>> classesByClassification,
                                                 @Nonnull Map<SchemaClass, Boolean> classBlankInstances, @Nonnull Set<String> reportedProperties,
                                                 @Nonnull Map<String, SchemaExtractorQueries> emptyClassQueries,
                                                 @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction, boolean secondPass) {
        logClassPropertyProcedure(request, (secondPass ? EXTRA_CP_ANALYSIS : "")
                + (direction == LinkedClassType.SOURCE ? "directSourceClassCheckForProperties" : "directTargetClassCheckForProperties"), null);
        int currentPropertyInd = 1;
        for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
            log.info(request.getCorrelationId() + String.format(PROPERTY_PROCESSING, currentPropertyInd++, properties.size(), property.getPropertyName()));
            directClassCheckForProperty(schema, property, classesByClassification, classBlankInstances, reportedProperties, emptyClassQueries, request, direction);
        }
    }

    protected void directClassCheckForProperty(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                               @Nonnull Map<String, Map<String, SchemaClass>> classesByClassification,
                                               @Nonnull Map<SchemaClass, Boolean> classBlankInstances, @Nonnull Set<String> reportedProperties,
                                               @Nonnull Map<String, SchemaExtractorQueries> emptyClassQueries,
                                               @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        logClassPropertyProcedure(request, direction == LinkedClassType.SOURCE ? "directSourceClassCheckForProperty" : "directTargetClassCheckForProperty",
                property.getPropertyName());

        // a) classes with triple counts
        Set<String> failedClassifications = readPropertyClasses(schema, property, classesByClassification, classesByClassification.keySet(), true, emptyClassQueries, request, direction);
        if (failedClassifications.isEmpty()) {
            setPropertyQuality(property, direction, QUALITY_OK);
            return;
        }
        // b) classes without triple counts, for the classification properties where (a) failed
        if (readPropertyClasses(schema, property, classesByClassification, failedClassifications, false, emptyClassQueries, request, direction).isEmpty()) {
            setPropertyQuality(property, direction, QUALITY_OK);
        }

        // c) instance based check for a small property without blank node subjects (objects); the instances are read with their triple counts
        // if possible, so that the instance classes can be queried without the property triples (see readPropertyClassInstanceBatch)
        if (!isSmallEntity(getPropertyInstanceCount(property, direction)) || !hasNoBlankNodes(schema, property, request, direction)) {
            return;
        }
        Map<String, Long> instanceCounts = readPropertyInstances(schema, property, request, direction);
        if (instanceCounts == null || instanceCounts.size() > SMALL_ENTITY_SIZE) {
            return;
        }
        List<String> instances = new ArrayList<>(instanceCounts.keySet());
        Set<String> failedCountLookups = new HashSet<>();
        Set<String> coveredInstances = new HashSet<>(instances);
        Map<SchemaClass, Long> classCounts = new HashMap<>();
        Set<SchemaClass> estimatedClasses = new HashSet<>();
        for (String classificationProperty : failedClassifications) {
            Map<String, SchemaClass> classesByName = classesByClassification.get(classificationProperty);
            Map<String, Long> counts = new HashMap<>();
            Set<String> estimatedClassNames = new HashSet<>();
            Set<String> covered = executePropertyClassInstanceBatches(schema, property, classificationProperty, classesByName, instances, instanceCounts,
                    failedCountLookups, counts, estimatedClassNames, reportedProperties, request, direction);
            coveredInstances.retainAll(covered);
            counts.forEach((className, count) -> classCounts.put(classesByName.get(className), count));
            for (String className : estimatedClassNames) {
                estimatedClasses.add(classesByName.get(className));
            }
        }
        boolean complete = coveredInstances.size() == instances.size();
        // the counts are used if at least 30% of the instances are covered by successful queries
        boolean countsUsable = complete || coveredInstances.size() * 10L >= instances.size() * 3L;
        // a retained partial count has the number of successfully checked instances (also with empty answers) as its base, marked as a sample
        // of the property subjects (objects)
        Long countBase = !complete && countsUsable ? (long) coveredInstances.size() : null;
        // an estimated count (a lower bound) is recounted like a partial count
        for (Map.Entry<SchemaClass, Long> classCount : classCounts.entrySet()) {
            boolean estimated = countsUsable && estimatedClasses.contains(classCount.getKey());
            addClassPropertyLink(classCount.getKey(), property.getPropertyName(), countsUsable ? classCount.getValue() : null, countBase, complete,
                    !complete || estimated, estimated, true, direction);
        }
        if (complete) {
            setPropertyQuality(property, direction, QUALITY_OK);
        } else if (!coveredInstances.isEmpty() && getPropertyQuality(property, direction) != QUALITY_OK) {
            setPropertyQuality(property, direction, countsUsable ? QUALITY_INSTANCE_BASED : QUALITY_PARTIAL);
        }
    }

    // Reads the property source (target) classes for the given classification properties, returns the classification properties for which the query failed
    @Nonnull
    protected Set<String> readPropertyClasses(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                              @Nonnull Map<String, Map<String, SchemaClass>> classesByClassification, @Nonnull Collection<String> classificationProperties,
                                              boolean withCounts, @Nonnull Map<String, SchemaExtractorQueries> emptyClassQueries,
                                              @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        SchemaExtractorQueries query;
        if (direction == LinkedClassType.SOURCE) {
            query = withCounts ? selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT, FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_DISTINCT)
                    : FIND_PROPERTY_SOURCES_WITHOUT_TRIPLE_COUNT;
        } else {
            query = withCounts ? selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT, FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_DISTINCT)
                    : FIND_PROPERTY_TARGETS_WITHOUT_TRIPLE_COUNT;
        }
        Set<String> failedClassifications = new HashSet<>();
        for (String classificationProperty : classificationProperties) {
            Map<String, SchemaClass> classesByName = classesByClassification.get(classificationProperty);
            SparqlQueryBuilder queryBuilder = buildPropertyClassesQuery(query, property, classificationProperty, classesByName, request);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            Map<String, Long> counts = readGroupedCounts(queryResponse, SPARQL_QUERY_BINDING_NAME_CLASS, classesByName.keySet(), withCounts);
            if (counts == null) {
                failedClassifications.add(classificationProperty);
                String side = direction == LinkedClassType.SOURCE ? "subject" : "object";
                if (withCounts) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT, property.getPropertyName(), null, queryBuilder,
                            (direction == LinkedClassType.SOURCE ? "Subject" : "Object") + " class retrieval for a property failed. Other methods attempted.");
                } else {
                    addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.STRUCT, property.getPropertyName(), null, queryBuilder,
                            "Backup method for establishing " + side + " classes for a property without triple counts was not successful. Retrieval of " + side
                                    + " classes by other methods is in progress.");
                }
            } else {
                if (isEmptyGroupedResult(queryResponse, SPARQL_QUERY_BINDING_NAME_CLASS, withCounts)) {
                    emptyClassQueries.put(property.getPropertyName(), query);
                }
                counts.forEach((className, count) -> addClassPropertyLink(classesByName.get(className), property.getPropertyName(), count, null, true, false, direction));
            }
        }
        return failedClassifications;
    }

    protected void checkPropertiesByClass(@Nonnull Schema schema, @Nonnull List<SchemaClass> classes, @Nonnull Set<String> checkedProperties,
                                          @Nonnull String propertyValuesClause, @Nonnull Map<SchemaClass, Boolean> classBlankInstances,
                                          @Nonnull Set<String> reportedClasses, @Nullable Set<String> knownPropertyNames,
                                          @Nonnull Map<SchemaClass, Integer> classCoverage, @Nonnull SchemaExtractorRequestDto request,
                                          @Nonnull LinkedClassType direction) {
        logClassPropertyProcedure(request, direction == LinkedClassType.SOURCE ? "checkOutgoingPropertiesByClass" : "checkIncomingPropertiesByClass", null);
        for (SchemaClass clazz : classes) {
            checkPropertiesForClass(schema, clazz, checkedProperties, propertyValuesClause, classBlankInstances, reportedClasses, knownPropertyNames, classCoverage,
                    request, direction);
        }
    }

    // knownPropertyNames - the property list expansion: an answer without the property VALUES clause also finds the properties not in the list
    // and the class coverage it reaches is recorded in classCoverage
    protected void checkPropertiesForClass(@Nonnull Schema schema, @Nonnull SchemaClass clazz, @Nonnull Set<String> checkedProperties,
                                           @Nonnull String propertyValuesClause, @Nonnull Map<SchemaClass, Boolean> classBlankInstances,
                                           @Nonnull Set<String> reportedClasses, @Nullable Set<String> knownPropertyNames,
                                           @Nonnull Map<SchemaClass, Integer> classCoverage, @Nonnull SchemaExtractorRequestDto request,
                                           @Nonnull LinkedClassType direction) {
        logClassPropertyProcedure(request, direction == LinkedClassType.SOURCE ? "checkOutgoingPropertiesForClass" : "checkIncomingPropertiesForClass", clazz.getFullName());

        // a) the full check with triple counts (or the counts of the property discovery from the full class)
        boolean unrestricted = propertyValuesClause.isEmpty();
        Map<String, Long> counts = reusePropertyDiscoveryCounts(clazz, null, checkedProperties, unrestricted ? knownPropertyNames : null, request, direction);
        if (counts == null) {
            SparqlQueryBuilder queryBuilder = buildClassPropertiesQuery(selectClassPropertiesQuery(request, direction, false), clazz, propertyValuesClause, request);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (retryWithoutPropertyValues(queryBuilder, queryResponse, request)) {
                queryBuilder = withoutPropertyValues(queryBuilder, request);
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            }
            unrestricted = isUnrestrictedClassSideQuery(queryBuilder);
            counts = readGroupedCounts(queryResponse, SPARQL_QUERY_BINDING_NAME_PROPERTY, checkedProperties, unrestricted ? knownPropertyNames : null, request, true);
            if (counts == null) {
                addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.STRUCT, clazz.getFullName(), null, queryBuilder);
            }
        }
        if (counts != null) {
            counts.forEach((propertyName, count) -> addClassPropertyLink(clazz, propertyName, count, null, true, false, direction));
            if (unrestricted) {
                recordUnrestrictedClassSideCoverage(clazz, QUALITY_OK, knownPropertyNames, classCoverage);
            }
            setClassQuality(clazz, direction, QUALITY_OK);
            return;
        }

        // b) instance based check for a small class without blank node instances
        if (!isSmallEntity(getClassInstanceCount(clazz)) || !hasNoBlankInstances(schema, clazz, classBlankInstances, request)) {
            return;
        }
        SparqlQueryBuilder queryBuilder = buildClassInstancesQuery(FIND_CLASS_INSTANCES, clazz, null, request);
        List<String> instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
        if (instances == null) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE, clazz.getFullName(), null, queryBuilder,
                    "Small class enumeration not successful. The instance-based fallback can not be used.");
        }
        if (instances == null || instances.size() > SMALL_ENTITY_SIZE) {
            return;
        }
        Map<String, Long> instanceCounts = new HashMap<>();
        Set<String> unrestrictedInstances = new HashSet<>();
        Set<String> coveredInstances = executeInstanceBatches(schema, buildClassPropertiesQuery(selectInstancePropertiesQuery(request, direction), clazz, propertyValuesClause, request),
                instances, SPARQL_QUERY_BINDING_NAME_PROPERTY, checkedProperties, instanceCounts, clazz.getFullName(), reportedClasses,
                "Retrieval of instance " + (direction == LinkedClassType.SOURCE ? "(outgoing)" : "incoming") + " properties not successful. "
                        + "Instance-based options for determining the properties of an instance collection may be limited.", knownPropertyNames,
                unrestrictedInstances, request);
        boolean complete = coveredInstances.size() == instances.size();
        // the counts found from a part of the instances do not replace the counts found before; their base is the number of successfully checked
        // instances (also with empty answers), for a property not in the list only those checked without the property VALUES clause
        instanceCounts.forEach((propertyName, count) -> {
            int covered = checkedProperties.contains(propertyName) ? coveredInstances.size() : unrestrictedInstances.size();
            boolean exact = covered == instances.size();
            addClassPropertyLink(clazz, propertyName, count, exact ? null : (long) covered, exact, !exact, direction);
        });
        if (instances.isEmpty() ? propertyValuesClause.isEmpty() : unrestrictedInstances.size() == instances.size()) {
            recordUnrestrictedClassSideCoverage(clazz, QUALITY_OK, knownPropertyNames, classCoverage);
        } else if (!unrestrictedInstances.isEmpty()) {
            recordUnrestrictedClassSideCoverage(clazz, QUALITY_INSTANCE_BASED, knownPropertyNames, classCoverage);
        }
        if (complete) {
            setClassQuality(clazz, direction, QUALITY_OK);
        } else if (!coveredInstances.isEmpty()) {
            setClassQuality(clazz, direction, QUALITY_INSTANCE_BASED);
        }
    }

    protected void checkPropertiesByClassWithLimits(@Nonnull Schema schema, @Nonnull List<SchemaClass> classes, @Nonnull Set<String> checkedProperties,
                                                    @Nonnull String propertyValuesClause, @Nonnull Map<SchemaClass, Boolean> classBlankInstances,
                                                    @Nonnull Set<String> reportedClasses, @Nullable Set<String> knownPropertyNames,
                                                    @Nonnull Map<SchemaClass, Integer> classCoverage, @Nonnull SchemaExtractorRequestDto request,
                                                    @Nonnull LinkedClassType direction) {
        logClassPropertyProcedure(request, direction == LinkedClassType.SOURCE ? "checkOutgoingPropertiesByClassWithLimits" : "checkIncomingPropertiesByClassWithLimits", null);
        for (SchemaClass clazz : classes) {
            if (getClassQuality(clazz, direction) != QUALITY_OK) {
                checkPropertiesForClassWithLimits(schema, clazz, checkedProperties, propertyValuesClause, classBlankInstances, reportedClasses, knownPropertyNames,
                        classCoverage, request, direction);
            }
        }
    }

    // knownPropertyNames, classCoverage - as in checkPropertiesForClass
    protected void checkPropertiesForClassWithLimits(@Nonnull Schema schema, @Nonnull SchemaClass clazz, @Nonnull Set<String> checkedProperties,
                                                     @Nonnull String propertyValuesClause, @Nonnull Map<SchemaClass, Boolean> classBlankInstances,
                                                     @Nonnull Set<String> reportedClasses, @Nullable Set<String> knownPropertyNames,
                                                     @Nonnull Map<SchemaClass, Integer> classCoverage, @Nonnull SchemaExtractorRequestDto request,
                                                     @Nonnull LinkedClassType direction) {
        logClassPropertyProcedure(request, direction == LinkedClassType.SOURCE ? "checkOutgoingPropertiesForClassWithLimits" : "checkIncomingPropertiesForClassWithLimits",
                clazz.getFullName());
        Long classSize = getClassInstanceCount(clazz);

        // a) increasing LIMITs (not above the class size) until the first failed query; each link keeps the count from its latest successful query
        // (the counts of the property discovery from classes with the same LIMIT are used instead of the query)
        Map<String, TripleCount> limitCounts = new HashMap<>();
        Long successfulLimit = null;
        SchemaExtractorMessage firstLimitFailure = null;
        for (Long limit : classPropertyLimits) {
            if (classSize != null && limit > classSize) {
                break;
            }
            boolean unrestricted = propertyValuesClause.isEmpty();
            Map<String, Long> counts = reusePropertyDiscoveryCounts(clazz, limit, checkedProperties, unrestricted ? knownPropertyNames : null, request, direction);
            if (counts == null) {
                SparqlQueryBuilder queryBuilder = buildClassPropertiesQuery(selectClassPropertiesQuery(request, direction, true), clazz, propertyValuesClause, request)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
                QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (retryWithoutPropertyValues(queryBuilder, queryResponse, request)) {
                    queryBuilder = withoutPropertyValues(queryBuilder, request);
                    queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                }
                unrestricted = isUnrestrictedClassSideQuery(queryBuilder);
                counts = readGroupedCounts(queryResponse, SPARQL_QUERY_BINDING_NAME_PROPERTY, checkedProperties, unrestricted ? knownPropertyNames : null, request, true);
                if (counts == null) {
                    // only a failure of the first LIMIT query is reported
                    if (successfulLimit == null) {
                        firstLimitFailure = addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT, clazz.getFullName(), null, queryBuilder);
                    }
                    break;
                }
            }
            if (unrestricted) {
                recordUnrestrictedClassSideCoverage(clazz, QUALITY_LIMIT_BASED, knownPropertyNames, classCoverage);
            }
            counts.forEach((propertyName, count) -> limitCounts.put(propertyName, new TripleCount(count, limit)));
            successfulLimit = limit;
        }
        if (successfulLimit != null) {
            // b) the limit based counts do not replace the counts found before
            limitCounts.forEach((propertyName, count) -> addClassPropertyLink(clazz, propertyName, count.getTripleCount(), count.getTripleCountBase(), false, true, direction));
            setClassPropertyLimit(clazz, direction, successfulLimit);
            raiseClassQuality(clazz, direction, QUALITY_LIMIT_BASED);
            return;
        }

        // c) instance based check for a sample of up to 1000 non-blank class instances
        List<String> instances = readClassInstanceSample(schema, clazz, classBlankInstances, request);
        if (instances == null || instances.isEmpty()) {
            return;
        }
        Map<String, Long> instanceCounts = new HashMap<>();
        Set<String> unrestrictedInstances = new HashSet<>();
        Set<String> coveredInstances = executeInstanceBatches(schema, buildClassPropertiesQuery(selectInstancePropertiesQuery(request, direction), clazz, propertyValuesClause, request),
                instances, SPARQL_QUERY_BINDING_NAME_PROPERTY, checkedProperties, instanceCounts, clazz.getFullName(), reportedClasses, null, knownPropertyNames,
                unrestrictedInstances, request);
        // the counts are used if the sample is large enough (at least 500 instances or at least 50% of the class) and at least 50% of it is covered
        // (for a property not in the list, covered by the answers without the property VALUES clause)
        boolean enoughInstances = instances.size() >= 500 || (classSize != null && instances.size() * 2L >= classSize);
        boolean countsUsable = enoughInstances && coveredInstances.size() * 2L >= instances.size();
        boolean unrestrictedCountsUsable = enoughInstances && unrestrictedInstances.size() * 2L >= instances.size();
        Long countBase = countsUsable ? (long) coveredInstances.size() : null;
        instanceCounts.forEach((propertyName, count) -> {
            boolean listed = checkedProperties.contains(propertyName);
            boolean usable = listed ? countsUsable : unrestrictedCountsUsable;
            long covered = listed ? coveredInstances.size() : unrestrictedInstances.size();
            addClassPropertyLink(clazz, propertyName, usable ? count : null, usable ? covered : null, false, true, direction);
        });
        if (unrestrictedCountsUsable) {
            recordUnrestrictedClassSideCoverage(clazz, QUALITY_LIMIT_BASED, knownPropertyNames, classCoverage);
        }
        if (countsUsable) {
            // the failed first LIMIT query is replaced by the sample
            if (firstLimitFailure != null) {
                firstLimitFailure.setMessageLevel(NOTE);
            }
            setClassPropertyLimit(clazz, direction, countBase);
            raiseClassQuality(clazz, direction, QUALITY_LIMIT_BASED);
        }
    }

    protected void checkIndividualClassPropertyPairs(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                     @Nonnull List<SchemaClass> classes, @Nonnull Map<SchemaClass, Integer> classFailures,
                                                     @Nonnull Map<String, Integer> propertyFailures, @Nonnull Map<SchemaClass, Integer> classSkippedPairChecks,
                                                     @Nonnull Map<String, Integer> propertySkippedPairChecks, @Nullable Map<SchemaClass, Integer> classCoverage,
                                                     @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        // classCoverage is given in the second pass only
        logClassPropertyProcedure(request, (classCoverage != null ? EXTRA_CP_ANALYSIS : "")
                + (direction == LinkedClassType.SOURCE ? "checkIndividualClassToPropertyPairs" : "checkIndividualPropertyToClassPairs"), null);
        Set<String> handledProperties = findHandledProperties(properties, classes, request, direction);
        boolean recountPartialCounts = request.getFineTuneTripleCounts() != SchemaExtractorRequestDto.FineTuneTripleCountsMode.None;
        // without the cross-check, the unresolved target class pairs of a property whose value sample found no non-literal objects are not checked
        boolean skipSampledAbsenceTargets = direction == LinkedClassType.TARGET
                && isNotTrue(request.getCrossCheckTargetClassesOnNonLiteralPropertyObjectCheckFailure());
        SchemaExtractorQueries checkQuery = direction == LinkedClassType.SOURCE ? CHECK_CLASS_AS_PROPERTY_SOURCE : CHECK_CLASS_AS_PROPERTY_TARGET;
        for (SchemaClass clazz : classes) {
            // second pass (classCoverage given): every class is checked for the added properties, a class covered completely by the first pass
            // (7 - its class based check found every link) only for the counts of the found links
            if (classCoverage == null && getClassQuality(clazz, direction) == QUALITY_OK) {
                continue;
            }
            boolean classCovered = classCoverage != null && classCoverage.getOrDefault(clazz, 0) == QUALITY_OK;
            Map<String, TripleCount> links = getClassPropertyLinks(clazz, direction);
            for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
                if (handledProperties.contains(property.getPropertyName())) {
                    continue;
                }
                TripleCount link = links.get(property.getPropertyName());
                if (link == null) {
                    // a complete class set of the property (or a completely covered class): this class is not linked to the property
                    if (getPropertyQuality(property, direction) == QUALITY_OK || classCovered) {
                        continue;
                    }
                    // a skipped check is not an answer: the pair stays unresolved (not a failure, but no 7 for the class or the property)
                    if (skipSampledAbsenceTargets && isFalse(nonLiteralObjectsExistence(property))) {
                        classSkippedPairChecks.merge(clazz, 1, Integer::sum);
                        propertySkippedPairChecks.merge(property.getPropertyName(), 1, Integer::sum);
                        continue;
                    }
                    // a) the class-property pair is checked individually (the answer "no" is not a failure)
                    SparqlQueryBuilder queryBuilder = buildClassPropertyPairQuery(checkQuery, clazz, property, request);
                    QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                    if (queryResponse.hasErrors()) {
                        classFailures.merge(clazz, 1, Integer::sum);
                        propertyFailures.merge(property.getPropertyName(), 1, Integer::sum);
                        addExtractionMessage(schema, WARNING, SchemaExtractorMessage.FunctionalityType.STRUCT, property.getPropertyName(), clazz.getFullName(), queryBuilder);
                        continue;
                    }
                    if (queryResponse.getResults().isEmpty()) {
                        continue;
                    }
                    link = addClassPropertyLink(clazz, property.getPropertyName(), null, null, false, false, direction);
                }
                if (link.getTripleCount() == null) {
                    // a), b) a missing count is always counted
                    determineClassPropertyTripleCount(schema, clazz, property, false, request, direction);
                } else if (recountPartialCounts && link.isPartialCount()) {
                    // c) a count found from partial data is recounted if fineTuneTripleCounts is All or CPRels
                    determineClassPropertyTripleCount(schema, clazz, property, true, request, direction);
                }
            }
        }
    }

    // A successful count replaces the count found before and clears its count base; after a failed recount the count found before is kept
    protected void determineClassPropertyTripleCount(@Nonnull Schema schema, @Nonnull SchemaClass clazz, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                     boolean recount, @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        SchemaExtractorQueries query = direction == LinkedClassType.SOURCE
                ? selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_SOURCE_TRIPLE_COUNT, FIND_PROPERTY_SOURCE_TRIPLE_COUNT_DISTINCT)
                : selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_TARGET_TRIPLE_COUNT, FIND_PROPERTY_TARGET_TRIPLE_COUNT_DISTINCT);
        SparqlQueryBuilder queryBuilder = buildClassPropertyPairQuery(query, clazz, property, request);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        Long count = !queryResponse.hasErrors() && queryResponse.getResults().size() == 1
                ? parseCount(queryResponse.getResults().get(0).getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT)) : null;
        if (count != null) {
            addClassPropertyLink(clazz, property.getPropertyName(), count, null, true, false, direction);
        } else {
            String side = direction == LinkedClassType.SOURCE ? "source" : "target";
            addExtractionMessage(schema, recount ? MESSAGE : WARNING, SchemaExtractorMessage.FunctionalityType.COUNT, property.getPropertyName(), clazz.getFullName(), queryBuilder,
                    recount ? "Query for exact property " + side + " triple count not successful. Using an estimate instead." : "Property " + side + " triple count unavailable");
        }
    }

    protected void setClassPropertyQualityMarks(@Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull List<SchemaClass> classes,
                                                @Nonnull Map<SchemaClass, Integer> classFailures, @Nonnull Map<String, Integer> propertyFailures,
                                                @Nonnull Map<SchemaClass, Integer> classSkippedPairChecks, @Nonnull Map<String, Integer> propertySkippedPairChecks,
                                                @Nullable Map<SchemaClass, Integer> classCoverage, @Nullable Map<SchemaClass, Integer> firstPassUnresolved,
                                                @Nullable Integer firstPassPropertyCount, @Nonnull LinkedClassType direction) {
        boolean secondPass = classCoverage != null && firstPassUnresolved != null && firstPassPropertyCount != null;
        for (SchemaClass clazz : classes) {
            // skipped pair checks are unresolved like the failed ones
            int unresolved = classFailures.getOrDefault(clazz, 0) + classSkippedPairChecks.getOrDefault(clazz, 0);
            if (secondPass) {
                // second pass: the class mark is for the listed and the added properties together; the class is complete if it was complete
                // after the first pass and no pair is unresolved; a LIMIT or sample based coverage by the first pass is kept
                unresolved += firstPassUnresolved.getOrDefault(clazz, 0);
                boolean complete = getClassQuality(clazz, direction) == QUALITY_OK && unresolved == 0;
                int quality = complete ? QUALITY_OK : classPropertyFailureQuality(unresolved, firstPassPropertyCount + properties.size());
                int coverage = classCoverage.getOrDefault(clazz, 0);
                if (!complete && coverage >= QUALITY_LIMIT_BASED && coverage < QUALITY_OK) {
                    quality = Math.max(quality, coverage);
                }
                setClassQuality(clazz, direction, quality);
            } else if (unresolved == 0) {
                setClassQuality(clazz, direction, QUALITY_OK);
            } else if (getClassQuality(clazz, direction) < QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED) {
                setClassQuality(clazz, direction, classPropertyFailureQuality(unresolved, properties.size()));
            }
        }
        boolean allClassesLimitBased = true;
        for (SchemaClass clazz : classes) {
            // second pass: the added properties are covered by the class based checks of the first pass
            int quality = secondPass ? classCoverage.getOrDefault(clazz, 0) : getClassQuality(clazz, direction);
            allClassesLimitBased = allClassesLimitBased && quality >= QUALITY_LIMIT_BASED;
        }
        for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
            // a property with skipped pair checks keeps the quality it already has (at least 3, see setPropertyQuality)
            if (propertySkippedPairChecks.getOrDefault(property.getPropertyName(), 0) > 0) {
                continue;
            }
            int failures = propertyFailures.getOrDefault(property.getPropertyName(), 0);
            if (failures == 0) {
                setPropertyQuality(property, direction, QUALITY_OK);
            } else {
                int quality = allClassesLimitBased ? QUALITY_LIMIT_BASED : classPropertyFailureQuality(failures, classes.size());
                setPropertyQuality(property, direction, Math.max(getPropertyQuality(property, direction), quality));
            }
        }
    }

    // 2 - less than 10% failed (also a single failure from at least 5 and two failures from at least 10), 1 - less than 30% failed, 0 - otherwise
    static int classPropertyFailureQuality(int failures, int total) {
        if (failures * 10L < total || (failures == 1 && total >= 5) || (failures == 2 && total >= 10)) {
            return 2;
        }
        return failures * 10L < total * 3L ? 1 : 0;
    }

    // Copies the class-property links to the property source (target) class lists; the counts of the property discovery from classes are released
    protected void publishClassPropertyLinks(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull List<SchemaClass> classes,
                                             @Nonnull Map<String, SchemaExtractorQueries> emptyClassQueries,
                                             @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        for (SchemaClass clazz : schema.getClasses()) {
            setPropertyDiscoveryCounts(clazz, direction, null, null);
        }
        for (SchemaClass clazz : classes) {
            getClassPropertyLinks(clazz, direction).forEach((propertyName, link) -> {
                SchemaExtractorPropertyNodeInfo property = properties.get(propertyName);
                if (property != null) {
                    publishClassPropertyLink(clazz, property, link, direction);
                }
            });
        }
        boolean logNoClasses = SchemaExtractorRequestDto.NoClassesLoggingOptions.yes.equals(request.getLogNoClassesForProperty())
                || (direction == LinkedClassType.SOURCE && SchemaExtractorRequestDto.NoClassesLoggingOptions.sourcesOnly.equals(request.getLogNoClassesForProperty()));
        if (logNoClasses) {
            for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
                if (getPropertyQuality(property, direction) == QUALITY_OK && getPropertyLinkedClasses(property, direction).isEmpty()) {
                    // the property based query with the empty answer, or a diagnostic name if the empty class set was found by other checks
                    SchemaExtractorQueries emptyClassQuery = emptyClassQueries.get(property.getPropertyName());
                    String queryName = emptyClassQuery != null ? emptyClassQuery.name()
                            : (direction == LinkedClassType.SOURCE ? "No_Source_Class_For_Property" : "No_Target_Class_For_Property");
                    SchemaExtractorMessage message = new SchemaExtractorMessage(INFO, direction == LinkedClassType.SOURCE ? "No source class for a property" : "No target class for a property",
                            property.getPropertyName(), null, queryName, null);
                    message.setFunctionalityType(SchemaExtractorMessage.FunctionalityType.STRUCT);
                    schema.getMessages().add(message);
                }
            }
        }
    }

    // Adds the class to the property source (target) class list with the count of the class-property link
    private void publishClassPropertyLink(@Nonnull SchemaClass clazz, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull TripleCount link,
                                          @Nonnull LinkedClassType direction) {
        SchemaExtractorClassNodeInfo linkedClass = new SchemaExtractorClassNodeInfo(clazz.getFullName(), link.getTripleCount(), clazz.getClassificationProperty(), clazz.getIsLiteral());
        linkedClass.setTripleCountBase(link.getTripleCountBase());
        linkedClass.setCountBaseSampleByProperty(link.getCountBaseSampleByProperty());
        linkedClass.setTripleCountEstimated(link.getTripleCountEstimated());
        getPropertyLinkedClasses(property, direction).add(linkedClass);
    }

    // The properties with a complete source (target) class set and all counts known
    @Nonnull
    protected Set<String> findHandledProperties(@Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull List<SchemaClass> classes,
                                                @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        Map<String, Integer> countsMarks = determineCountsMarks(classes, request, direction);
        return properties.values().stream()
                .filter(property -> getPropertyQuality(property, direction) == QUALITY_OK
                        && countsMarks.getOrDefault(property.getPropertyName(), COUNTS_OK) == COUNTS_OK)
                .map(SchemaExtractorPropertyNodeInfo::getPropertyName)
                .collect(Collectors.toSet());
    }

    // The count marks of the properties from all class-property links (properties without links are not included: they have nothing to count).
    // A count found from partial data is not final if it is recounted (fineTuneTripleCounts is All or CPRels).
    @Nonnull
    protected Map<String, Integer> determineCountsMarks(@Nonnull List<SchemaClass> classes, @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        boolean recountPartialCounts = request.getFineTuneTripleCounts() != SchemaExtractorRequestDto.FineTuneTripleCountsMode.None;
        Map<String, Boolean> someCountsKnown = new HashMap<>();
        Map<String, Boolean> allCountsFinal = new HashMap<>();
        for (SchemaClass clazz : classes) {
            getClassPropertyLinks(clazz, direction).forEach((propertyName, link) -> {
                boolean countKnown = link.getTripleCount() != null;
                someCountsKnown.merge(propertyName, countKnown, Boolean::logicalOr);
                allCountsFinal.merge(propertyName, countKnown && !(recountPartialCounts && link.isPartialCount()), Boolean::logicalAnd);
            });
        }
        Map<String, Integer> countsMarks = new HashMap<>();
        allCountsFinal.forEach((propertyName, allFinal) ->
                countsMarks.put(propertyName, allFinal ? COUNTS_OK : (someCountsKnown.get(propertyName) ? COUNTS_PARTIAL : COUNTS_NONE)));
        return countsMarks;
    }

    // Runs the query for all instances and, if it fails, for parts of 100, 10 and 1 instances (only the failed parts are split).
    // Returns the instances covered by the successful (also empty) responses; the counts are summed up by the key value.
    // unrestrictedInstances - the class based check: a batch query with the property VALUES clause can be retried without it (see retryWithoutPropertyValues),
    // the instances covered by the answers without the clause are added; the properties not in the list (knownPropertyNames) are accepted only from these answers
    @Nonnull
    private Set<String> executeInstanceBatches(@Nonnull Schema schema, @Nonnull SparqlQueryBuilder queryBuilder, @Nonnull List<String> instances,
                                               @Nonnull String keyBinding, @Nonnull Set<String> acceptedKeys, @Nonnull Map<String, Long> counts,
                                               @Nonnull String entity, @Nonnull Set<String> reportedEntities, @Nullable String failureText,
                                               @Nullable Set<String> knownPropertyNames, @Nullable Set<String> unrestrictedInstances,
                                               @Nonnull SchemaExtractorRequestDto request) {
        Set<String> coveredInstances = new HashSet<>();
        if (instances.isEmpty()) {
            return coveredInstances;
        }
        SparqlQueryBuilder batchQueryBuilder = withInstanceBindings(request, queryBuilder, instances);
        QueryResponse batchResponse = sparqlEndpointProcessor.read(request, batchQueryBuilder);
        if (unrestrictedInstances != null && retryWithoutPropertyValues(batchQueryBuilder, batchResponse, request)) {
            batchQueryBuilder = withInstanceBindings(request, withoutPropertyValues(queryBuilder, request), instances);
            batchResponse = sparqlEndpointProcessor.read(request, batchQueryBuilder);
        }
        boolean unrestricted = unrestrictedInstances != null && isUnrestrictedClassSideQuery(batchQueryBuilder);
        Map<String, Long> batchCounts = readGroupedCounts(batchResponse, keyBinding, acceptedKeys,
                unrestrictedInstances == null || unrestricted ? knownPropertyNames : null, request, true);
        if (batchCounts != null) {
            batchCounts.forEach((key, count) -> counts.merge(key, count, Long::sum));
            coveredInstances.addAll(instances);
            if (unrestricted) {
                unrestrictedInstances.addAll(instances);
            }
            return coveredInstances;
        }
        if (instances.size() == 1) {
            // failed multi-instance queries are not reported
            reportSingletonFailure(schema, entity, batchQueryBuilder, failureText, reportedEntities);
            return coveredInstances;
        }
        int partSize = instances.size() > 100 ? 100 : (instances.size() > 10 ? 10 : 1);
        for (List<String> part : Lists.partition(instances, partSize)) {
            coveredInstances.addAll(executeInstanceBatches(schema, queryBuilder, part, keyBinding, acceptedKeys, counts, entity, reportedEntities, failureText, knownPropertyNames,
                    unrestrictedInstances, request));
        }
        return coveredInstances;
    }

    // A batch of instances is given by a VALUES clause; a single instance is bound directly into the corresponding single instance query
    // (a simpler query without VALUES), if the query has one. The single instance query gets the bindings of the batch query (property,
    // classification property, class / property values, DISTINCT) except the instance VALUES clause (the batch builder is reused for all
    // batches, so it can hold the clause of an earlier batch).
    @Nonnull
    private SparqlQueryBuilder withInstanceBindings(@Nonnull SchemaExtractorRequestDto request, @Nonnull SparqlQueryBuilder queryBuilder, @Nonnull List<String> instances) {
        if (instances.size() != 1) {
            return queryBuilder.withInstanceValues(instances);
        }
        SchemaExtractorQueries singleInstanceQuery = switch (SchemaExtractorQueries.valueOf(queryBuilder.getQueryName())) {
            case FIND_INSTANCE_OUTGOING_PROPERTIES -> FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES;
            case FIND_INSTANCE_OUTGOING_PROPERTIES_DISTINCT -> FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES_DISTINCT;
            case FIND_INSTANCE_INCOMING_PROPERTIES -> FIND_SINGLE_INSTANCE_INCOMING_PROPERTIES;
            case FIND_INSTANCE_INCOMING_PROPERTIES_DISTINCT -> FIND_SINGLE_INSTANCE_INCOMING_PROPERTIES_DISTINCT;
            default -> null;
        };
        if (singleInstanceQuery == null) {
            return queryBuilder.withInstanceValues(instances);
        }
        SparqlQueryBuilder singleInstanceQueryBuilder = new SparqlQueryBuilder(request.getQueries().get(singleInstanceQuery.name()), singleInstanceQuery);
        singleInstanceQueryBuilder.getContextMap().putAll(queryBuilder.getContextMap());
        singleInstanceQueryBuilder.getContextMap().remove(SPARQL_QUERY_BINDING_NAME_INSTANCE_VALUES);
        return singleInstanceQueryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_INSTANCE, instances.get(0));
    }

    // Only the first failed single instance query of the property (class) is reported
    private void reportSingletonFailure(@Nonnull Schema schema, @Nonnull String entity, @Nonnull SparqlQueryBuilder queryBuilder, @Nullable String failureText,
                                        @Nonnull Set<String> reportedEntities) {
        if (reportedEntities.add(entity)) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE, entity, null, queryBuilder, failureText);
        }
    }

    // The instance based check of the property classes (directClassCheckForProperty, step c): readPropertyClassInstanceBatch for all instances and,
    // if it fails, for parts of 100, 10 and 1 instances (only the failed parts are split), as in executeInstanceBatches. Returns the instances covered
    // by the successful (also empty) answers; the class counts are summed up, the classes with an estimated count are added to estimatedClasses.
    @Nonnull
    private Set<String> executePropertyClassInstanceBatches(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull String classificationProperty,
                                                            @Nonnull Map<String, SchemaClass> classesByName, @Nonnull List<String> instances,
                                                            @Nonnull Map<String, Long> instanceCounts, @Nonnull Set<String> failedCountLookups,
                                                            @Nonnull Map<String, Long> counts, @Nonnull Set<String> estimatedClasses, @Nonnull Set<String> reportedProperties,
                                                            @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        Set<String> coveredInstances = new HashSet<>();
        if (instances.isEmpty()) {
            return coveredInstances;
        }
        Map<String, Long> batchCounts = readPropertyClassInstanceBatch(schema, property, classificationProperty, classesByName, instances, instanceCounts,
                failedCountLookups, estimatedClasses, reportedProperties, request, direction);
        if (batchCounts != null) {
            for (Map.Entry<String, Long> batchCount : batchCounts.entrySet()) {
                counts.merge(batchCount.getKey(), batchCount.getValue(), Long::sum);
            }
            coveredInstances.addAll(instances);
            return coveredInstances;
        }
        if (instances.size() == 1) {
            return coveredInstances;
        }
        int partSize = instances.size() > 100 ? 100 : (instances.size() > 10 ? 10 : 1);
        for (List<String> part : Lists.partition(instances, partSize)) {
            coveredInstances.addAll(executePropertyClassInstanceBatches(schema, property, classificationProperty, classesByName, part, instanceCounts,
                    failedCountLookups, counts, estimatedClasses, reportedProperties, request, direction));
        }
        return coveredInstances;
    }

    // The class counts of a batch of property instances. If all instances have the same known triple count, the class membership counts of the instances
    // are multiplied by it (the instance classes are not queried together with the property triples); otherwise, or if this fails, the class triple counts
    // of the instances are queried (FIND_PROPERTY_SOURCES / TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES). A single instance: readPropertyClassSingleton.
    // Returns null if the query failed.
    @Nullable
    private Map<String, Long> readPropertyClassInstanceBatch(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull String classificationProperty,
                                                             @Nonnull Map<String, SchemaClass> classesByName, @Nonnull List<String> instances,
                                                             @Nonnull Map<String, Long> instanceCounts, @Nonnull Set<String> failedCountLookups,
                                                             @Nonnull Set<String> estimatedClasses, @Nonnull Set<String> reportedProperties,
                                                             @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        if (instances.size() == 1) {
            return readPropertyClassSingleton(schema, property, classificationProperty, classesByName, instances.get(0), instanceCounts, failedCountLookups,
                    estimatedClasses, reportedProperties, request, direction);
        }
        Long tripleCount = instanceCounts.get(instances.get(0));
        boolean sameTripleCount = tripleCount != null && tripleCount > 0;
        for (String instance : instances) {
            sameTripleCount = sameTripleCount && tripleCount.equals(instanceCounts.get(instance));
        }
        if (sameTripleCount) {
            SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_CLASS_MEMBERSHIP_COUNTS_FOR_INSTANCES, FIND_CLASS_MEMBERSHIP_COUNTS_FOR_INSTANCES_DISTINCT);
            SparqlQueryBuilder queryBuilder = buildPropertyClassesQuery(query, property, classificationProperty, classesByName, request).withInstanceValues(instances);
            Map<String, Long> memberships = readGroupedCounts(sparqlEndpointProcessor.read(request, queryBuilder), SPARQL_QUERY_BINDING_NAME_CLASS, classesByName.keySet(), true);
            Map<String, Long> counts = memberships == null ? null : weightClassMemberships(memberships, tripleCount);
            if (counts != null) {
                return counts;
            }
        }
        SchemaExtractorQueries query = direction == LinkedClassType.SOURCE
                ? selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES, FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT)
                : selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES, FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT);
        SparqlQueryBuilder queryBuilder = buildPropertyClassesQuery(query, property, classificationProperty, classesByName, request).withInstanceValues(instances);
        return readGroupedCounts(sparqlEndpointProcessor.read(request, queryBuilder), SPARQL_QUERY_BINDING_NAME_CLASS, classesByName.keySet(), true);
    }

    // A single property instance: its classes (without the property triples) multiplied by its triple count. A triple count not known from the instance
    // list is asked once per instance (FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT / OBJECT_INSTANCE); if it is not found, each class of the instance gets 1
    // (a lower bound) and is added to estimatedClasses, the instance is covered. Only the first failed query of the property is reported.
    // Returns null if the class query failed.
    @Nullable
    private Map<String, Long> readPropertyClassSingleton(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull String classificationProperty,
                                                         @Nonnull Map<String, SchemaClass> classesByName, @Nonnull String instance,
                                                         @Nonnull Map<String, Long> instanceCounts, @Nonnull Set<String> failedCountLookups,
                                                         @Nonnull Set<String> estimatedClasses, @Nonnull Set<String> reportedProperties,
                                                         @Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_CLASSES_FOR_SINGLE_INSTANCE, FIND_CLASSES_FOR_SINGLE_INSTANCE_DISTINCT);
        SparqlQueryBuilder queryBuilder = buildPropertyClassesQuery(query, property, classificationProperty, classesByName, request)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_INSTANCE, instance);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors()) {
            reportSingletonFailure(schema, property.getPropertyName(), queryBuilder, null, reportedProperties);
            return null;
        }
        Map<String, Long> memberships = new LinkedHashMap<>();
        for (QueryResult queryResult : queryResponse.getResults()) {
            QueryResultObject classObject = queryResult.getResultObject(SPARQL_QUERY_BINDING_NAME_CLASS);
            if (classObject == null) {
                reportSingletonFailure(schema, property.getPropertyName(), queryBuilder, null, reportedProperties);
                return null;
            }
            // a blank node class is not a schema class
            String className = classObject.getFullName();
            if (className != null && classesByName.containsKey(className)) {
                memberships.merge(className, 1L, Long::sum);
            }
        }
        if (memberships.isEmpty()) {
            return memberships;
        }
        Long tripleCount = instanceCounts.get(instance);
        if (tripleCount == null && !failedCountLookups.contains(instance)) {
            SchemaExtractorQueries countQuery = direction == LinkedClassType.SOURCE
                    ? selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT_INSTANCE, FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT_INSTANCE_DISTINCT)
                    : selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_TRIPLE_COUNT_FOR_OBJECT_INSTANCE, FIND_PROPERTY_TRIPLE_COUNT_FOR_OBJECT_INSTANCE_DISTINCT);
            SparqlQueryBuilder countQueryBuilder = new SparqlQueryBuilder(request.getQueries().get(countQuery.name()), countQuery)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_INSTANCE, instance);
            QueryResponse countResponse = sparqlEndpointProcessor.read(request, countQueryBuilder);
            tripleCount = !countResponse.hasErrors() && countResponse.getResults().size() == 1
                    ? parseCount(countResponse.getResults().get(0).getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT)) : null;
            if (tripleCount == null) {
                failedCountLookups.add(instance);
                reportSingletonFailure(schema, property.getPropertyName(), countQueryBuilder, null, reportedProperties);
            } else {
                instanceCounts.put(instance, tripleCount);
            }
        }
        if (tripleCount == null) {
            estimatedClasses.addAll(memberships.keySet());
            return memberships;
        }
        if (tripleCount == 0L) {
            return new HashMap<>();
        }
        Map<String, Long> counts = weightClassMemberships(memberships, tripleCount);
        if (counts == null) {
            reportSingletonFailure(schema, property.getPropertyName(), queryBuilder, null, reportedProperties);
        }
        return counts;
    }

    // The class membership counts multiplied by the triple count of an instance; null on an overflow
    @Nullable
    private Map<String, Long> weightClassMemberships(@Nonnull Map<String, Long> memberships, long tripleCount) {
        Map<String, Long> counts = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, Long> membership : memberships.entrySet()) {
                counts.put(membership.getKey(), Math.multiplyExact(membership.getValue(), tripleCount));
            }
        } catch (ArithmeticException e) {
            return null;
        }
        return counts;
    }

    // Reads the grouped counts (or only the key values) of the accepted keys; returns null if the query failed or returned an invalid count.
    // Some endpoints answer an empty grouped result with one row with an unbound key and the count 0 - this is an empty result.
    @Nullable
    private Map<String, Long> readGroupedCounts(@Nonnull QueryResponse queryResponse, @Nonnull String keyBinding, @Nonnull Set<String> acceptedKeys, boolean withCounts) {
        return readGroupedCounts(queryResponse, keyBinding, acceptedKeys, null, null, withCounts);
    }

    // In the property list expansion (knownPropertyNames given) a property not in the list is accepted too (see isNewPropertyName)
    @Nullable
    private Map<String, Long> readGroupedCounts(@Nonnull QueryResponse queryResponse, @Nonnull String keyBinding, @Nonnull Set<String> acceptedKeys,
                                                @Nullable Set<String> knownPropertyNames, @Nullable SchemaExtractorRequestDto request, boolean withCounts) {
        if (queryResponse.hasErrors()) {
            return null;
        }
        // in the order of the result
        Map<String, Long> counts = new LinkedHashMap<>();
        for (QueryResult queryResult : queryResponse.getResults()) {
            QueryResultObject keyObject = queryResult.getResultObject(keyBinding);
            Long count = withCounts ? parseCount(queryResult.getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT)) : null;
            if (keyObject == null) {
                if (!withCounts || Long.valueOf(0L).equals(count)) {
                    continue;
                }
                return null;
            }
            // a blank node key (e.g. an instance classified by a blank node) is not a schema class or property
            String key = keyObject.getFullName();
            if (key == null) {
                continue;
            }
            if (withCounts && count == null) {
                return null;
            }
            if (acceptedKeys.contains(key) || isNewPropertyName(key, knownPropertyNames, request)) {
                if (!withCounts) {
                    counts.put(key, null);
                } else if (count > 0) {
                    counts.merge(key, count, Long::sum);
                }
            }
        }
        return counts;
    }

    // An empty answer of a grouped query: no rows, or (with counts) only rows with an unbound key and the count 0, which some endpoints give
    // for an empty grouped result (the rows readGroupedCounts skips as empty). A failed query is not empty.
    private boolean isEmptyGroupedResult(@Nonnull QueryResponse queryResponse, @Nonnull String keyBinding, boolean withCounts) {
        if (queryResponse.hasErrors()) {
            return false;
        }
        return queryResponse.getResults().stream().allMatch(queryResult -> withCounts && queryResult.getResultObject(keyBinding) == null
                && Long.valueOf(0L).equals(parseCount(queryResult.getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT))));
    }

    // A property found outside the property list: a valid URI, not in an excluded namespace and not a known property (false without knownPropertyNames)
    private boolean isNewPropertyName(@Nonnull String propertyName, @Nullable Set<String> knownPropertyNames, @Nullable SchemaExtractorRequestDto request) {
        return knownPropertyNames != null && request != null && !knownPropertyNames.contains(propertyName)
                && SchemaUtil.isValidURI(propertyName) && isNotExcludedResource(propertyName, request.getExcludedNamespaces());
    }

    @Nullable
    private Long parseCount(@Nullable String value) {
        if (value == null) {
            return null;
        }
        try {
            long count = Long.parseLong(value);
            return count >= 0 ? count : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    protected boolean hasNoBlankNodes(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                      @Nonnull LinkedClassType direction) {
        Boolean hasBlankNodes = getKnownBlankNodes(schema, property, direction);
        if (hasBlankNodes != null) {
            return !hasBlankNodes;
        }
        // the blank node statistics are not available - check the blank node presence
        SchemaExtractorQueries query = direction == LinkedClassType.SOURCE ? CHECK_PROPERTY_BLANK_SUBJECTS : CHECK_PROPERTY_BLANK_OBJECTS;
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        return !queryResponse.hasErrors() && queryResponse.getResults().isEmpty();
    }

    // TRUE or FALSE if the blank node presence among the subjects (SOURCE) or objects (TARGET) of the property is known from the statistics, null otherwise
    @Nullable
    private Boolean getKnownBlankNodes(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull LinkedClassType direction) {
        Boolean schemaHasBlankNodes = direction == LinkedClassType.SOURCE ? schema.getHasBlankNodeSubjects() : schema.getHasBlankNodeObjects();
        Long blankNodes = direction == LinkedClassType.SOURCE ? property.getBlankNodeSubjects() : property.getBlankNodeObjects();
        if (isFalse(schemaHasBlankNodes) || Long.valueOf(0L).equals(blankNodes)) {
            return Boolean.FALSE;
        }
        if (blankNodes != null && blankNodes > 0) {
            return Boolean.TRUE;
        }
        return null;
    }

    // The class blank node presence check result is shared by the SOURCE and TARGET checks
    protected boolean hasNoBlankInstances(@Nonnull Schema schema, @Nonnull SchemaClass clazz, @Nonnull Map<SchemaClass, Boolean> classBlankInstances,
                                          @Nonnull SchemaExtractorRequestDto request) {
        Boolean hasBlankInstances = getKnownBlankInstances(schema, clazz, classBlankInstances);
        if (hasBlankInstances == null && !classBlankInstances.containsKey(clazz)) {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_CLASS_BLANK_INSTANCES.name()), CHECK_CLASS_BLANK_INSTANCES)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_FULL, clazz.getFullName(), clazz.getIsLiteral());
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            // a failed check leaves the blank node presence unknown
            hasBlankInstances = queryResponse.hasErrors() ? null : !queryResponse.getResults().isEmpty();
            classBlankInstances.put(clazz, hasBlankInstances);
        }
        return isFalse(hasBlankInstances);
    }

    // TRUE or FALSE if the blank node presence of the class instances is known, null otherwise
    @Nullable
    private Boolean getKnownBlankInstances(@Nonnull Schema schema, @Nonnull SchemaClass clazz, @Nonnull Map<SchemaClass, Boolean> classBlankInstances) {
        if (isFalse(schema.getHasBlankNodeSubjects()) || Long.valueOf(0L).equals(clazz.getBlankNodeCount())) {
            return Boolean.FALSE;
        }
        if (clazz.getBlankNodeCount() != null && clazz.getBlankNodeCount() > 0) {
            return Boolean.TRUE;
        }
        return classBlankInstances.get(clazz);
    }

    // The property subjects (SOURCE) or objects (TARGET) with their triple counts, in the order of the answer; if this query fails, the instances
    // without counts (null values). Returns null if both queries failed (reported with the query with counts, the other one in the message note).
    @Nullable
    protected Map<String, Long> readPropertyInstances(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                                      @Nonnull LinkedClassType direction) {
        SchemaExtractorQueries countedQuery = direction == LinkedClassType.SOURCE
                ? selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT, FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT)
                : selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT, FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT);
        SparqlQueryBuilder countedQueryBuilder = new SparqlQueryBuilder(request.getQueries().get(countedQuery.name()), countedQuery)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        Map<String, Long> instanceCounts = readCountedInstances(sparqlEndpointProcessor.read(request, countedQueryBuilder));
        if (instanceCounts != null) {
            return instanceCounts;
        }
        SchemaExtractorQueries query = direction == LinkedClassType.SOURCE ? FIND_PROPERTY_SUBJECTS_INSTANCES : FIND_PROPERTY_OBJECTS_INSTANCES;
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        List<String> instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
        if (instances == null) {
            SchemaExtractorMessage message = addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE, property.getPropertyName(), null,
                    countedQueryBuilder, direction == LinkedClassType.SOURCE ? "Property subject enumeration not successful. The instance-based fallback can not be used."
                            : "Property object enumeration not successful. The instance-based fallback can not be used.");
            message.setNote(direction == LinkedClassType.SOURCE ? "Query FIND_PROPERTY_SUBJECTS_INSTANCES failing, as well" : "Query FIND_PROPERTY_OBJECTS_INSTANCES failing, as well");
            return null;
        }
        instanceCounts = new LinkedHashMap<>();
        for (String instance : instances) {
            instanceCounts.put(instance, null);
        }
        return instanceCounts;
    }

    // The IRI values of ?x with their counts (literals are skipped, as in readInstances); null if the query failed or a row has no ?x,
    // no valid positive count or a repeated ?x
    @Nullable
    private Map<String, Long> readCountedInstances(@Nonnull QueryResponse queryResponse) {
        if (queryResponse.hasErrors()) {
            return null;
        }
        Map<String, Long> instanceCounts = new LinkedHashMap<>();
        for (QueryResult queryResult : queryResponse.getResults()) {
            QueryResultObject instance = queryResult.getResultObject(SPARQL_QUERY_BINDING_NAME_X);
            if (instance == null) {
                return null;
            }
            if (isTrue(instance.getIsLiteral()) || instance.getValue() == null) {
                continue;
            }
            Long count = parseCount(queryResult.getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
            if (count == null || count == 0L || instanceCounts.put(SchemaUtil.addAngleBracketsToString(instance.getValue()), count) != null) {
                return null;
            }
        }
        return instanceCounts;
    }

    @Nonnull
    private SparqlQueryBuilder buildClassInstancesQuery(@Nonnull SchemaExtractorQueries query, @Nonnull SchemaClass clazz, @Nullable Long limit, @Nonnull SchemaExtractorRequestDto request) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_FULL, clazz.getFullName(), clazz.getIsLiteral());
        if (limit != null) {
            queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
        }
        return queryBuilder;
    }

    // Up to 1000 non-blank class instances. If the class may have blank node instances, FILTER(isIRI) is used first; if this fails,
    // the instances are read without the filter (LIMIT 2000, no LIMIT for a class with less than 2000 instances) and blank nodes are skipped.
    @Nullable
    protected List<String> readClassInstanceSample(@Nonnull Schema schema, @Nonnull SchemaClass clazz, @Nonnull Map<SchemaClass, Boolean> classBlankInstances,
                                                   @Nonnull SchemaExtractorRequestDto request) {
        Long classSize = getClassInstanceCount(clazz);
        SparqlQueryBuilder queryBuilder;
        List<String> instances;
        if (isFalse(getKnownBlankInstances(schema, clazz, classBlankInstances))) {
            queryBuilder = isSmallEntity(classSize) ? buildClassInstancesQuery(FIND_CLASS_INSTANCES, clazz, null, request)
                    : buildClassInstancesQuery(FIND_CLASS_INSTANCES_WITH_LIMIT, clazz, (long) SMALL_ENTITY_SIZE, request);
            instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
        } else {
            queryBuilder = buildClassInstancesQuery(FIND_CLASS_IRI_INSTANCES_WITH_LIMIT, clazz, (long) SMALL_ENTITY_SIZE, request);
            instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
            if (instances == null) {
                queryBuilder = (classSize != null && classSize < 2000) ? buildClassInstancesQuery(FIND_CLASS_INSTANCES, clazz, null, request)
                        : buildClassInstancesQuery(FIND_CLASS_INSTANCES_WITH_LIMIT, clazz, 2000L, request);
                instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
            }
        }
        // only the failure of the last attempt is reported
        if (instances == null) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE, clazz.getFullName(), null, queryBuilder,
                    "Class sample enumeration not successful. The instance-based fallback can not be used.");
        }
        return instances != null && instances.size() > SMALL_ENTITY_SIZE ? new ArrayList<>(instances.subList(0, SMALL_ENTITY_SIZE)) : instances;
    }

    // The distinct IRI values of ?x as SPARQL terms (literals and blank nodes are skipped); null if the query failed
    @Nullable
    private List<String> readInstances(@Nonnull QueryResponse queryResponse) {
        if (queryResponse.hasErrors()) {
            return null;
        }
        Set<String> instances = new LinkedHashSet<>();
        for (QueryResult queryResult : queryResponse.getResults()) {
            QueryResultObject instance = queryResult.getResultObject(SPARQL_QUERY_BINDING_NAME_X);
            if (instance != null && isNotTrue(instance.getIsLiteral()) && instance.getValue() != null) {
                instances.add(SchemaUtil.addAngleBracketsToString(instance.getValue()));
            }
        }
        return new ArrayList<>(instances);
    }

    // Property centered query; with included classes, the classes are given in the class VALUES clause
    @Nonnull
    private SparqlQueryBuilder buildPropertyClassesQuery(@Nonnull SchemaExtractorQueries query, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                         @Nonnull String classificationProperty, @Nonnull Map<String, SchemaClass> classesByName,
                                                         @Nonnull SchemaExtractorRequestDto request) {
        String classValuesClause = StringUtils.EMPTY;
        if (!request.getIncludedClasses().isEmpty()) {
            classValuesClause = classesByName.values().stream()
                    .map(clazz -> isTrue(clazz.getIsLiteral()) ? clazz.getFullName() : SchemaUtil.addAngleBracketsToString(clazz.getFullName()))
                    .collect(Collectors.joining(" ", "VALUES ?" + SPARQL_QUERY_BINDING_NAME_CLASS + " { ", " } "));
        }
        return new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_VALUES, classValuesClause);
    }

    // Class centered query (outgoing or incoming properties of the class); the property VALUES clause can be empty
    @Nonnull
    private SparqlQueryBuilder buildClassPropertiesQuery(@Nonnull SchemaExtractorQueries query, @Nonnull SchemaClass clazz, @Nonnull String propertyValuesClause,
                                                         @Nonnull SchemaExtractorRequestDto request) {
        return new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, clazz.getFullName(), clazz.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, clazz.getFullName(), clazz.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, propertyValuesClause);
    }

    // A class centered query restricted by the property VALUES clause of the not handled properties (not by the included properties) is retried without
    // the clause, if the query and its retry both failed fast (e.g. the endpoint does not accept the clause)
    private boolean retryWithoutPropertyValues(@Nonnull SparqlQueryBuilder queryBuilder, @Nonnull QueryResponse queryResponse, @Nonnull SchemaExtractorRequestDto request) {
        String propertyValuesClause = queryBuilder.getContextMap().get(SPARQL_QUERY_BINDING_NAME_VALUES);
        return queryResponse.isBothAttemptsFailedFast() && request.getIncludedProperties().isEmpty() && StringUtils.isNotEmpty(propertyValuesClause)
                && StringUtils.contains(queryBuilder.getQueryString(), propertyValuesClause);
    }

    // The same class centered query without the property VALUES clause (a new builder, the given one can be reused for other instance batches)
    @Nonnull
    private SparqlQueryBuilder withoutPropertyValues(@Nonnull SparqlQueryBuilder queryBuilder, @Nonnull SchemaExtractorRequestDto request) {
        SchemaExtractorQueries query = SchemaExtractorQueries.valueOf(queryBuilder.getQueryName());
        SparqlQueryBuilder unrestrictedQueryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query);
        unrestrictedQueryBuilder.getContextMap().putAll(queryBuilder.getContextMap());
        return unrestrictedQueryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, StringUtils.EMPTY);
    }

    private boolean isUnrestrictedClassSideQuery(@Nonnull SparqlQueryBuilder queryBuilder) {
        return StringUtils.isEmpty(queryBuilder.getContextMap().get(SPARQL_QUERY_BINDING_NAME_VALUES));
    }

    @Nonnull
    private SparqlQueryBuilder buildClassPropertyPairQuery(@Nonnull SchemaExtractorQueries query, @Nonnull SchemaClass clazz, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                           @Nonnull SchemaExtractorRequestDto request) {
        return new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, clazz.getFullName(), clazz.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, clazz.getFullName(), clazz.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
    }

    @Nonnull
    private SchemaExtractorQueries selectClassPropertiesQuery(@Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction, boolean withLimits) {
        if (direction == LinkedClassType.SOURCE) {
            return withLimits ? selectQuery(request.getExactCountCalculations(), FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS, FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT)
                    : selectQuery(request.getExactCountCalculations(), FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS, FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT);
        }
        return withLimits ? selectQuery(request.getExactCountCalculations(), FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS, FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT)
                : selectQuery(request.getExactCountCalculations(), FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS, FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT);
    }

    @Nonnull
    private SchemaExtractorQueries selectInstancePropertiesQuery(@Nonnull SchemaExtractorRequestDto request, @Nonnull LinkedClassType direction) {
        return direction == LinkedClassType.SOURCE
                ? selectQuery(request.getExactCountCalculations(), FIND_INSTANCE_OUTGOING_PROPERTIES, FIND_INSTANCE_OUTGOING_PROPERTIES_DISTINCT)
                : selectQuery(request.getExactCountCalculations(), FIND_INSTANCE_INCOMING_PROPERTIES, FIND_INSTANCE_INCOMING_PROPERTIES_DISTINCT);
    }

    private SchemaExtractorMessage addExtractionMessage(@Nonnull Schema schema, @Nonnull SchemaExtractorMessage.MessageLevel level, @Nonnull SchemaExtractorMessage.FunctionalityType type,
                                                        @Nullable String entity, @Nullable String relatedEntity, @Nonnull SparqlQueryBuilder queryBuilder) {
        return addExtractionMessage(schema, level, type, entity, relatedEntity, queryBuilder, null);
    }

    // Adds a message about the query to the schema; the message is returned, as its level can be lowered when a backup succeeds
    private SchemaExtractorMessage addExtractionMessage(@Nonnull Schema schema, @Nonnull SchemaExtractorMessage.MessageLevel level, @Nonnull SchemaExtractorMessage.FunctionalityType type,
                                                        @Nullable String entity, @Nullable String relatedEntity, @Nonnull SparqlQueryBuilder queryBuilder, @Nullable String text) {
        SchemaExtractorMessage message = new SchemaExtractorMessage(level, text, entity, relatedEntity, queryBuilder.getQueryName(), queryBuilder.getQueryString());
        message.setFunctionalityType(type);
        schema.getMessages().add(message);
        return message;
    }

    private void addInvalidUriMessage(@Nonnull Schema schema, @Nullable String entity) {
        SchemaExtractorMessage message = new SchemaExtractorMessage(WARNING, "Invalid URI", entity, null, INVALID_URI, null);
        message.setFunctionalityType(SchemaExtractorMessage.FunctionalityType.INVALID_URI);
        schema.getMessages().add(message);
    }

    // The passes are logged in the console and the server log, the per property / per class steps only in the server log
    private void logClassPropertyProcedure(@Nonnull SchemaExtractorRequestDto request, @Nonnull String procedure, @Nullable String entity) {
        if (entity == null) {
            log.info(request.getCorrelationId() + " - " + procedure);
        } else {
            detailLog.info(request.getCorrelationId() + " - " + procedure + " [" + entity + "]");
        }
    }

    // Adds the class-property link if it is not there; the count is set if it is given and the link has no count yet (or replaceCount is set)
    @Nonnull
    private TripleCount addClassPropertyLink(@Nonnull SchemaClass clazz, @Nonnull String propertyName, @Nullable Long count, @Nullable Long countBase,
                                             boolean replaceCount, boolean partialCount, @Nonnull LinkedClassType direction) {
        return addClassPropertyLink(clazz, propertyName, count, countBase, replaceCount, partialCount, false, false, direction);
    }

    // An estimated count (a lower bound) does not replace an exact count (without a count base and not estimated). sampledByProperty: the count
    // base counts the checked property subjects (objects), otherwise the checked class instances; it is kept (as the base) with the count it came with
    @Nonnull
    private TripleCount addClassPropertyLink(@Nonnull SchemaClass clazz, @Nonnull String propertyName, @Nullable Long count, @Nullable Long countBase,
                                             boolean replaceCount, boolean partialCount, boolean estimatedCount, boolean sampledByProperty,
                                             @Nonnull LinkedClassType direction) {
        TripleCount link = getClassPropertyLinks(clazz, direction).computeIfAbsent(propertyName, name -> new TripleCount(null, null));
        boolean replace = replaceCount && (!estimatedCount || link.getTripleCountBase() != null || isTrue(link.getTripleCountEstimated()));
        if (count != null && (replace || link.getTripleCount() == null)) {
            link.setTripleCount(count);
            link.setTripleCountBase(countBase);
            link.setCountBaseSampleByProperty(sampledByProperty && countBase != null ? Boolean.TRUE : null);
            link.setPartialCount(partialCount);
            link.setTripleCountEstimated(estimatedCount ? Boolean.TRUE : null);
        }
        return link;
    }

    @Nonnull
    private Map<String, TripleCount> getClassPropertyLinks(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction) {
        return direction == LinkedClassType.SOURCE ? clazz.getOutgoingProperties() : clazz.getIncomingProperties();
    }

    @Nullable
    private Map<String, Long> getPropertyDiscoveryCounts(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction) {
        return direction == LinkedClassType.SOURCE ? clazz.getOutgoingPropertyDiscoveryCounts() : clazz.getIncomingPropertyDiscoveryCounts();
    }

    @Nullable
    private Long getPropertyDiscoveryLimit(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction) {
        return direction == LinkedClassType.SOURCE ? clazz.getOutgoingPropertyDiscoveryLimit() : clazz.getIncomingPropertyDiscoveryLimit();
    }

    private void setPropertyDiscoveryCounts(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction, @Nullable Map<String, Long> counts, @Nullable Long limit) {
        if (direction == LinkedClassType.SOURCE) {
            clazz.setOutgoingPropertyDiscoveryCounts(counts);
            clazz.setOutgoingPropertyDiscoveryLimit(limit);
        } else {
            clazz.setIncomingPropertyDiscoveryCounts(counts);
            clazz.setIncomingPropertyDiscoveryLimit(limit);
        }
    }

    // The counts of the property discovery from classes (readPropertiesForClass) answer the class based check query of the same scope (limit; null - the
    // full class), as it is the same query without VALUES. They are filtered as the query answer would be (the checked properties and, in the property
    // list expansion, the new ones); an existing count that the answer would not change (a full count that is not estimated, or any count for a LIMIT query) is left out.
    // For the full class they are not used if a link of a checked property without a count (or with a partial count to be recounted) is missing from them.
    // Returns null if there are no such counts.
    @Nullable
    private Map<String, Long> reusePropertyDiscoveryCounts(@Nonnull SchemaClass clazz, @Nullable Long limit, @Nonnull Set<String> checkedProperties,
                                                           @Nullable Set<String> knownPropertyNames, @Nonnull SchemaExtractorRequestDto request,
                                                           @Nonnull LinkedClassType direction) {
        Map<String, Long> discoveryCounts = getPropertyDiscoveryCounts(clazz, direction);
        if (discoveryCounts == null || !Objects.equals(getPropertyDiscoveryLimit(clazz, direction), limit)) {
            return null;
        }
        Map<String, TripleCount> links = getClassPropertyLinks(clazz, direction);
        if (limit == null) {
            boolean recountPartialCounts = request.getFineTuneTripleCounts() != SchemaExtractorRequestDto.FineTuneTripleCountsMode.None;
            for (Map.Entry<String, TripleCount> link : links.entrySet()) {
                boolean countMissing = link.getValue().getTripleCount() == null || (recountPartialCounts && link.getValue().isPartialCount());
                if (checkedProperties.contains(link.getKey()) && countMissing && !discoveryCounts.containsKey(link.getKey())) {
                    return null;
                }
            }
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map.Entry<String, Long> entry : discoveryCounts.entrySet()) {
            String propertyName = entry.getKey();
            if (!checkedProperties.contains(propertyName) && !isNewPropertyName(propertyName, knownPropertyNames, request)) {
                continue;
            }
            TripleCount link = links.get(propertyName);
            if (link != null && link.getTripleCount() != null && (limit != null || (link.getTripleCountBase() == null && !isTrue(link.getTripleCountEstimated())))) {
                continue;
            }
            counts.put(propertyName, entry.getValue());
        }
        return counts;
    }

    // After the property based check: the counts of the property discovery from classes do not add a class to a property whose class set is complete
    private void restrictPropertyDiscoveryCounts(@Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull List<SchemaClass> classes,
                                                 @Nonnull LinkedClassType direction) {
        for (SchemaClass clazz : classes) {
            Map<String, Long> discoveryCounts = getPropertyDiscoveryCounts(clazz, direction);
            if (discoveryCounts == null) {
                continue;
            }
            Map<String, TripleCount> links = getClassPropertyLinks(clazz, direction);
            Iterator<String> propertyNames = discoveryCounts.keySet().iterator();
            while (propertyNames.hasNext()) {
                String propertyName = propertyNames.next();
                SchemaExtractorPropertyNodeInfo property = properties.get(propertyName);
                if (!links.containsKey(propertyName) && property != null && getPropertyQuality(property, direction) == QUALITY_OK) {
                    propertyNames.remove();
                }
            }
        }
    }

    @Nonnull
    private List<SchemaExtractorClassNodeInfo> getPropertyLinkedClasses(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull LinkedClassType direction) {
        return direction == LinkedClassType.SOURCE ? property.getSourceClasses() : property.getTargetClasses();
    }

    private int getPropertyQuality(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull LinkedClassType direction) {
        Integer quality = direction == LinkedClassType.SOURCE ? property.getSourceClassesOK() : property.getTargetClassesOK();
        return quality != null ? quality : 0;
    }

    // the target class quality of a property whose value sample found no non-literal objects is at least 3
    private void setPropertyQuality(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull LinkedClassType direction, int quality) {
        if (direction == LinkedClassType.SOURCE) {
            property.setSourceClassesOK(quality);
        } else {
            property.setTargetClassesOK(isFalse(nonLiteralObjectsExistence(property)) ? Math.max(QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED, quality) : quality);
        }
    }

    private int getClassQuality(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction) {
        Integer quality = direction == LinkedClassType.SOURCE ? clazz.getOutgoingPropertiesOK() : clazz.getIncomingPropertiesOK();
        return quality != null ? quality : 0;
    }

    private void setClassQuality(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction, int quality) {
        if (direction == LinkedClassType.SOURCE) {
            clazz.setOutgoingPropertiesOK(quality);
        } else {
            clazz.setIncomingPropertiesOK(quality);
        }
    }

    // Sets the quality if it has not been set to a higher value before
    private void raiseClassQuality(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction, int quality) {
        if (getClassQuality(clazz, direction) < quality) {
            setClassQuality(clazz, direction, quality);
        }
    }

    private void setClassPropertyLimit(@Nonnull SchemaClass clazz, @Nonnull LinkedClassType direction, @Nullable Long limit) {
        if (direction == LinkedClassType.SOURCE) {
            clazz.setOutgoingLimit(limit);
        } else {
            clazz.setIncomingLimit(limit);
        }
    }

    // Distinct subjects (objects) if known, otherwise the triple count
    @Nullable
    private Long getPropertyInstanceCount(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull LinkedClassType direction) {
        Long distinctCount = direction == LinkedClassType.SOURCE ? property.getDistinctSubjectsCount() : property.getDistinctObjectsCount();
        return distinctCount != null && distinctCount >= 0 ? distinctCount : property.getTripleCount();
    }

    @Nullable
    private Long getClassInstanceCount(@Nonnull SchemaClass clazz) {
        return clazz.getDistinctInstances() != null && clazz.getDistinctInstances() >= 0 ? clazz.getDistinctInstances() : clazz.getInstanceCount();
    }

    private static boolean isSmallEntity(@Nullable Long size) {
        return size != null && size >= 0 && size <= SMALL_ENTITY_SIZE;
    }


    protected boolean determineObjectTripleCountForAllPropertySources(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        boolean found = false;
        for (String classificationProperty : request.getMainClassificationProperties()) {
            SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_URL_VALUES_FOR_SOURCES, FIND_PROPERTY_URL_VALUES_FOR_SOURCES_DISTINCT);
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.URL_LITERAL,
                        property.getPropertyName(), null, queryBuilder);
                continue;
            }
            if (!queryResponse.getResults().isEmpty()) {
                found = true;
            }
            for (QueryResult queryResult : queryResponse.getResults()) {
                String className = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                if (StringUtils.isNotEmpty(className) && isNotExcludedResource(className, request.getExcludedNamespaces())) {
                    SchemaExtractorClassNodeInfo sourceClass = property.getSourceClasses().stream()
                            .filter(c -> className.equals(c.getClassName()) && classificationProperty.equals(c.getClassificationProperty())).findFirst().orElse(null);
                    if (sourceClass != null) {
                        Long objectTripleCountForSource = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                        sourceClass.setObjectTripleCount(objectTripleCountForSource);
                    }
                }
            }
        }
        return found;
    }

    protected boolean determineDataTripleCountForAllPropertySources(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        boolean found = false;
        for (String classificationProperty : request.getMainClassificationProperties()) {
            SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES, FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES_DISTINCT);
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.URL_LITERAL,
                        property.getPropertyName(), null, queryBuilder);
                continue;
            }
            if (!queryResponse.getResults().isEmpty()) {
                found = true;
            }
            for (QueryResult queryResult : queryResponse.getResults()) {
                String className = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                if (StringUtils.isNotEmpty(className) && isNotExcludedResource(className, request.getExcludedNamespaces())) {
                    SchemaExtractorClassNodeInfo sourceClass = property.getSourceClasses().stream()
                            .filter(c -> className.equals(c.getClassName()) && classificationProperty.equals(c.getClassificationProperty())).findFirst().orElse(null);
                    if (sourceClass != null) {
                        Long dataTripleCountForSource = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                        sourceClass.setDataTripleCount(dataTripleCountForSource);
                    }
                }
            }
        }
        return found;
    }

    protected void determinePropertySourceValueTripleCounts(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertySourceValueTripleCounts [" + property.getPropertyName() + "]");

        for (SchemaExtractorClassNodeInfo sourceClass : property.getSourceClasses()) {
            sourceClass.setLiteralObjectsKnown(false);
        }

        // get count of URL and literal values for the specific property and for all source classes
        determineObjectTripleCountForAllPropertySources(schema, property, request, totalCountOfProperties);
        determineDataTripleCountForAllPropertySources(schema, property, request, totalCountOfProperties);

        // get the missing counts (also for source classes missing from a successful grouped answer) and the value sample for the specific property and specific source
        for (SchemaExtractorClassNodeInfo sourceClass : property.getSourceClasses()) {
            boolean readObjects = nonNegativeCount(sourceClass.getObjectTripleCount()) == null;
            boolean readLiterals = nonNegativeCount(sourceClass.getDataTripleCount()) == null;
            if (readObjects || readLiterals) {
                determinePropertyValueCounts(schema, property, sourceClass, request, readObjects, readLiterals);
                determinePropertyObjectTripleRatio(schema, property, sourceClass, request);
            }
        }
    }

    protected void determinePropertySourceTargetPairs(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertySourceTargetPairs [" + property.getPropertyName() + "]");

        for (String classificationPropertySource : request.getMainClassificationProperties()) {
            for (String classificationPropertyTarget : request.getMainClassificationProperties()) {
                SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_SOURCE_TARGET_PAIRS, FIND_PROPERTY_SOURCE_TARGET_PAIRS_DISTINCT);
                SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, classificationPropertySource)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, classificationPropertyTarget)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                for (QueryResult queryResult : queryResponse.getResults()) {
                    String sourceClass = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE);
                    String targetClass = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS_TARGET);
                    String tripleCountStr = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                    if (StringUtils.isNotEmpty(sourceClass) && StringUtils.isNotEmpty(targetClass)
                            && isNotExcludedResource(sourceClass, request.getExcludedNamespaces()) && isNotExcludedResource(targetClass, request.getExcludedNamespaces())) {
                        SchemaClass sourceSchemaClass = findClass(schema.getClasses(), sourceClass);
                        SchemaClass targetSchemaClass = findClass(schema.getClasses(), targetClass);
                        if (sourceSchemaClass != null && isNotFalse(sourceSchemaClass.getPropertiesInSchema())
                                && targetSchemaClass != null && isNotFalse(targetSchemaClass.getPropertiesInSchema())) {
                            property.getSourceAndTargetPairs().add(new SchemaExtractorSourceTargetInfo(
                                    sourceClass, targetClass, SchemaUtil.getLongValueFromString(tripleCountStr), classificationPropertySource, classificationPropertyTarget));
                        }
                    }
                }
                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.STRUCT_PAIRS,
                            property.getPropertyName(), null, queryBuilder);
                }
            }
        }

        // endpoint was not able to return class pairs with direct query, so trying to find target classes for each source
        if (property.getSourceAndTargetPairs().isEmpty()) {
            log.info(request.getCorrelationId() + " - determinePropertySourceTargetPairsForEachSource [" + property.getPropertyName() + "]");

            property.getSourceClasses().forEach(sourceClass -> {
                for (String classificationPropertyTarget : request.getMainClassificationProperties()) {
                    SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_SOURCE, FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_SOURCE_DISTINCT);
                    SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, sourceClass.getClassificationProperty())
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, classificationPropertyTarget)
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                    QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                    if (!queryResponse.hasErrors()) {
                        for (QueryResult queryResult : queryResponse.getResults()) {
                            String targetClass = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS_TARGET);
                            String tripleCountStr = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                            if (StringUtils.isNotEmpty(targetClass) && isNotExcludedResource(targetClass, request.getExcludedNamespaces())) {
                                SchemaClass targetSchemaClass = findClass(schema.getClasses(), targetClass);
                                if (targetSchemaClass != null && isNotFalse(targetSchemaClass.getPropertiesInSchema())) {
                                    property.getSourceAndTargetPairs().add(new SchemaExtractorSourceTargetInfo(
                                            sourceClass.getClassName(), targetClass, SchemaUtil.getLongValueFromString(tripleCountStr), sourceClass.getClassificationProperty(), classificationPropertyTarget));
                                }
                            }
                        }
                    } else {
                        // endpoint was not able to return class pairs with direct query, so trying to match each source and target class combination
                        addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.STRUCT_PAIRS,
                                property.getPropertyName(), null, queryBuilder);
                        log.info(request.getCorrelationId() + " - determinePropertySourceTargetPairsForEachSourceAndTargetCombination [" + property.getPropertyName() + "]");
                        property.getTargetClasses().forEach(targetClass -> {
                            SchemaExtractorQueries pairQuery = selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_CLASSES, FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_CLASSES_DISTINCT);
                            SparqlQueryBuilder pairQueryBuilder = new SparqlQueryBuilder(request.getQueries().get(pairQuery.name()), pairQuery)
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, sourceClass.getClassificationProperty())
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, targetClass.getClassificationProperty())
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                            QueryResponse pairQueryResponse = sparqlEndpointProcessor.read(request, pairQueryBuilder);
                            if (!pairQueryResponse.getResults().isEmpty() && pairQueryResponse.getResults().get(0) != null) {
                                Long tripleCountForPair = SchemaUtil.getLongValueFromString(pairQueryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                                if (tripleCountForPair > 0) {
                                    property.getSourceAndTargetPairs().add(new SchemaExtractorSourceTargetInfo(
                                            sourceClass.getClassName(), targetClass.getClassName(), tripleCountForPair, sourceClass.getClassificationProperty(), targetClass.getClassificationProperty()));
                                }
                            } else if (pairQueryResponse.hasErrors()) {
                                // check if there is at least a relation between the given source and target
                                SchemaExtractorQueries checkQuery = selectQuery(request.getExactCountCalculations(), CHECK_PROPERTY_SOURCE_TARGET_PAIR, CHECK_PROPERTY_SOURCE_TARGET_PAIR);
                                SparqlQueryBuilder checkQueryBuilder = new SparqlQueryBuilder(request.getQueries().get(checkQuery.name()), checkQuery)
                                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, sourceClass.getClassificationProperty())
                                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, targetClass.getClassificationProperty())
                                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                                QueryResponse checkQueryResponse = sparqlEndpointProcessor.read(request, checkQueryBuilder);
                                // if the relation is found then create source-target pair but without the triple count
                                if (!checkQueryResponse.getResults().isEmpty() && checkQueryResponse.getResults().get(0) != null) {
                                    // the pair exists, only its count is missing: reported for the failed count query, with both classes
                                    addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.COUNT,
                                            property.getPropertyName(), sourceClass.getClassName(), pairQueryBuilder,
                                            "Count information not available for property source and target pair")
                                            .setRelatedEntity2(targetClass.getClassName());
                                    property.getSourceAndTargetPairs().add(new SchemaExtractorSourceTargetInfo(
                                            sourceClass.getClassName(), targetClass.getClassName(), null, sourceClass.getClassificationProperty(), targetClass.getClassificationProperty()));
                                } else if (checkQueryResponse.hasErrors()) {
                                    // the existence check failed too: the pair is assumed, reported for the check with both classes
                                    addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT_PAIRS,
                                            property.getPropertyName(), sourceClass.getClassName(), checkQueryBuilder,
                                            "Property source and target pair can not be checked. Source and target pair possibility is assumed for property.")
                                            .setRelatedEntity2(targetClass.getClassName());
                                    SchemaExtractorSourceTargetInfo assumedPair = new SchemaExtractorSourceTargetInfo(
                                            sourceClass.getClassName(), targetClass.getClassName(), null, sourceClass.getClassificationProperty(), targetClass.getClassificationProperty());
                                    assumedPair.setIsAssumed(true);
                                    property.getSourceAndTargetPairs().add(assumedPair);
                                }
                            }
                        });
                    }
                }
            });
        }
    }

    protected void validateBlankNodesForClasses(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - validateBlankNodesForClasses ");

        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(VALIDATE_BLANK_NODES_FOR_CLASS.name()), VALIDATE_BLANK_NODES_FOR_CLASS);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors()) {
            schema.setHasBlankNodeSubjects(!queryResponse.getResults().isEmpty());
        }
    }

    protected void validateBlankNodesForProperties(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - validateBlankNodesForProperties ");

        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(VALIDATE_BLANK_NODES_FOR_PROPERTY.name()), VALIDATE_BLANK_NODES_FOR_PROPERTY);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors()) {
            schema.setHasBlankNodeObjects(!queryResponse.getResults().isEmpty());
        }
    }

    protected void determineBlankValuesForClasses(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determineBlankValuesForClasses ");

        // read blank values for all classes
        List<String> classificationPropertiesWithError = new ArrayList<>();
        for (String classificationProperty : request.getAllClassificationProperties()) {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_BLANK_INSTANCES_FOR_CLASSES.name()), COUNT_BLANK_INSTANCES_FOR_CLASSES)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.BLANKS,
                        null, null, queryBuilder);
                classificationPropertiesWithError.add(classificationProperty);
            } else {
                schema.getClasses().stream()
                        .filter(clazz -> classificationProperty.equals(clazz.getClassificationProperty()) && clazz.getBlankNodeCount() == null)
                        .forEach(clazz -> clazz.setBlankNodeCount(0L));
                for (QueryResult queryResult : queryResponse.getResults()) {
                    String className = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                    if (className == null) {
                        continue;
                    }
                    SchemaClass clazz = findClass(schema.getClasses(), className);
                    if (clazz == null) {
                        continue;
                    }
                    String instancesCountStr = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                    if (StringUtils.isNotEmpty(instancesCountStr)) {
                        Long instanceCount = SchemaUtil.getLongValueFromString(instancesCountStr);
                        clazz.setBlankNodeCount(instanceCount);
                    }
                }

            }
        }
        // if statistics query returns error then read blank nodes count separately for each class
        if (!classificationPropertiesWithError.isEmpty()) {
            for (SchemaClass clazz : schema.getClasses()) {
                if (!classificationPropertiesWithError.contains(clazz.getClassificationProperty())) {
                    continue;
                }
                log.info(request.getCorrelationId() + " - determineBlankValuesForClass [" + clazz.getFullName() + "]");
                SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_BLANK_INSTANCES_FOR_CLASS.name()), COUNT_BLANK_INSTANCES_FOR_CLASS)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_FULL, clazz.getFullName(), clazz.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty());
                QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (!queryResponse.hasErrors()) {
                    if (!queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
                        long blankNodeCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                        clazz.setBlankNodeCount(blankNodeCount);
                    } else {
                        clazz.setBlankNodeCount(0L);
                    }
                } else {
                    addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.BLANKS,
                            clazz.getFullName(), null, queryBuilder);
                }
            }
        }
    }

    protected Map<String, Long> determineBlankNodeSubjectsForAllProperties(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request,
                                                                           @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        log.info(request.getCorrelationId() + " - determineBlankNodeSubjectsForAllProperties ");

        Map<String, Long> blankNodeMap = new HashMap<>();
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_SOURCE_BLANK_VALUES_FOR_PROPERTIES.name()), COUNT_SOURCE_BLANK_VALUES_FOR_PROPERTIES);
        if (!request.getIncludedProperties().isEmpty()) {
            if (!properties.keySet().isEmpty()) {
                queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, buildValuesClause(properties.keySet(), SPARQL_QUERY_BINDING_NAME_PROPERTY));
            }
        } else {
            queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, StringUtils.EMPTY);
        }
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors()) {
            properties.keySet().forEach(propertyName -> blankNodeMap.put(propertyName, 0L));
            for (QueryResult queryResult : queryResponse.getResults()) {
                String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
                String instanceCount = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                if (StringUtils.isNotEmpty(instanceCount)) {
                    blankNodeMap.put(propertyName, SchemaUtil.getLongValueFromString(instanceCount));
                }
            }
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.BLANKS,
                    null, null, queryBuilder);
        }
        return blankNodeMap;
    }

    protected Map<String, Long> determineBlankNodeObjectsForAllProperties(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request,
                                                                          @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        log.info(request.getCorrelationId() + " - determineBlankNodeObjectsForAllProperties ");

        Map<String, Long> blankNodeMap = new HashMap<>();
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_TARGET_BLANK_VALUES_FOR_PROPERTIES.name()), COUNT_TARGET_BLANK_VALUES_FOR_PROPERTIES);
        if (!request.getIncludedProperties().isEmpty()) {
            if (!properties.keySet().isEmpty()) {
                queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, buildValuesClause(properties.keySet(), SPARQL_QUERY_BINDING_NAME_PROPERTY));
            }
        } else {
            queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, StringUtils.EMPTY);
        }
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors()) {
            properties.keySet().forEach(propertyName -> blankNodeMap.put(propertyName, 0L));
            for (QueryResult queryResult : queryResponse.getResults()) {
                String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
                String instanceCount = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                if (StringUtils.isNotEmpty(instanceCount)) {
                    blankNodeMap.put(propertyName, SchemaUtil.getLongValueFromString(instanceCount));
                }
            }
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.BLANKS,
                    null, null, queryBuilder);
        }
        return blankNodeMap;
    }

    protected void determinePropertyBlankNodeSubjects(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determinePropertyBlankNodeSubjects [" + property.getPropertyName() + "]");

        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_SOURCE_BLANK_VALUES_FOR_PROPERTY.name()), COUNT_SOURCE_BLANK_VALUES_FOR_PROPERTY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors()) {
            if (!queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
                long blankNodeCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                property.setBlankNodeSubjects(blankNodeCount);
            } else {
                property.setBlankNodeSubjects(0L);
            }
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.BLANKS,
                    property.getPropertyName(), null, queryBuilder);
        }
    }

    protected void determinePropertyBlankNodeObjects(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determinePropertyBlankNodeObjects [" + property.getPropertyName() + "]");

        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_TARGET_BLANK_VALUES_FOR_PROPERTY.name()), COUNT_TARGET_BLANK_VALUES_FOR_PROPERTY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors()) {
            if (!queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
                long blankNodeCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                property.setBlankNodeObjects(blankNodeCount);
            } else {
                property.setBlankNodeObjects(0L);
            }
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.BLANKS,
                    property.getPropertyName(), null, queryBuilder);
        }
    }

    protected Map<String, Long> determineDistinctSubjectsForAllProperties(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determineDistinctSubjectsForAllProperties ");

        Map<String, Long> subjectsMap = new HashMap<>();
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_DISTINCT_SUBJECTS_FOR_PROPERTIES.name()), COUNT_DISTINCT_SUBJECTS_FOR_PROPERTIES);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
            for (QueryResult queryResult : queryResponse.getResults()) {
                String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
                String distinctSubjectsCount = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                if (StringUtils.isNotEmpty(distinctSubjectsCount)) {
                    subjectsMap.put(propertyName, SchemaUtil.getLongValueFromString(distinctSubjectsCount));
                }
            }
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                    null, null, queryBuilder);
        }
        return subjectsMap;
    }

    protected Map<String, Long> determineDistinctObjectsForAllProperties(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determineDistinctObjectsForAllProperties ");

        Map<String, Long> objectsMap = new HashMap<>();
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_DISTINCT_OBJECTS_FOR_PROPERTIES.name()), COUNT_DISTINCT_OBJECTS_FOR_PROPERTIES);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
            for (QueryResult queryResult : queryResponse.getResults()) {
                String propertyName = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_PROPERTY);
                String distinctObjectsCount = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                if (StringUtils.isNotEmpty(distinctObjectsCount)) {
                    objectsMap.put(propertyName, SchemaUtil.getLongValueFromString(distinctObjectsCount));
                }
            }
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                    null, null, queryBuilder);
        }
        return objectsMap;
    }

    protected void determineDistinctPropertySubjects(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determineDistinctPropertySubjects [" + property.getPropertyName() + "]");

        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY.name()), COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
            long distinctSubjectsCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
            property.setDistinctSubjectsCount(distinctSubjectsCount);
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                    property.getPropertyName(), null, queryBuilder);
        }
    }

    protected void determineDistinctPropertyObjects(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determineDistinctPropertyObjects [" + property.getPropertyName() + "]");

        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_DISTINCT_OBJECTS_FOR_PROPERTY.name()), COUNT_DISTINCT_OBJECTS_FOR_PROPERTY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
            long distinctObjectsCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
            property.setDistinctObjectsCount(distinctObjectsCount);
        } else if (queryResponse.hasErrors()) {
            addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                    property.getPropertyName(), null, queryBuilder);
        }
    }

    protected boolean determineDistinctPropertySubjectsForAllSources(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determineDistinctPropertySubjectsForAllSources [" + property.getPropertyName() + "]");

        boolean found = false;
        for (String classificationProperty : request.getMainClassificationProperties()) {
            SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY_SOURCES, COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY_SOURCES);
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                        property.getPropertyName(), null, queryBuilder);
                continue;
            }
            if (!queryResponse.getResults().isEmpty()) {
                found = true;
            }
            for (QueryResult queryResult : queryResponse.getResults()) {
                String className = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                if (StringUtils.isNotEmpty(className) && isNotExcludedResource(className, request.getExcludedNamespaces())) {
                    SchemaExtractorClassNodeInfo sourceClass = property.getSourceClasses().stream()
                            .filter(c -> className.equals(c.getClassName())).findFirst().orElse(null);
                    if (sourceClass != null) {
                        String distinctSubjectsCount = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                        if (StringUtils.isNotEmpty(distinctSubjectsCount)) {
                            sourceClass.setDistinctSubjectsCount(SchemaUtil.getLongValueFromString(distinctSubjectsCount));
                        }
                    }
                }
            }
        }
        return found;
    }

    protected void determineDistinctPropertySubjectsOnSourceClassLevel(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {

        // get distinct subjects for the specific property and for all source classes
        boolean found = determineDistinctPropertySubjectsForAllSources(schema, property, request);
        if (found) return;

        log.info(request.getCorrelationId() + " - determineDistinctPropertySubjectsOnSourceClassLevel [" + property.getPropertyName() + "]");

        property.getSourceClasses().forEach(sourceClass -> {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY_SOURCE.name()), COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY_SOURCE)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, sourceClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
                long distinctSubjectsCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                sourceClass.setDistinctSubjectsCount(distinctSubjectsCount);
            } else if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                        property.getPropertyName(), null, queryBuilder);
            }
        });
    }

    protected boolean determineDistinctPropertyObjectsForAllSources(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {
        log.info(request.getCorrelationId() + " - determineDistinctPropertyObjectsForAllSources [" + property.getPropertyName() + "]");

        boolean found = false;
        for (String classificationProperty : request.getMainClassificationProperties()) {
            SchemaExtractorQueries query = selectQuery(request.getExactCountCalculations(), COUNT_DISTINCT_OBJECTS_FOR_PROPERTY_TARGETS, COUNT_DISTINCT_OBJECTS_FOR_PROPERTY_TARGETS);
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, INFO, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                        property.getPropertyName(), null, queryBuilder);
                continue;
            }
            if (!queryResponse.getResults().isEmpty()) {
                found = true;
            }
            for (QueryResult queryResult : queryResponse.getResults()) {
                String className = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS);
                if (StringUtils.isNotEmpty(className) && isNotExcludedResource(className, request.getExcludedNamespaces())) {
                    SchemaExtractorClassNodeInfo targetClass = property.getTargetClasses().stream()
                            .filter(c -> className.equals(c.getClassName())).findFirst().orElse(null);
                    if (targetClass != null) {
                        String distinctObjectsount = queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT);
                        if (StringUtils.isNotEmpty(distinctObjectsount)) {
                            targetClass.setDistinctObjectsCount(SchemaUtil.getLongValueFromString(distinctObjectsount));
                        }
                    }
                }
            }
        }
        return found;
    }

    protected void determineDistinctPropertyObjectsOnTargetClassLevel(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request) {

        // get distinct objects for the specific property and for all target classes
        boolean found = determineDistinctPropertyObjectsForAllSources(schema, property, request);
        if (found) return;

        log.info(request.getCorrelationId() + " - determineDistinctPropertyObjectsOnTargetClassLevel [" + property.getPropertyName() + "]");

        property.getTargetClasses().forEach(targetClass -> {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(COUNT_DISTINCT_OBJECTS_FOR_PROPERTY_TARGET.name()), COUNT_DISTINCT_OBJECTS_FOR_PROPERTY_TARGET)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, targetClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty() && queryResponse.getResults().get(0) != null) {
                long distinctObjectsCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                targetClass.setDistinctObjectsCount(distinctObjectsCount);
            } else if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.DISTINCT,
                        property.getPropertyName(), null, queryBuilder);
            }
        });
    }

    // With estimateClosedSourceTarget, the failed closed source / target checks of one property (or property in a class context) give the asserted size -1
    // (the closed source / target may be inferred), if no check found a counterexample and every failed query ran longer than ESTIMATE_FAILURE_SECONDS;
    // their messages get the estimate text then. The closed mark itself stays false, so that the class context checks are still done.
    @Nullable
    private Integer finalizeClosedSourceTargetEstimate(@Nonnull List<SchemaExtractorMessage> failures, boolean canEstimate, boolean source) {
        if (!canEstimate || failures.isEmpty()) {
            return null;
        }
        String text = "The closed " + (source ? "source" : "target") + " assertion may be inferred based on the query failure";
        failures.forEach(message -> message.setMessage(text));
        return -1;
    }

    // A failed check or any found subject (also a blank node) means the domain is not closed.
    protected void determinePropertyClosedSources(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyClosedSources [" + property.getPropertyName() + "]");

        property.setClosedSourceAssertedSize(null);
        // check if there is any triple with a subject without bound class - property level
        if (property.getSourceClasses().isEmpty()) {
            property.setIsClosedSource((property.getTripleCount() != null && property.getTripleCount() > 0) ? Boolean.FALSE : null);
        } else {
            property.setIsClosedSource(Boolean.TRUE);
            boolean canEstimate = request.getEstimateClosedSourceTarget();
            List<SchemaExtractorMessage> failures = new ArrayList<>();
            for (String classificationProperty : request.getMainClassificationProperties()) {
                SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_CLOSED_SOURCE_FOR_PROPERTY.name()), FIND_CLOSED_SOURCE_FOR_PROPERTY)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    property.setIsClosedSource(Boolean.FALSE);
                    failures.add(addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.CLOSED_SOURCE_TARGET,
                            property.getPropertyName(), null, queryBuilder));
                    canEstimate = canEstimate && failedAfterLongAttempts(queryResponse);
                } else if (!queryResponse.getResults().isEmpty()) {
                    property.setIsClosedSource(Boolean.FALSE);
                    canEstimate = false;
                    break;
                }
            }
            property.setClosedSourceAssertedSize(finalizeClosedSourceTargetEstimate(failures, canEstimate, true));
        }
    }

    // A failed check or any found object (also a blank node) means the range is not closed.
    protected void determinePropertyClosedTargets(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyClosedTargets [" + property.getPropertyName() + "]");

        property.setClosedTargetAssertedSize(null);
        // check if there is any triple with a non-literal object without bound class
        if (property.getTargetClasses().isEmpty()) {
            property.setIsClosedTarget(isTrue(nonLiteralObjectsExistence(property)) ? Boolean.FALSE : null);
        } else {
            property.setIsClosedTarget(Boolean.TRUE);
            boolean canEstimate = request.getEstimateClosedSourceTarget();
            List<SchemaExtractorMessage> failures = new ArrayList<>();
            for (String classificationProperty : request.getMainClassificationProperties()) {
                SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_CLOSED_TARGET_FOR_PROPERTY.name()), FIND_CLOSED_TARGET_FOR_PROPERTY)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, classificationProperty)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    property.setIsClosedTarget(Boolean.FALSE);
                    failures.add(addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.CLOSED_SOURCE_TARGET,
                            property.getPropertyName(), null, queryBuilder));
                    canEstimate = canEstimate && failedAfterLongAttempts(queryResponse);
                } else if (!queryResponse.getResults().isEmpty()) {
                    property.setIsClosedTarget(Boolean.FALSE);
                    canEstimate = false;
                    break;
                }
            }
            property.setClosedTargetAssertedSize(finalizeClosedSourceTargetEstimate(failures, canEstimate, false));
        }
    }

    protected void determinePropertyClosedTargetsOnSourceClassLevel(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyClosedTargetsOnSourceClassLevel [" + property.getPropertyName() + "]");

        // check if there is any triple with a non-literal object without bound class - property source class level
        if (isTrue(property.getIsClosedTarget())) {
            property.getSourceClasses().forEach(sourceClass -> {
                sourceClass.setIsClosedTarget(Boolean.TRUE);
                sourceClass.setClosedTargetAssertedSize(null);
            });
        } else if (isTrue(request.getCalculateSourceAndTargetPairs())) {
            property.getSourceClasses().forEach(sourceClass -> {
                sourceClass.setIsClosedTarget(Boolean.TRUE);
                sourceClass.setClosedTargetAssertedSize(null);
                boolean canEstimate = request.getEstimateClosedSourceTarget();
                List<SchemaExtractorMessage> failures = new ArrayList<>();
                for (String classificationProperty : request.getMainClassificationProperties()) {
                    SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_CLOSED_TARGET_FOR_PROPERTY_AND_CLASS.name()), FIND_CLOSED_TARGET_FOR_PROPERTY_AND_CLASS)
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, sourceClass.getClassificationProperty())
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, classificationProperty)
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                    QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                    if (queryResponse.hasErrors()) {
                        sourceClass.setIsClosedTarget(Boolean.FALSE);
                        failures.add(addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.CLOSED_SOURCE_TARGET,
                                property.getPropertyName(), sourceClass.getClassName(), queryBuilder));
                        canEstimate = canEstimate && failedAfterLongAttempts(queryResponse);
                    } else if (!queryResponse.getResults().isEmpty()) {
                        sourceClass.setIsClosedTarget(Boolean.FALSE);
                        canEstimate = false;
                        break;
                    }
                }
                sourceClass.setClosedTargetAssertedSize(finalizeClosedSourceTargetEstimate(failures, canEstimate, false));
            });
        }
    }

    protected void determinePropertyClosedSourcesOnTargetClassLevel(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyClosedSourcesOnTargetClassLevel [" + property.getPropertyName() + "]");

        // check if there is any triple with a subject without bound class - property target class level
        if (isTrue(property.getIsClosedSource())) {
            property.getTargetClasses().forEach(targetClass -> {
                targetClass.setIsClosedSource(Boolean.TRUE);
                targetClass.setClosedSourceAssertedSize(null);
            });
        } else if (isTrue(request.getCalculateSourceAndTargetPairs())) {
            property.getTargetClasses().forEach(targetClass -> {
                targetClass.setIsClosedSource(Boolean.TRUE);
                targetClass.setClosedSourceAssertedSize(null);
                boolean canEstimate = request.getEstimateClosedSourceTarget();
                List<SchemaExtractorMessage> failures = new ArrayList<>();
                for (String classificationProperty : request.getMainClassificationProperties()) {
                    SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_CLOSED_SOURCE_FOR_PROPERTY_AND_CLASS.name()), FIND_CLOSED_SOURCE_FOR_PROPERTY_AND_CLASS)
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, targetClass.getClassificationProperty())
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, classificationProperty)
                            .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
                    QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                    if (queryResponse.hasErrors()) {
                        targetClass.setIsClosedSource(Boolean.FALSE);
                        failures.add(addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.CLOSED_SOURCE_TARGET,
                                property.getPropertyName(), targetClass.getClassName(), queryBuilder));
                        canEstimate = canEstimate && failedAfterLongAttempts(queryResponse);
                    } else if (!queryResponse.getResults().isEmpty()) {
                        targetClass.setIsClosedSource(Boolean.FALSE);
                        canEstimate = false;
                        break;
                    }
                }
                targetClass.setClosedSourceAssertedSize(finalizeClosedSourceTargetEstimate(failures, canEstimate, true));
            });
        }
    }

    protected void determinePropertyDataTypes(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyDataTypes [" + property.getPropertyName() + "]");
        determineDataTypes(schema, property, null, request, nonNegativeCount(property.getTripleCount()));
    }

    protected void determinePropertySourceDataTypes(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertySourceDataTypes [" + property.getPropertyName() + "]");
        for (SchemaExtractorClassNodeInfo sourceClass : property.getSourceClasses()) {
            determineDataTypes(schema, property, sourceClass, request, sourceDataTypeLimitCap(schema, property, sourceClass));
        }
    }

    // The largest limit worth asking for the data types of a property in a source class: the source triple count extrapolated to the whole property
    // (property triple count x source triple count / source count base, at most the property triple count) when the source count is limit based (and not estimated);
    // otherwise the smaller of the property triple count and the class instance count (the known one, if only one is known)
    @Nullable
    private Long sourceDataTypeLimitCap(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorClassNodeInfo sourceClass) {
        Long propertyTotal = nonNegativeCount(property.getTripleCount());
        Long sourceCount = nonNegativeCount(sourceClass.getTripleCount());
        Long base = sourceClass.getTripleCountBase();
        if (propertyTotal != null && sourceCount != null && base != null && base > 0 && !isTrue(sourceClass.getTripleCountEstimated())) {
            BigDecimal total = BigDecimal.valueOf(propertyTotal);
            return total.multiply(BigDecimal.valueOf(sourceCount)).divideToIntegralValue(BigDecimal.valueOf(base)).min(total).longValueExact();
        }
        Long classSize = null;
        for (SchemaClass clazz : schema.getClasses()) {
            if (Objects.equals(clazz.getFullName(), sourceClass.getClassName()) && Objects.equals(clazz.getClassificationProperty(), sourceClass.getClassificationProperty())) {
                classSize = nonNegativeCount(clazz.getInstanceCount());
                if (classSize != null) {
                    break;
                }
            }
        }
        if (propertyTotal == null) {
            return classSize;
        }
        return classSize == null ? propertyTotal : Long.valueOf(Math.min(propertyTotal, classSize));
    }

    // Data types of the property objects (sourceClass null) or of the property objects in a source class. A failed data type query is repeated with
    // the sample limits below the limit asked (and not above limitCap), until one succeeds: then a NOTE names the smallest failed query and the data
    // types are counted with the successful limit; if none succeeds, a MESSAGE names the smallest failed query. The language tag query uses the
    // limit of the successful data type query, without a fallback.
    private void determineDataTypes(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                    @Nonnull SchemaExtractorRequestDto request, @Nullable Long limitCap) {
        Long limit = request.getSampleLimitForDataTypeCalculation();
        Long literalCount = nonNegativeCount(property.getDataTripleCount());
        if (limit == null || limit <= 0 || (literalCount != null && literalCount <= limit) || (limitCap != null && limit > limitCap)) {
            limit = null;
        }

        String relatedEntity = sourceClass == null ? null : sourceClass.getClassName();
        SparqlQueryBuilder queryBuilder = dataTypeQuery(request, property, sourceClass, limit);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors()) {
            for (Long fallbackLimit : sampleLimits) {
                if ((limitCap != null && fallbackLimit > limitCap) || (limit != null && fallbackLimit >= limit)) {
                    continue;
                }
                SparqlQueryBuilder fallbackQueryBuilder = dataTypeQuery(request, property, sourceClass, fallbackLimit);
                queryResponse = sparqlEndpointProcessor.read(request, fallbackQueryBuilder);
                if (!queryResponse.hasErrors()) {
                    limit = fallbackLimit;
                    break;
                }
                queryBuilder = fallbackQueryBuilder;
            }
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.DATATYPE,
                        property.getPropertyName(), relatedEntity, queryBuilder, "Data types for property objects not found");
                return;
            }
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.DATATYPE,
                    property.getPropertyName(), relatedEntity, queryBuilder);
        }

        List<SchemaExtractorDataTypeInfo> dataTypes = sourceClass == null ? property.getDataTypes() : sourceClass.getDataTypes();
        boolean hasEmptyDataType = false;
        for (QueryResult queryResult : queryResponse.getResults()) {
            String resultDataType = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_DATA_TYPE);
            if (StringUtils.isNotEmpty(resultDataType)) {
                Long tripleCount = SchemaUtil.getLongValueFromString(queryResult.getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                dataTypes.add(new SchemaExtractorDataTypeInfo(SchemaUtil.parseDataType(resultDataType), tripleCount, limit));
            } else {
                hasEmptyDataType = true;
            }
        }

        // find language tag
        if (hasEmptyDataType) {
            queryBuilder = languageTagQuery(request, property, sourceClass, limit);
            queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.DATATYPE,
                        property.getPropertyName(), relatedEntity, queryBuilder);
            } else if (!queryResponse.getResults().isEmpty()) {
                Long tripleCount = SchemaUtil.getLongValueFromString(queryResponse.getResults().get(0).getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                if (tripleCount > 0L) {
                    dataTypes.add(new SchemaExtractorDataTypeInfo(DATA_TYPE_RDF_LANG_STRING, tripleCount, limit));
                }
            }
        }
    }

    @Nonnull
    private SparqlQueryBuilder dataTypeQuery(@Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                             @Nullable SchemaExtractorClassNodeInfo sourceClass, @Nullable Long limit) {
        if (limit == null) {
            return propertyValueQuery(request, property, sourceClass,
                    sourceClass == null ? FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT : FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE,
                    sourceClass == null ? FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_DISTINCT : FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_DISTINCT);
        }
        return propertyValueQuery(request, property, sourceClass,
                sourceClass == null ? FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_WITH_LIMITS : FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_WITH_LIMITS,
                sourceClass == null ? FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_WITH_LIMITS_DISTINCT : FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_WITH_LIMITS_DISTINCT)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
    }

    @Nonnull
    private SparqlQueryBuilder languageTagQuery(@Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                @Nullable SchemaExtractorClassNodeInfo sourceClass, @Nullable Long limit) {
        if (limit == null) {
            return propertyValueQuery(request, property, sourceClass,
                    sourceClass == null ? FIND_PROPERTY_DATA_TYPE_LANG_STRING : FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE,
                    sourceClass == null ? FIND_PROPERTY_DATA_TYPE_LANG_STRING_DISTINCT : FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE_DISTINCT);
        }
        return propertyValueQuery(request, property, sourceClass,
                sourceClass == null ? FIND_PROPERTY_DATA_TYPE_LANG_STRING_WITH_LIMITS : FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE_WITH_LIMITS,
                sourceClass == null ? FIND_PROPERTY_DATA_TYPE_LANG_STRING_WITH_LIMITS_DISTINCT : FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE_WITH_LIMITS_DISTINCT)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
    }

    // Property-property relations: for each relation type, the related properties of every reference property are discovered first
    // (discoverPropertyRelation, with "N of M" in the console), then the remaining pairs are resolved and the quality marks
    // are set (checkPropertyRelationPairs). The common subject / common object pairs are resolved once for both properties.
    protected void determinePropertyPropertyRelations(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                      @Nonnull SchemaExtractorRequestDto request) {
        for (SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType : List.of(SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing,
                SchemaExtractorPropertyRelatedPropertyInfo.LinkType.incoming, SchemaExtractorPropertyRelatedPropertyInfo.LinkType.follower)) {
            int total = properties.size();
            int position = 0;
            for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
                discoverPropertyRelation(schema, properties, request, property, linkType, false, ++position + " of " + total);
            }
            checkPropertyRelationPairs(schema, properties, request, linkType);
        }
    }

    // Property list expansion: the related properties of every property are discovered for the three relation types; a related property not in the list
    // is added to the list, initialized and then discovered too (until no new property is found). The pairs are resolved later, for the whole list
    // (completePropertyPropertyRelations). The added properties are also put into additions
    private void discoverPropertyPropertyRelations(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                   @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> additions,
                                                   @Nullable Map<String, Long> subjectsMap, @Nullable Map<String, Long> objectsMap,
                                                   @Nullable Map<String, Long> blankNodeSubjects, @Nullable Map<String, Long> blankNodeObjects,
                                                   @Nonnull SchemaExtractorRequestDto request) {
        Deque<SchemaExtractorPropertyNodeInfo> pendingProperties = new ArrayDeque<>(properties.values());
        // in rounds: the properties found in a round are discovered in the next round ("extra", then "extra(2)", ...)
        for (int round = 0; !pendingProperties.isEmpty(); round++) {
            int total = pendingProperties.size();
            String prefix = switch (round) {
                case 0 -> "";
                case 1 -> "extra ";
                default -> "extra(" + round + ") ";
            };
            for (int position = 1; position <= total; position++) {
                SchemaExtractorPropertyNodeInfo property = pendingProperties.removeFirst();
                String progress = prefix + position + " of " + total;
                for (SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType : List.of(SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing,
                        SchemaExtractorPropertyRelatedPropertyInfo.LinkType.incoming, SchemaExtractorPropertyRelatedPropertyInfo.LinkType.follower)) {
                    discoverPropertyRelation(schema, properties, request, property, linkType, true, progress);
                    for (SchemaExtractorPropertyRelatedPropertyInfo link : getPropertyRelationLinks(property, linkType)) {
                        String propertyName = link.getPropertyName();
                        if (properties.containsKey(propertyName)) {
                            continue;
                        }
                        addProperty(propertyName, null, properties, request);
                        SchemaExtractorPropertyNodeInfo addedProperty = properties.get(propertyName);
                        additions.put(propertyName, addedProperty);
                        initializeDiscoveredProperty(schema, addedProperty, properties, subjectsMap, objectsMap, blankNodeSubjects, blankNodeObjects, request);
                        pendingProperties.addLast(addedProperty);
                    }
                }
            }
        }
    }

    // Property list expansion: the pairs of the three relation types are resolved after the discovery and the second class-to-property pass
    private void completePropertyPropertyRelations(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                   @Nonnull SchemaExtractorRequestDto request) {
        for (SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType : List.of(SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing,
                SchemaExtractorPropertyRelatedPropertyInfo.LinkType.incoming, SchemaExtractorPropertyRelatedPropertyInfo.LinkType.follower)) {
            checkPropertyRelationPairs(schema, properties, request, linkType);
        }
    }

    protected void determineFollowers(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                      @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        discoverPropertyRelation(schema, properties, request, property, SchemaExtractorPropertyRelatedPropertyInfo.LinkType.follower, false, "");
    }

    protected void determineOutgoingProperties(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                               @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        discoverPropertyRelation(schema, properties, request, property, SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing, false, "");
    }

    protected void determineIncomingProperties(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                               @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties) {
        discoverPropertyRelation(schema, properties, request, property, SchemaExtractorPropertyRelatedPropertyInfo.LinkType.incoming, false, "");
    }

    // The discovery of one relation type for the reference property; with discoverNewProperties, the related properties not in the list are kept too;
    // progress (e.g. "3 of 20", "extra 1 of 4") is shown in the console after the procedure name
    private void discoverPropertyRelation(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull SchemaExtractorRequestDto request,
                                          @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType,
                                          boolean discoverNewProperties, @Nonnull String progress) {
        String procedure = switch (linkType) {
            case outgoing -> "OutgoingProperties";
            case incoming -> "IncomingProperties";
            case follower -> "Followers";
        };
        log.info(request.getCorrelationId() + " - determineProperty" + procedure + (progress.isEmpty() ? "" : " " + progress) + " [" + property.getPropertyName() + "]");
        SchemaExtractorQueries mainQuery = switch (linkType) {
            case outgoing -> selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_OUTGOING_PROPERTIES, FIND_PROPERTY_OUTGOING_PROPERTIES_DISTINCT);
            case incoming -> selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_INCOMING_PROPERTIES, FIND_PROPERTY_INCOMING_PROPERTIES_DISTINCT);
            case follower -> selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_FOLLOWERS, FIND_PROPERTY_FOLLOWERS_DISTINCT);
        };
        SchemaExtractorQueries mainQueryLimits = switch (linkType) {
            case outgoing -> selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS, FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS_DISTINCT);
            case incoming -> selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_INCOMING_PROPERTIES_WITH_LIMITS, FIND_PROPERTY_INCOMING_PROPERTIES_WITH_LIMITS_DISTINCT);
            case follower -> selectQuery(request.getExactCountCalculations(), FIND_PROPERTY_FOLLOWERS_WITH_LIMITS, FIND_PROPERTY_FOLLOWERS_WITH_LIMITS_DISTINCT);
        };
        Integer quality = executePropertyRelationsQueries(request, schema, properties, property, getPropertyRelationLinks(property, linkType), linkType,
                mainQuery, mainQueryLimits, discoverNewProperties);
        setPropertyRelationQuality(property, linkType, quality);
    }

    /**
     * Discovery of the related properties of the reference property P; the reference population is the distinct subjects of P (outgoing - common subjects)
     * or the distinct non-literal objects of P (incoming - common objects, followers - an object of P is a subject of the other property).
     * Returns the quality mark of the discovery: 7 - complete (full query, all instances of a small population, empty population),
     * 5 / 1 - instance based with at least 30% / less than 30% of the instances covered, 3 - LIMIT or instance sample based, 0 - no result.
     * The pairs not found here are resolved later in checkPropertyRelationPairs.
     */
    protected Integer executePropertyRelationsQueries(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                      @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull List<SchemaExtractorPropertyRelatedPropertyInfo> relatedProperties,
                                                      @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType,
                                                      @Nonnull SchemaExtractorQueries queryWithoutLimit, @Nonnull SchemaExtractorQueries queryWithLimit) {
        return executePropertyRelationsQueries(request, schema, properties, property, relatedProperties, linkType, queryWithoutLimit, queryWithLimit, false);
    }

    // With discoverNewProperties, the related properties not in the list are kept too (see isNewPropertyName)
    private Integer executePropertyRelationsQueries(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                    @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull List<SchemaExtractorPropertyRelatedPropertyInfo> relatedProperties,
                                                    @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType,
                                                    @Nonnull SchemaExtractorQueries queryWithoutLimit, @Nonnull SchemaExtractorQueries queryWithLimit,
                                                    boolean discoverNewProperties) {
        Set<String> knownPropertyNames = discoverNewProperties ? properties.keySet() : null;
        Long populationSize = getPropertyRelationPopulationSize(property, linkType);
        if (Long.valueOf(0L).equals(populationSize)) {
            return QUALITY_OK;
        }
        Set<String> otherProperties = properties.keySet().stream()
                .filter(propertyName -> isNotExcludedResource(propertyName, request.getExcludedNamespaces())).collect(Collectors.toSet());
        Map<String, SchemaExtractorPropertyRelatedPropertyInfo> links = new LinkedHashMap<>();
        relatedProperties.forEach(link -> links.put(link.getPropertyName(), link));

        // a) full query: a successful (also empty) response is the complete relation set
        SparqlQueryBuilder queryBuilder = buildPropertyRelationQuery(queryWithoutLimit, property, linkType, request);
        updateValueClause(request, properties, queryBuilder);
        Map<String, Long> counts = readGroupedCounts(sparqlEndpointProcessor.read(request, queryBuilder), SPARQL_QUERY_BINDING_NAME_PROPERTY_OTHER, otherProperties,
                knownPropertyNames, request, true);
        if (counts != null) {
            counts.forEach((propertyName, count) -> addPropertyRelationLink(links, propertyName, count, null, true, linkType));
            relatedProperties.clear();
            relatedProperties.addAll(links.values());
            return QUALITY_OK;
        }
        addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT_PP, property.getPropertyName(), null, queryBuilder);

        int quality = 0;
        // only the first failed single instance query of the reference property and relation type is reported
        Set<String> reportedProperties = new HashSet<>();
        LinkedClassType direction = linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing ? LinkedClassType.SOURCE : LinkedClassType.TARGET;
        // the blank node presence is checked by a query only for a small population
        boolean noBlankNodes = isSmallEntity(populationSize) ? hasNoBlankNodes(schema, property, request, direction) : isFalse(getKnownBlankNodes(schema, property, direction));

        // b) instance based check for a small population without blank nodes
        if (isSmallEntity(populationSize) && noBlankNodes) {
            queryBuilder = buildPropertyRelationInstancesQuery(property, linkType, false, null, request);
            List<String> instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
            if (instances == null) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE, property.getPropertyName(), null, queryBuilder);
            } else {
                Map<String, Long> instanceCounts = new LinkedHashMap<>();
                Set<String> coveredInstances = executePropertyRelationInstanceBatches(schema, properties, otherProperties, knownPropertyNames, property, instances, instanceCounts,
                        reportedProperties, request, linkType);
                boolean complete = coveredInstances.size() == instances.size();
                // at least 30% covered: the counts are kept, with the covered instance count as the count base (if not complete)
                boolean withCounts = complete || coveredInstances.size() * 10L >= instances.size() * 3L;
                Long countBase = withCounts && !complete ? (long) coveredInstances.size() : null;
                instanceCounts.forEach((propertyName, count) -> addPropertyRelationLink(links, propertyName, count, countBase, withCounts, linkType));
                quality = complete ? QUALITY_OK : (withCounts ? QUALITY_INSTANCE_BASED : (coveredInstances.isEmpty() ? 0 : QUALITY_PARTIAL));
            }
        }

        if (quality != QUALITY_OK) {
            // c) LIMIT queries; d) if no LIMIT query succeeded, an instance sample
            SchemaExtractorMessage firstLimitFailure = checkPropertyRelationsWithLimits(schema, properties, otherProperties, knownPropertyNames, property, links, populationSize, queryWithLimit,
                    request, linkType);
            if (getPropertyRelationLimit(property, linkType) != null) {
                quality = Math.max(quality, QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED);
            } else {
                List<String> instances = readPropertyRelationInstanceSample(schema, property, populationSize, noBlankNodes, request, linkType);
                if (instances != null && !instances.isEmpty()) {
                    Map<String, Long> instanceCounts = new LinkedHashMap<>();
                    Set<String> coveredInstances = executePropertyRelationInstanceBatches(schema, properties, otherProperties, knownPropertyNames, property, instances, instanceCounts,
                            reportedProperties, request, linkType);
                    // the counts are used if the sample is large enough (at least 500 instances or at least 50% of the population) and at least 50% of it is covered
                    boolean enoughInstances = instances.size() >= 500 || (populationSize != null && instances.size() * 2L >= populationSize);
                    boolean countsUsable = enoughInstances && coveredInstances.size() * 2L >= instances.size();
                    Long countBase = countsUsable ? (long) coveredInstances.size() : null;
                    instanceCounts.forEach((propertyName, count) -> addPropertyRelationLink(links, propertyName, count, countBase, countsUsable, linkType));
                    if (countsUsable) {
                        quality = Math.max(quality, QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED);
                        // the failed first LIMIT query is replaced by the sample
                        if (firstLimitFailure != null) {
                            firstLimitFailure.setMessageLevel(NOTE);
                        }
                    }
                }
            }
        }
        relatedProperties.clear();
        relatedProperties.addAll(links.values());
        return quality;
    }

    private void updateValueClause(@Nonnull SchemaExtractorRequestDto request, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                   @Nonnull SparqlQueryBuilder queryBuilder) {
        if (!request.getIncludedProperties().isEmpty() && !properties.keySet().isEmpty()) {
            queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, buildValuesClause(properties.keySet(), SPARQL_QUERY_BINDING_NAME_PROPERTY_OTHER));
        } else {
            queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, StringUtils.EMPTY);
        }
    }

    // Increasing LIMIT queries on the reference population, until the first failure and not above the population size. Every found pair is kept;
    // a new pair gets the count and count base of the last successful query that found it. The largest successful limit is set for the property.
    // Only a failure of the first LIMIT query is reported, its message is returned.
    @Nullable
    private SchemaExtractorMessage checkPropertyRelationsWithLimits(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                                    @Nonnull Set<String> otherProperties, @Nullable Set<String> knownPropertyNames,
                                                                    @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                                    @Nonnull Map<String, SchemaExtractorPropertyRelatedPropertyInfo> links,
                                                                    @Nullable Long populationSize, @Nonnull SchemaExtractorQueries queryWithLimit,
                                                                    @Nonnull SchemaExtractorRequestDto request,
                                                                    @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        SchemaExtractorMessage firstLimitFailure = null;
        Long largestLimit = null;
        Map<String, TripleCount> limitCounts = new LinkedHashMap<>();
        for (Long limit : classPropertyLimits) {
            if (populationSize != null && limit > populationSize) {
                break;
            }
            SparqlQueryBuilder queryBuilder = buildPropertyRelationQuery(queryWithLimit, property, linkType, request)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, limit.toString());
            updateValueClause(request, properties, queryBuilder);
            Map<String, Long> counts = readGroupedCounts(sparqlEndpointProcessor.read(request, queryBuilder), SPARQL_QUERY_BINDING_NAME_PROPERTY_OTHER, otherProperties,
                knownPropertyNames, request, true);
            if (counts == null) {
                if (largestLimit == null) {
                    firstLimitFailure = addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT_PP, property.getPropertyName(), null, queryBuilder);
                }
                break;
            }
            counts.forEach((propertyName, count) -> limitCounts.put(propertyName, new TripleCount(count, limit)));
            largestLimit = limit;
        }
        limitCounts.forEach((propertyName, count) -> addPropertyRelationLink(links, propertyName, count.getTripleCount(), count.getTripleCountBase(), true, linkType));
        setPropertyRelationLimit(property, linkType, largestLimit);
        return firstLimitFailure;
    }

    /**
     * Resolves the pairs (P, Q) not found by the discovery and sets the quality marks of the relation type.
     * Common subjects / objects: a pair is resolved once for both properties - by a link of either property, a complete relation set of either property,
     * or an individual existence check; the self pair (P, P) is established by a known non-empty population. Followers: P -> Q and Q -> P are separate pairs.
     * limits leaves the unresolved pairs unresolved; limitsPlusSimple checks their existence; limitsPlus also counts the newly found pairs.
     * Quality: 7 - no unresolved pairs; 4 / 3 - a LIMIT or sample based (or better) discovery and the remaining pairs tried by the individual checks
     * (limitsPlusSimple, limitsPlus) / not tried (limits); otherwise 2/1/0 by the share of the unresolved pairs; a better discovery quality is kept.
     */
    protected void checkPropertyRelationPairs(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                              @Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        String direction = switch (linkType) {
            case outgoing -> "outgoing";
            case incoming -> "incoming";
            case follower -> "following";
        };
        log.info(request.getCorrelationId() + " - Starting " + direction + " pair completion");
        boolean symmetric = linkType != SchemaExtractorPropertyRelatedPropertyInfo.LinkType.follower;
        SchemaExtractorRequestDto.PropertyRelationsCheckMode mode = request.getPropertyPropertyLinkCheckBackupMode();
        // reference property -> related property -> link
        Map<String, Map<String, SchemaExtractorPropertyRelatedPropertyInfo>> links = new HashMap<>();
        properties.forEach((propertyName, property) -> {
            Map<String, SchemaExtractorPropertyRelatedPropertyInfo> propertyLinks = new LinkedHashMap<>();
            getPropertyRelationLinks(property, linkType).forEach(link -> propertyLinks.put(link.getPropertyName(), link));
            links.put(propertyName, propertyLinks);
        });
        Map<String, Integer> unresolvedPairs = new HashMap<>();

        if (symmetric) {
            for (SchemaExtractorPropertyNodeInfo property : properties.values()) {
                Map<String, SchemaExtractorPropertyRelatedPropertyInfo> propertyLinks = links.get(property.getPropertyName());
                if (getPropertyRelationQuality(property, linkType) != QUALITY_OK && isPropertyRelationPopulationNonEmpty(property, linkType)
                        && !propertyLinks.containsKey(property.getPropertyName())) {
                    addPropertyRelationLink(propertyLinks, property.getPropertyName(), null, null, false, linkType);
                }
                // a link of P to Q is also a link of Q to P
                for (String otherProperty : new ArrayList<>(propertyLinks.keySet())) {
                    Map<String, SchemaExtractorPropertyRelatedPropertyInfo> otherLinks = links.get(otherProperty);
                    if (otherLinks != null && !otherLinks.containsKey(property.getPropertyName())) {
                        addPropertyRelationLink(otherLinks, property.getPropertyName(), null, null, false, linkType);
                    }
                }
            }
        }

        if (mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits) {
            // no individual checks: the unresolved pairs are the pairs with the incomplete properties (followers: with all properties) without a link
            long incompleteProperties = properties.values().stream().filter(property -> getPropertyRelationQuality(property, linkType) != QUALITY_OK).count();
            properties.forEach((propertyName, property) -> {
                if (getPropertyRelationQuality(property, linkType) != QUALITY_OK) {
                    long knownPairs = links.get(propertyName).keySet().stream()
                            .filter(otherProperty -> !symmetric || getPropertyRelationQuality(properties.get(otherProperty), linkType) != QUALITY_OK).count();
                    unresolvedPairs.put(propertyName, (int) ((symmetric ? incompleteProperties : properties.size()) - knownPairs));
                }
            });
        } else {
            List<SchemaExtractorPropertyNodeInfo> orderedProperties = new ArrayList<>(properties.values());
            // the progress of the individual checks is shown in the console after every 10 checks
            long totalPairs = countPendingPropertyRelationChecks(properties, links, symmetric, linkType);
            long checkedPairs = 0;
            for (int i = 0; i < orderedProperties.size(); i++) {
                SchemaExtractorPropertyNodeInfo property = orderedProperties.get(i);
                boolean propertyComplete = getPropertyRelationQuality(property, linkType) == QUALITY_OK;
                if (!symmetric && propertyComplete) {
                    continue;
                }
                for (int j = symmetric ? i : 0; j < orderedProperties.size(); j++) {
                    SchemaExtractorPropertyNodeInfo otherProperty = orderedProperties.get(j);
                    if (links.get(property.getPropertyName()).containsKey(otherProperty.getPropertyName())) {
                        continue;
                    }
                    boolean otherComplete = symmetric && getPropertyRelationQuality(otherProperty, linkType) == QUALITY_OK;
                    if (propertyComplete || otherComplete) {
                        // the pair is answered by the complete relation set of P or Q
                        continue;
                    }
                    SparqlQueryBuilder queryBuilder = buildPropertyRelationPairQuery(getPropertyRelationCheckQuery(property, otherProperty, linkType),
                            property, otherProperty, linkType, request);
                    QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                    checkedPairs++;
                    if (checkedPairs % 10 == 0) {
                        log.info(request.getCorrelationId() + " - " + checkedPairs + " of " + totalPairs + " " + direction + " pairs checking done");
                    }
                    if (queryResponse.hasErrors()) {
                        unresolvedPairs.merge(property.getPropertyName(), 1, Integer::sum);
                        if (symmetric && property != otherProperty) {
                            unresolvedPairs.merge(otherProperty.getPropertyName(), 1, Integer::sum);
                        }
                        addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT_PP, property.getPropertyName(), otherProperty.getPropertyName(), queryBuilder);
                        continue;
                    }
                    if (queryResponse.getResults().isEmpty()) {
                        continue;
                    }
                    SchemaExtractorPropertyRelatedPropertyInfo link = addPropertyRelationLink(links.get(property.getPropertyName()), otherProperty.getPropertyName(), null, null, false, linkType);
                    SchemaExtractorPropertyRelatedPropertyInfo reverseLink = symmetric
                            ? addPropertyRelationLink(links.get(otherProperty.getPropertyName()), property.getPropertyName(), null, null, false, linkType) : null;
                    if (mode == SchemaExtractorRequestDto.PropertyRelationsCheckMode.limitsPlus) {
                        determinePropertyRelationPairCounts(schema, property, otherProperty, link, property != otherProperty ? reverseLink : null, request, linkType);
                    }
                }
            }
        }

        properties.forEach((propertyName, property) -> {
            int discoveryQuality = getPropertyRelationQuality(property, linkType);
            int unresolved = unresolvedPairs.getOrDefault(propertyName, 0);
            int quality;
            if (unresolved == 0) {
                quality = QUALITY_OK;
            } else if (discoveryQuality >= QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED) {
                quality = mode != SchemaExtractorRequestDto.PropertyRelationsCheckMode.limits ? QUALITY_LIMIT_BASED : QUALITY_LIMIT_BASED_OUTSIDE_SKIPPED;
            } else {
                quality = classPropertyFailureQuality(unresolved, properties.size());
            }
            setPropertyRelationQuality(property, linkType, Math.max(discoveryQuality, quality));
            List<SchemaExtractorPropertyRelatedPropertyInfo> relatedProperties = getPropertyRelationLinks(property, linkType);
            relatedProperties.clear();
            relatedProperties.addAll(links.get(propertyName).values());
        });
    }

    // The number of the individual pair checks in checkPropertyRelationPairs: the pairs of the incomplete properties (common subjects / objects: of two
    // incomplete properties, the self pair included) without a known link. A common subject / object link is known in both properties (mirrored),
    // the self link only once
    private long countPendingPropertyRelationChecks(@Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                    @Nonnull Map<String, Map<String, SchemaExtractorPropertyRelatedPropertyInfo>> links, boolean symmetric,
                                                    @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        long incomplete = 0;
        long knownLinks = 0;
        long selfLinks = 0;
        for (Map.Entry<String, SchemaExtractorPropertyNodeInfo> entry : properties.entrySet()) {
            if (getPropertyRelationQuality(entry.getValue(), linkType) == QUALITY_OK) {
                continue;
            }
            incomplete++;
            for (String otherProperty : links.get(entry.getKey()).keySet()) {
                SchemaExtractorPropertyNodeInfo other = properties.get(otherProperty);
                if (other == null || symmetric && getPropertyRelationQuality(other, linkType) == QUALITY_OK) {
                    continue;
                }
                knownLinks++;
                if (symmetric && entry.getKey().equals(otherProperty)) {
                    selfLinks++;
                }
            }
        }
        return symmetric ? incomplete * (incomplete + 1) / 2 - (knownLinks + selfLinks) / 2 : incomplete * properties.size() - knownLinks;
    }

    // limitsPlus: the counts of a newly found pair P -> Q and, for common subjects / objects, Q -> P (both are queried before the messages are chosen).
    // A failed count leaves the pair without the count: NOTE(COUNT) if the other direction is counted, otherwise MESSAGE(COUNT).
    private void determinePropertyRelationPairCounts(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyNodeInfo otherProperty,
                                                     @Nonnull SchemaExtractorPropertyRelatedPropertyInfo link, @Nullable SchemaExtractorPropertyRelatedPropertyInfo reverseLink,
                                                     @Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        SchemaExtractorQueries countQuery = getPropertyRelationCountQuery(property, otherProperty, linkType, request);
        SparqlQueryBuilder queryBuilder = buildPropertyRelationPairQuery(countQuery, property, otherProperty, linkType, request);
        Long count = readPropertyRelationPairCount(queryBuilder, request);
        SparqlQueryBuilder reverseQueryBuilder = null;
        Long reverseCount = null;
        if (reverseLink != null) {
            reverseQueryBuilder = buildPropertyRelationPairQuery(countQuery, otherProperty, property, linkType, request);
            reverseCount = readPropertyRelationPairCount(reverseQueryBuilder, request);
        }
        String relation = linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.follower ? "follower" : linkType + " property";
        boolean nonLiteral = queryBuilder.getQueryName().endsWith("_NONLITERAL");
        String estimateText = "Query for exact property " + relation + " triple count" + (nonLiteral ? " (with non-literal filter)" : "")
                + " not successful. Using an estimate instead (from the reverse direction).";
        String unavailableRelation = switch (linkType) {
            case outgoing -> "common subject";
            case incoming -> "common object";
            case follower -> "follower";
        };
        String unavailableText = "Property " + unavailableRelation + " triple count unavailable" + (nonLiteral ? " (via a query with non-literal filter)" : "");
        if (count != null) {
            link.setTripleCount(count);
            link.setTripleCountBase(null);
        } else {
            addExtractionMessage(schema, reverseCount == null ? MESSAGE : NOTE, SchemaExtractorMessage.FunctionalityType.COUNT,
                    property.getPropertyName(), otherProperty.getPropertyName(), queryBuilder, reverseCount == null ? unavailableText : estimateText);
        }
        if (reverseLink != null) {
            if (reverseCount != null) {
                reverseLink.setTripleCount(reverseCount);
                reverseLink.setTripleCountBase(null);
            } else {
                addExtractionMessage(schema, count == null ? MESSAGE : NOTE, SchemaExtractorMessage.FunctionalityType.COUNT,
                        otherProperty.getPropertyName(), property.getPropertyName(), reverseQueryBuilder, count == null ? unavailableText : estimateText);
            }
        }
    }

    @Nullable
    private Long readPropertyRelationPairCount(@Nonnull SparqlQueryBuilder queryBuilder, @Nonnull SchemaExtractorRequestDto request) {
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors() || queryResponse.getResults().size() != 1) {
            return null;
        }
        return parseCount(queryResponse.getResults().get(0).getValue(SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
    }

    // Instance batches of the reference population; the outgoing properties of the subjects (outgoing) or objects (followers) of P, or the incoming
    // properties of the objects of P (incoming). The failed single instance query is reported with the context of the relation (common subjects, common objects or followers).
    @Nonnull
    private Set<String> executePropertyRelationInstanceBatches(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties,
                                                               @Nonnull Set<String> otherProperties, @Nullable Set<String> knownPropertyNames,
                                                               @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                               @Nonnull List<String> instances, @Nonnull Map<String, Long> instanceCounts,
                                                               @Nonnull Set<String> reportedProperties, @Nonnull SchemaExtractorRequestDto request,
                                                               @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        String message = switch (linkType) {
            case outgoing -> "Context: common subjects for properties";
            case incoming -> "Context: common objects for properties";
            case follower -> "Context: property followers";
        };
        SchemaExtractorQueries query = selectInstancePropertiesQuery(request,
                linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.incoming ? LinkedClassType.TARGET : LinkedClassType.SOURCE);
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, request.getIncludedProperties().isEmpty()
                        ? StringUtils.EMPTY : buildValuesClause(properties.keySet(), SPARQL_QUERY_BINDING_NAME_PROPERTY));
        return executeInstanceBatches(schema, queryBuilder, instances, SPARQL_QUERY_BINDING_NAME_PROPERTY, otherProperties, instanceCounts,
                property.getPropertyName(), reportedProperties, message, knownPropertyNames, null, request);
    }

    // The instances of the reference population: the subjects (outgoing) or the objects (incoming, followers) of P; the literal objects are excluded
    // (by the query, unless P has no literal objects, and when reading); iriOnly also excludes the blank nodes in the query
    @Nonnull
    private SparqlQueryBuilder buildPropertyRelationInstancesQuery(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType,
                                                                   boolean iriOnly, @Nullable Long limit, @Nonnull SchemaExtractorRequestDto request) {
        SchemaExtractorQueries query = linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing
                ? FIND_PROPERTY_SUBJECTS_INSTANCES_FOR_RELATIONS : FIND_PROPERTY_OBJECTS_INSTANCES_FOR_RELATIONS;
        return new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_OBJECT_FILTER, iriOnly ? StringUtils.EMPTY : getPropertyRelationObjectFilter(property, linkType))
                .withContextParam(SPARQL_QUERY_BINDING_NAME_INSTANCE_FILTER, iriOnly ? "FILTER(isIRI(?x))" : StringUtils.EMPTY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT_CLAUSE, limit == null ? StringUtils.EMPTY : "LIMIT " + limit);
    }

    // Up to 1000 non-blank instances of the reference population (as readClassInstanceSample): a small population without blank nodes is read whole;
    // if blank nodes are possible, FILTER(isIRI) with LIMIT 1000 is tried first and, if it fails, the instances are read without the filter
    // (LIMIT 2000, no LIMIT for a population below 2000) and the blank nodes are skipped
    @Nullable
    private List<String> readPropertyRelationInstanceSample(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable Long populationSize, boolean noBlankNodes,
                                                            @Nonnull SchemaExtractorRequestDto request, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        SparqlQueryBuilder queryBuilder;
        List<String> instances;
        if (noBlankNodes) {
            queryBuilder = buildPropertyRelationInstancesQuery(property, linkType, false, isSmallEntity(populationSize) ? null : (long) SMALL_ENTITY_SIZE, request);
            instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
        } else {
            queryBuilder = buildPropertyRelationInstancesQuery(property, linkType, true, (long) SMALL_ENTITY_SIZE, request);
            instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
            if (instances == null) {
                queryBuilder = buildPropertyRelationInstancesQuery(property, linkType, false, (populationSize != null && populationSize < 2000) ? null : 2000L, request);
                instances = readInstances(sparqlEndpointProcessor.read(request, queryBuilder));
            }
        }
        // only the failure of the last attempt is reported
        if (instances == null) {
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.STRUCT_INSTANCE, property.getPropertyName(), null, queryBuilder);
        }
        return instances != null && instances.size() > SMALL_ENTITY_SIZE ? new ArrayList<>(instances.subList(0, SMALL_ENTITY_SIZE)) : instances;
    }

    // The size of the reference population: the distinct subjects (outgoing), or the smallest known upper bound of the non-literal objects
    // (incoming, followers; distinctObjectsCount also counts the literals); null if unknown
    @Nullable
    private Long getPropertyRelationPopulationSize(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        if (linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing) {
            return isKnownCount(property.getDistinctSubjectsCount()) ? property.getDistinctSubjectsCount()
                    : (isKnownCount(property.getTripleCount()) ? property.getTripleCount() : null);
        }
        Long size = null;
        for (Long bound : Arrays.asList(property.getDistinctObjectsCount(), property.getObjectTripleCount(), property.getTripleCount())) {
            if (isKnownCount(bound) && (size == null || bound < size)) {
                size = bound;
            }
        }
        return size;
    }

    private static boolean isKnownCount(@Nullable Long count) {
        return count != null && count >= 0;
    }

    @Nullable
    private static Long nonNegativeCount(@Nullable Long count) {
        return isKnownCount(count) ? count : null;
    }

    // The reference population is known to be non-empty, i.e. P has common subjects (objects) with itself
    private boolean isPropertyRelationPopulationNonEmpty(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        Long count = linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing ? property.getTripleCount() : property.getObjectTripleCount();
        if (count != null && count > 0) {
            return true;
        }
        if (linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing) {
            count = property.getDistinctSubjectsCount();
        } else if (hasNoLiteralObjects(property)) {
            count = getPropertyRelationPopulationSize(property, linkType);
        }
        return count != null && count > 0;
    }

    // The literal objects are excluded from the objects of P, unless P is known to have no literal objects
    @Nonnull
    private String getPropertyRelationObjectFilter(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        return linkType == SchemaExtractorPropertyRelatedPropertyInfo.LinkType.outgoing || hasNoLiteralObjects(property)
                ? StringUtils.EMPTY : "FILTER(!isLiteral(?x))";
    }

    // P is known to have no literal objects (not if the count is unknown)
    private static boolean hasNoLiteralObjects(@Nonnull SchemaExtractorPropertyNodeInfo property) {
        return Long.valueOf(0L).equals(property.getDataTripleCount());
    }

    @Nonnull
    private SparqlQueryBuilder buildPropertyRelationQuery(@Nonnull SchemaExtractorQueries query, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                          @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType, @Nonnull SchemaExtractorRequestDto request) {
        return new SparqlQueryBuilder(request.getQueries().get(query.name()), query)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_OBJECT_FILTER, getPropertyRelationObjectFilter(property, linkType));
    }

    @Nonnull
    private SparqlQueryBuilder buildPropertyRelationPairQuery(@Nonnull SchemaExtractorQueries query, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                              @Nonnull SchemaExtractorPropertyNodeInfo otherProperty,
                                                              @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType, @Nonnull SchemaExtractorRequestDto request) {
        return buildPropertyRelationQuery(query, property, linkType, request)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY2_FULL, otherProperty.getPropertyName(), false);
    }

    // Adds the link if it is not there; the count and the count base are set only if withCounts is set and the link has no count yet
    @Nonnull
    private SchemaExtractorPropertyRelatedPropertyInfo addPropertyRelationLink(@Nonnull Map<String, SchemaExtractorPropertyRelatedPropertyInfo> links, @Nonnull String propertyName,
                                                                               @Nullable Long count, @Nullable Long countBase, boolean withCounts,
                                                                               @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        SchemaExtractorPropertyRelatedPropertyInfo link = links.computeIfAbsent(propertyName, name -> new SchemaExtractorPropertyRelatedPropertyInfo(name, null, null, linkType));
        if (withCounts && link.getTripleCount() == null) {
            link.setTripleCount(count);
            link.setTripleCountBase(countBase);
        }
        return link;
    }

    @Nonnull
    private List<SchemaExtractorPropertyRelatedPropertyInfo> getPropertyRelationLinks(@Nonnull SchemaExtractorPropertyNodeInfo property,
                                                                                    @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        return switch (linkType) {
            case outgoing -> property.getOutgoingProperties();
            case incoming -> property.getIncomingProperties();
            case follower -> property.getFollowers();
        };
    }

    private int getPropertyRelationQuality(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        Integer quality = switch (linkType) {
            case outgoing -> property.getHasOutgoingPropertiesOK();
            case incoming -> property.getHasIncomingPropertiesOK();
            case follower -> property.getHasFollowersOK();
        };
        return quality == null ? 0 : quality;
    }

    private void setPropertyRelationQuality(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType, int quality) {
        switch (linkType) {
            case outgoing -> property.setHasOutgoingPropertiesOK(quality);
            case incoming -> property.setHasIncomingPropertiesOK(quality);
            case follower -> property.setHasFollowersOK(quality);
        }
    }

    @Nullable
    private Long getPropertyRelationLimit(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        return switch (linkType) {
            case outgoing -> property.getOutgoingLimit();
            case incoming -> property.getIncomingLimit();
            case follower -> property.getFollowersLimit();
        };
    }

    private void setPropertyRelationLimit(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType, @Nullable Long limit) {
        switch (linkType) {
            case outgoing -> property.setOutgoingLimit(limit);
            case incoming -> property.setIncomingLimit(limit);
            case follower -> property.setFollowersLimit(limit);
        }
    }

    // Common objects of P and Q: the literals have to be filtered out only if both properties can have literal objects
    @Nonnull
    private SchemaExtractorQueries getPropertyRelationCheckQuery(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyNodeInfo otherProperty,
                                                                 @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType) {
        return switch (linkType) {
            case outgoing -> CHECK_PROPERTY_OUTGOING_PROPERTY;
            case incoming -> hasNoLiteralObjects(property) || hasNoLiteralObjects(otherProperty)
                    ? CHECK_PROPERTY_INCOMING_PROPERTY : CHECK_PROPERTY_INCOMING_PROPERTY_NONLITERAL;
            case follower -> CHECK_PROPERTY_FOLLOWER;
        };
    }

    @Nonnull
    private SchemaExtractorQueries getPropertyRelationCountQuery(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyNodeInfo otherProperty,
                                                                 @Nonnull SchemaExtractorPropertyRelatedPropertyInfo.LinkType linkType, @Nonnull SchemaExtractorRequestDto request) {
        return switch (linkType) {
            case outgoing -> selectQuery(request.getExactCountCalculations(), CHECK_PROPERTY_OUTGOING_PROPERTY_TRIPLES, CHECK_PROPERTY_OUTGOING_PROPERTY_TRIPLES_DISTINCT);
            case incoming -> hasNoLiteralObjects(property) || hasNoLiteralObjects(otherProperty)
                    ? selectQuery(request.getExactCountCalculations(), CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES, CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_DISTINCT)
                    : selectQuery(request.getExactCountCalculations(), CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_NONLITERAL, CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_DISTINCT_NONLITERAL);
            case follower -> selectQuery(request.getExactCountCalculations(), CHECK_PROPERTY_FOLLOWER_TRIPLES, CHECK_PROPERTY_FOLLOWER_TRIPLES_DISTINCT);
        };
    }

    // true if every failed attempt of the query was measured and ran longer than ESTIMATE_FAILURE_SECONDS
    private static boolean failedAfterLongAttempts(@Nonnull QueryResponse queryResponse) {
        Long shortestFailedAttempt = queryResponse.getShortestFailedAttemptDurationNanos();
        return shortestFailedAttempt != null && shortestFailedAttempt > TimeUnit.SECONDS.toNanos(ESTIMATE_FAILURE_SECONDS);
    }

    // Reports a failed cardinality query (with the class of a class context query as the related entity). With estimateCardinalities, a query whose
    // every failed attempt ran longer than ESTIMATE_FAILURE_SECONDS is taken as a sign of the cardinality 1: returns true then.
    private boolean reportCardinalityFailure(@Nonnull Schema schema, @Nonnull SchemaExtractorRequestDto request, @Nonnull String propertyName,
                                             @Nullable String contextClass, @Nonnull SparqlQueryBuilder queryBuilder, @Nonnull QueryResponse queryResponse) {
        boolean estimated = request.getEstimateCardinalities() && failedAfterLongAttempts(queryResponse);
        String estimateText = null;
        if (estimated) {
            boolean emptyResponse = queryResponse.getQueryResponseError() != null
                    && QueryResponseError.EMPTY_SELECT_RESPONSE_MSG.equals(queryResponse.getQueryResponseError().getResponseMessage());
            estimateText = emptyResponse ? EMPTY_CARDINALITY_ESTIMATE_TEXT : CARDINALITY_ESTIMATE_TEXT;
        }
        addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.CARDINALITY, propertyName, contextClass, queryBuilder, estimateText);
        return estimated;
    }

    // A withdrawn property level estimate: removes the estimate text from the latest failure message of the property level query (the NOTE stays).
    private static void clearCardinalityInferenceText(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorQueries query) {
        List<SchemaExtractorMessage> messages = schema.getMessages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            SchemaExtractorMessage message = messages.get(i);
            if (message.getMessageLevel() == NOTE && message.getFunctionalityType() == SchemaExtractorMessage.FunctionalityType.CARDINALITY
                    && propertyName.equals(message.getEntity()) && message.getRelatedEntity() == null && query.name().equals(message.getQueryName())) {
                if (CARDINALITY_ESTIMATE_TEXT.equals(message.getMessage()) || EMPTY_CARDINALITY_ESTIMATE_TEXT.equals(message.getMessage())) {
                    message.setMessage(null);
                }
                return;
            }
        }
    }

    protected void determinePropertySourceMinCardinality(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                         @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertySourceMinCardinality [" + property.getPropertyName() + "]");
        property.getSourceClasses().forEach(sourceClass -> {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_PROPERTY_MIN_CARDINALITY.name()), FIND_PROPERTY_MIN_CARDINALITY)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, sourceClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                boolean estimated = reportCardinalityFailure(schema, request, property.getPropertyName(), sourceClass.getClassName(), queryBuilder, queryResponse);
                sourceClass.setMinCardinality(estimated ? 1 : DEFAULT_MIN_CARDINALITY);
                sourceClass.setMinCardinalityAssertionSize(estimated ? -1 : null);
            } else {
                sourceClass.setMinCardinality(queryResponse.getResults().isEmpty() ? 1 : DEFAULT_MIN_CARDINALITY);
                sourceClass.setMinCardinalityAssertionSize(null);
            }
        });
    }

    protected void determinePropertyMaxCardinality(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo
            property, @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyMaxCardinality [" + property.getPropertyName() + "]");
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_PROPERTY_MAX_CARDINALITY.name()), FIND_PROPERTY_MAX_CARDINALITY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors()) {
            boolean estimated = reportCardinalityFailure(schema, request, property.getPropertyName(), null, queryBuilder, queryResponse);
            property.setMaxCardinality(estimated ? 1 : DEFAULT_MAX_CARDINALITY);
            property.setMaxCardinalityAssertionSize(estimated ? -1 : null);
        } else {
            property.setMaxCardinality(queryResponse.getResults().isEmpty() ? 1 : DEFAULT_MAX_CARDINALITY);
            property.setMaxCardinalityAssertionSize(null);
        }
    }

    protected void determinePropertySourceMaxCardinality(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                                         int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertySourceMaxCardinality [" + property.getPropertyName() + "]");
        property.getSourceClasses().forEach(sourceClass -> {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE.name()), FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, sourceClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                boolean estimated = reportCardinalityFailure(schema, request, property.getPropertyName(), sourceClass.getClassName(), queryBuilder, queryResponse);
                sourceClass.setMaxCardinality(estimated ? 1 : DEFAULT_MAX_CARDINALITY);
                sourceClass.setMaxCardinalityAssertionSize(estimated ? -1 : null);
            } else {
                sourceClass.setMaxCardinality(queryResponse.getResults().isEmpty() ? 1 : DEFAULT_MAX_CARDINALITY);
                sourceClass.setMaxCardinalityAssertionSize(null);
                // a subject of the source class with two values is also a counterexample to the estimated property level maximum
                if (!queryResponse.getResults().isEmpty() && Integer.valueOf(1).equals(property.getMaxCardinality())
                        && Integer.valueOf(-1).equals(property.getMaxCardinalityAssertionSize())) {
                    property.setMaxCardinality(DEFAULT_MAX_CARDINALITY);
                    property.setMaxCardinalityAssertionSize(null);
                    clearCardinalityInferenceText(schema, property.getPropertyName(), FIND_PROPERTY_MAX_CARDINALITY);
                }
            }
        });
    }

    protected void determinePropertyInverseMaxCardinality(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                                          int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyInverseMaxCardinality [" + property.getPropertyName() + "]");
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INVERSE_PROPERTY_MAX_CARDINALITY.name()), FIND_INVERSE_PROPERTY_MAX_CARDINALITY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors()) {
            boolean estimated = reportCardinalityFailure(schema, request, property.getPropertyName(), null, queryBuilder, queryResponse);
            property.setMaxInverseCardinality(estimated ? 1 : DEFAULT_MAX_CARDINALITY);
            property.setMaxInverseCardinalityAssertionSize(estimated ? -1 : null);
        } else {
            property.setMaxInverseCardinality(queryResponse.getResults().isEmpty() ? 1 : DEFAULT_MAX_CARDINALITY);
            property.setMaxInverseCardinalityAssertionSize(null);
        }
    }

    protected void determinePropertyTargetsInverseMaxCardinality(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                                                 int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyTargetsInverseMaxCardinality [" + property.getPropertyName() + "]");
        property.getTargetClasses().forEach(targetClass -> {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET.name()), FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, targetClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                boolean estimated = reportCardinalityFailure(schema, request, property.getPropertyName(), targetClass.getClassName(), queryBuilder, queryResponse);
                targetClass.setMaxInverseCardinality(estimated ? 1 : DEFAULT_MAX_CARDINALITY);
                targetClass.setMaxInverseCardinalityAssertionSize(estimated ? -1 : null);
            } else {
                targetClass.setMaxInverseCardinality(queryResponse.getResults().isEmpty() ? 1 : DEFAULT_MAX_CARDINALITY);
                targetClass.setMaxInverseCardinalityAssertionSize(null);
                // an object of the target class with two subjects is also a counterexample to the estimated property level inverse maximum
                if (!queryResponse.getResults().isEmpty() && Integer.valueOf(1).equals(property.getMaxInverseCardinality())
                        && Integer.valueOf(-1).equals(property.getMaxInverseCardinalityAssertionSize())) {
                    property.setMaxInverseCardinality(DEFAULT_MAX_CARDINALITY);
                    property.setMaxInverseCardinalityAssertionSize(null);
                    clearCardinalityInferenceText(schema, property.getPropertyName(), FIND_INVERSE_PROPERTY_MAX_CARDINALITY);
                }
            }
        });
    }

    protected void determinePropertyTargetsInverseMinCardinality(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorRequestDto request,
                                                                 int totalCountOfProperties) {
        log.info(request.getCorrelationId() + " - determinePropertyTargetsInverseMinCardinality [" + property.getPropertyName() + "]");
        property.getTargetClasses().forEach(targetClass -> {
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INVERSE_PROPERTY_MIN_CARDINALITY.name()), FIND_INVERSE_PROPERTY_MIN_CARDINALITY)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, targetClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getPropertyName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                boolean estimated = reportCardinalityFailure(schema, request, property.getPropertyName(), targetClass.getClassName(), queryBuilder, queryResponse);
                targetClass.setMinInverseCardinality(estimated ? 1 : DEFAULT_MIN_CARDINALITY);
                targetClass.setMinInverseCardinalityAssertionSize(estimated ? -1 : null);
            } else {
                targetClass.setMinInverseCardinality(queryResponse.getResults().isEmpty() ? 1 : DEFAULT_MIN_CARDINALITY);
                targetClass.setMinInverseCardinalityAssertionSize(null);
            }
        });
    }

    protected void determineDomainsAndRanges(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull List<SchemaClass> classes,
                                             @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        // the domain / range estimates (asserted size -1) are set by the checks below (see determinePropertyDomainOrRange)
        property.getSourceClasses().forEach(link -> link.setPrincipalAssertedSize(null));
        property.getTargetClasses().forEach(link -> link.setPrincipalAssertedSize(null));
        property.getSourceAndTargetPairs().forEach(pair -> {
            pair.setSourcePrincipalAssertedSize(null);
            pair.setTargetPrincipalAssertedSize(null);
        });

        log.info(request.getCorrelationId() + " - determineDomainForProperty [" + property.getPropertyName() + "]");
        SchemaExtractorPropertyLinkedClassInfo domainClass = determinePropertyDomainOrRange(schema, property,
                getTheFirstMainClass(buildAndSortPropertyLinkedClasses(property.getSourceClasses(), classes)), request, LinkedClassType.SOURCE, null, null,
                totalCountOfProperties);
        if (domainClass != null) {
            property.setHasDomain(true);
            mapDomainOrRangeClass(property.getSourceClasses(), domainClass);
        } else {
            property.setHasDomain(false);
            property.getSourceClasses().forEach(linkedClass -> linkedClass.setIsPrincipal(false));
        }

        log.info(request.getCorrelationId() + " - determineRangeForProperty [" + property.getPropertyName() + "]");
        SchemaExtractorPropertyLinkedClassInfo rangeClass = determinePropertyDomainOrRange(schema, property,
                getTheFirstMainClass(buildAndSortPropertyLinkedClasses(property.getTargetClasses(), classes)), request, LinkedClassType.TARGET, null, null,
                totalCountOfProperties);
        if (rangeClass != null) {
            property.setHasRange(true);
            mapDomainOrRangeClass(property.getTargetClasses(), rangeClass);
        } else {
            property.setHasRange(false);
            property.getTargetClasses().forEach(linkedClass -> linkedClass.setIsPrincipal(false));
        }

        log.info(request.getCorrelationId() + " - determineRangeForClassPairSource [" + property.getPropertyName() + "]");
        property.getSourceClasses().forEach(sourceClass -> {
            List<SchemaExtractorSourceTargetInfo> pairsForSpecificSource = findPairsWithSpecificSource(property.getSourceAndTargetPairs(), sourceClass.getClassName());
            SchemaExtractorPropertyLinkedClassInfo pairRange = determinePropertyDomainOrRange(schema, property,
                    getTheFirstMainClass(buildAndSortPropertyPairTargets(pairsForSpecificSource, classes)), request, LinkedClassType.PAIR_SOURCE, sourceClass, null,
                    totalCountOfProperties);
            if (pairRange != null) {
                sourceClass.setHasRangeInClassPair(true);
                pairsForSpecificSource.forEach(linkedPair -> {
                    if (pairRange.getClassName().equals(linkedPair.getTargetClass())) {
                        linkedPair.setIsPrincipalTarget(true);
                        linkedPair.setTargetImportanceIndex(1);
                    } else {
                        linkedPair.setIsPrincipalTarget(false);
                        linkedPair.setTargetImportanceIndex(0);
                    }
                });
            } else {
                sourceClass.setHasRangeInClassPair(false);
                pairsForSpecificSource.forEach(linkedPair -> linkedPair.setIsPrincipalTarget(false));
            }
        });

        log.info(request.getCorrelationId() + " - determineDomainForClassPairTarget [" + property.getPropertyName() + "]");
        property.getTargetClasses().forEach(targetClass -> {
            List<SchemaExtractorSourceTargetInfo> pairsForSpecificTarget = findPairsWithSpecificTarget(property.getSourceAndTargetPairs(), targetClass.getClassName());
            SchemaExtractorPropertyLinkedClassInfo pairDomain = determinePropertyDomainOrRange(schema, property,
                    getTheFirstMainClass(buildAndSortPropertyPairSources(pairsForSpecificTarget, classes)), request, LinkedClassType.PAIR_TARGET, null, targetClass,
                    totalCountOfProperties);
            if (pairDomain != null) {
                targetClass.setHasDomainInClassPair(true);
                pairsForSpecificTarget.forEach(linkedPair -> {
                    if (pairDomain.getClassName().equals(linkedPair.getSourceClass())) {
                        linkedPair.setIsPrincipalSource(true);
                        linkedPair.setSourceImportanceIndex(1);
                    } else {
                        linkedPair.setIsPrincipalSource(false);
                        linkedPair.setSourceImportanceIndex(0);
                    }
                });
            } else {
                targetClass.setHasDomainInClassPair(false);
                pairsForSpecificTarget.forEach(linkedPair -> linkedPair.setIsPrincipalSource(false));
            }
        });
    }

    @Nullable
    protected SchemaExtractorPropertyLinkedClassInfo getTheFirstMainClass(List<SchemaExtractorPropertyLinkedClassInfo> classes) {
        return classes.stream()
                .filter(currentClass -> !OWL_RDF_TOP_LEVEL_RESOURCES.contains(currentClass.getClassName()))
                .findFirst().orElse(null);
    }

    protected void mapDomainOrRangeClass(@Nonnull List<SchemaExtractorClassNodeInfo> propertyLinkedClasses, @Nonnull SchemaExtractorPropertyLinkedClassInfo clazz) {
        propertyLinkedClasses.forEach(linkedClass -> {
            if (linkedClass.getClassName().equals(clazz.getClassName())) {
                linkedClass.setIsPrincipal(true);
                linkedClass.setImportanceIndex(1);
            } else {
                linkedClass.setIsPrincipal(false);
                linkedClass.setImportanceIndex(0);
            }
        });
    }


    @Nullable
    protected SchemaExtractorPropertyLinkedClassInfo determinePropertyDomainOrRange(@Nonnull Schema schema,
                                                                                    @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                                                    @Nullable SchemaExtractorPropertyLinkedClassInfo currentClass,
                                                                                    @Nonnull SchemaExtractorRequestDto request,
                                                                                    @Nonnull LinkedClassType linkedClassType,
                                                                                    @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                                                                    @Nullable SchemaExtractorClassNodeInfo targetClass,
                                                                                    int totalCountOfProperties) {
        if (currentClass == null) {
            return null;
        }
        int messageStart = schema.getMessages().size();
        boolean isApplicable = false;

        switch (linkedClassType) {
            case SOURCE:
                isApplicable = checkDomainClass(schema, property.getPropertyName(), currentClass, request, totalCountOfProperties);
                break;
            case TARGET:
                isApplicable = checkRangeClass(schema, property.getPropertyName(), currentClass, request, totalCountOfProperties);
                break;
            case PAIR_SOURCE:
                if (sourceClass != null && StringUtils.isNotEmpty(sourceClass.getClassName())) {
                    isApplicable = checkRangeForSource(schema, property.getPropertyName(), sourceClass, currentClass, request, totalCountOfProperties);
                }
                break;
            case PAIR_TARGET:
                if (targetClass != null && StringUtils.isNotEmpty(targetClass.getClassName())) {
                    isApplicable = checkDomainForTarget(schema, property.getPropertyName(), targetClass, currentClass, request, totalCountOfProperties);
                }
                break;
            default:
                break;
        }
        boolean domain = isDomainCheck(linkedClassType);
        SchemaExtractorClassNodeInfo contextClass = domainRangeContextClass(linkedClassType, sourceClass, targetClass);
        // a literal object is outside of any class: no range estimate, if the property (the source class in a class pair check) has literal objects
        if (!domain && Integer.valueOf(-1).equals(currentClass.getTargetPrincipalAssertedSize()) && hasKnownLiteralObjects(property, contextClass)) {
            currentClass.setTargetPrincipalAssertedSize(null);
            if (schema.getMessages().size() > messageStart) {
                schema.getMessages().get(messageStart).setMessage(null);
            }
        }
        retractDomainRangeEstimates(schema, property, currentClass, linkedClassType, sourceClass, targetClass);
        mapDomainRangeAssertion(property, currentClass, domain, contextClass);
        if (isApplicable) {
            return currentClass;
        }
        return null;
    }

    protected boolean checkDomainClass(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorPropertyLinkedClassInfo potentialDomain,
                                       @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_DOMAIN_FOR_PROPERTY.name()), CHECK_DOMAIN_FOR_PROPERTY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, potentialDomain.getClassName(), potentialDomain.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, potentialDomain.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false);
        return readDomainRangeCheck(schema, propertyName, potentialDomain, request, null, queryBuilder, true);
    }

    protected boolean checkRangeClass(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorPropertyLinkedClassInfo potentialRange,
                                      @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_RANGE_FOR_PROPERTY.name()), CHECK_RANGE_FOR_PROPERTY)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, potentialRange.getClassName(), potentialRange.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, potentialRange.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false);
        return readDomainRangeCheck(schema, propertyName, potentialRange, request, null, queryBuilder, false);
    }

    protected boolean checkRangeForSource(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorClassNodeInfo sourceClass,
                                          @Nonnull SchemaExtractorPropertyLinkedClassInfo potentialRange,
                                          @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_RANGE_FOR_PAIR_SOURCE.name()), CHECK_RANGE_FOR_PAIR_SOURCE)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, potentialRange.getClassName(), potentialRange.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, sourceClass.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, potentialRange.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false);
        return readDomainRangeCheck(schema, propertyName, potentialRange, request, sourceClass.getClassName(), queryBuilder, false);
    }

    protected boolean checkDomainForTarget(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorClassNodeInfo targetClass,
                                           @Nonnull SchemaExtractorPropertyLinkedClassInfo potentialDomain,
                                           @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {
        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_DOMAIN_FOR_PAIR_TARGET.name()), CHECK_DOMAIN_FOR_PAIR_TARGET)
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, potentialDomain.getClassName(), potentialDomain.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, potentialDomain.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, targetClass.getClassificationProperty())
                .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false);
        return readDomainRangeCheck(schema, propertyName, potentialDomain, request, targetClass.getClassName(), queryBuilder, true);
    }

    // A domain / range check: true only if the query succeeded without rows. A failure gives a NOTE (related entity: the checked class, or the fixed
    // class of a class pair check); with estimateDomainRange and if every failed attempt ran longer than ESTIMATE_FAILURE_SECONDS, the candidate
    // gets the asserted size -1 (the domain / range may be inferred) and the message the estimate text. A found row (a subject / object outside
    // of the candidate class) is kept as the witness of the candidate (see retractDomainRangeEstimates).
    private boolean readDomainRangeCheck(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorPropertyLinkedClassInfo candidate,
                                         @Nonnull SchemaExtractorRequestDto request, @Nullable String contextClass, @Nonnull SparqlQueryBuilder queryBuilder,
                                         boolean domain) {
        candidate.setPrincipalWitnessClassificationProperty(null);
        candidate.setPrincipalWitnessClasses(null);
        setDomainRangeAssertedSize(candidate, domain, null);
        QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
        if (queryResponse.hasErrors()) {
            boolean estimated = request.getEstimateDomainRange() && failedAfterLongAttempts(queryResponse);
            setDomainRangeAssertedSize(candidate, domain, estimated ? Integer.valueOf(-1) : null);
            addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.DOMAIN_RANGE,
                    propertyName, contextClass == null ? candidate.getClassName() : contextClass, queryBuilder,
                    estimated ? "The " + (domain ? "domain" : "range") + " assertion may be inferred based on the query failure" : null);
            return false;
        }
        if (!queryResponse.getResults().isEmpty()) {
            candidate.setPrincipalWitnessClassificationProperty(candidate.getClassificationProperty());
            candidate.setPrincipalWitnessClasses(List.of(candidate.getClassName()));
            return false;
        }
        return true;
    }

    private static void setDomainRangeAssertedSize(@Nonnull SchemaExtractorPropertyLinkedClassInfo candidate, boolean domain, @Nullable Integer assertedSize) {
        if (domain) {
            candidate.setSourcePrincipalAssertedSize(assertedSize);
        } else {
            candidate.setTargetPrincipalAssertedSize(assertedSize);
        }
    }

    // a domain is checked for the property (SOURCE) and for the sources of a fixed target class (PAIR_TARGET), a range for TARGET and PAIR_SOURCE
    private static boolean isDomainCheck(@Nonnull LinkedClassType linkedClassType) {
        return linkedClassType == LinkedClassType.SOURCE || linkedClassType == LinkedClassType.PAIR_TARGET;
    }

    // the fixed class of a class pair check, null for a property level check
    @Nullable
    private static SchemaExtractorClassNodeInfo domainRangeContextClass(@Nonnull LinkedClassType linkedClassType, @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                                                        @Nullable SchemaExtractorClassNodeInfo targetClass) {
        switch (linkedClassType) {
            case PAIR_SOURCE:
                return sourceClass;
            case PAIR_TARGET:
                return targetClass;
            default:
                return null;
        }
    }

    // true if the property (the source class, if given) has literal objects: counted, or found but not counted
    // (the property data triple count -1, or literalObjectsKnown of a source class), or found in the value sample (if there is no count)
    private static boolean hasKnownLiteralObjects(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nullable SchemaExtractorClassNodeInfo sourceClass) {
        if (sourceClass != null) {
            return sourceClass.isLiteralObjectsKnown() || hasKnownLiteralObjects(sourceClass.getDataTripleCount(), sourceClass.getLiteralObjectsExistence());
        }
        if (hasKnownLiteralObjects(property.getDataTripleCount(), property.getLiteralObjectsExistence())) {
            return true;
        }
        for (SchemaExtractorClassNodeInfo propertySourceClass : property.getSourceClasses()) {
            if (propertySourceClass.isLiteralObjectsKnown() || hasKnownLiteralObjects(propertySourceClass.getDataTripleCount(), propertySourceClass.getLiteralObjectsExistence())) {
                return true;
            }
        }
        return false;
    }

    // the count -1 (exists, not counted) and the sampled existence (used only if there is no count) are known literal objects
    private static boolean hasKnownLiteralObjects(@Nullable Long count, @Nullable Boolean sampledExistence) {
        if (count != null) {
            return count != 0;
        }
        return isTrue(sampledExistence);
    }

    // The asserted size of the checked candidate (null, or the estimate -1) is given to the class of the property (a property level check),
    // or to the class pairs of the candidate with the fixed class (a class pair check)
    private void mapDomainRangeAssertion(@Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyLinkedClassInfo candidate,
                                         boolean domain, @Nullable SchemaExtractorClassNodeInfo contextClass) {
        Integer assertedSize = domain ? candidate.getSourcePrincipalAssertedSize() : candidate.getTargetPrincipalAssertedSize();
        if (contextClass == null) {
            for (SchemaExtractorClassNodeInfo linkedClass : domain ? property.getSourceClasses() : property.getTargetClasses()) {
                if (Objects.equals(linkedClass.getClassName(), candidate.getClassName())
                        && Objects.equals(linkedClass.getClassificationProperty(), candidate.getClassificationProperty())) {
                    linkedClass.setPrincipalAssertedSize(assertedSize);
                }
            }
            return;
        }
        for (SchemaExtractorSourceTargetInfo pair : property.getSourceAndTargetPairs()) {
            if (isPairOfContextClass(pair, domain, contextClass)
                    && Objects.equals(domain ? pair.getSourceClass() : pair.getTargetClass(), candidate.getClassName())
                    && Objects.equals(domain ? pair.getClassificationPropertyForSource() : pair.getClassificationPropertyForTarget(), candidate.getClassificationProperty())) {
                if (domain) {
                    pair.setSourcePrincipalAssertedSize(assertedSize);
                } else {
                    pair.setTargetPrincipalAssertedSize(assertedSize);
                }
            }
        }
    }

    // true if the fixed class of the pair (the target for a domain, the source for a range) is the context class
    private static boolean isPairOfContextClass(@Nonnull SchemaExtractorSourceTargetInfo pair, boolean domain, @Nonnull SchemaExtractorClassNodeInfo contextClass) {
        return Objects.equals(domain ? pair.getTargetClass() : pair.getSourceClass(), contextClass.getClassName())
                && Objects.equals(domain ? pair.getClassificationPropertyForTarget() : pair.getClassificationPropertyForSource(), contextClass.getClassificationProperty());
    }

    // A counterexample found by a successful domain / range or importance index check of the candidate (its witness: a subject / object outside of
    // the compared classes, by the classification property) withdraws the domain / range estimates (asserted size -1) made for the compared classes
    // earlier for this property: the property level estimates, and the class pair estimates with the same fixed class. The estimate text is removed
    // from their messages. The witness is cleared.
    private void retractDomainRangeEstimates(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull SchemaExtractorPropertyLinkedClassInfo candidate,
                                             @Nonnull LinkedClassType linkedClassType, @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                             @Nullable SchemaExtractorClassNodeInfo targetClass) {
        String classificationProperty = candidate.getPrincipalWitnessClassificationProperty();
        List<String> comparedClasses = candidate.getPrincipalWitnessClasses();
        candidate.setPrincipalWitnessClassificationProperty(null);
        candidate.setPrincipalWitnessClasses(null);
        if (comparedClasses == null) {
            return;
        }
        boolean domain = isDomainCheck(linkedClassType);
        for (SchemaExtractorClassNodeInfo linkedClass : domain ? property.getSourceClasses() : property.getTargetClasses()) {
            if (Integer.valueOf(-1).equals(linkedClass.getPrincipalAssertedSize()) && comparedClasses.contains(linkedClass.getClassName())
                    && Objects.equals(linkedClass.getClassificationProperty(), classificationProperty)) {
                linkedClass.setPrincipalAssertedSize(null);
                removeDomainRangeEstimateText(schema, domain ? CHECK_DOMAIN_FOR_PROPERTY : CHECK_RANGE_FOR_PROPERTY, property.getPropertyName(), linkedClass.getClassName());
            }
        }
        SchemaExtractorClassNodeInfo contextClass = domainRangeContextClass(linkedClassType, sourceClass, targetClass);
        if (contextClass == null) {
            return;
        }
        for (SchemaExtractorSourceTargetInfo pair : property.getSourceAndTargetPairs()) {
            Integer assertedSize = domain ? pair.getSourcePrincipalAssertedSize() : pair.getTargetPrincipalAssertedSize();
            if (Integer.valueOf(-1).equals(assertedSize) && isPairOfContextClass(pair, domain, contextClass)
                    && comparedClasses.contains(domain ? pair.getSourceClass() : pair.getTargetClass())
                    && Objects.equals(domain ? pair.getClassificationPropertyForSource() : pair.getClassificationPropertyForTarget(), classificationProperty)) {
                if (domain) {
                    pair.setSourcePrincipalAssertedSize(null);
                } else {
                    pair.setTargetPrincipalAssertedSize(null);
                }
                removeDomainRangeEstimateText(schema, domain ? CHECK_DOMAIN_FOR_PAIR_TARGET : CHECK_RANGE_FOR_PAIR_SOURCE, property.getPropertyName(), contextClass.getClassName());
            }
        }
    }

    // the failure message of a withdrawn domain / range estimate (by the query, the property and the related entity of readDomainRangeCheck)
    private static void removeDomainRangeEstimateText(@Nonnull Schema schema, @Nonnull SchemaExtractorQueries query, @Nonnull String propertyName, @Nonnull String relatedEntity) {
        for (SchemaExtractorMessage message : schema.getMessages()) {
            if (query.name().equals(message.getQueryName()) && propertyName.equals(message.getEntity()) && relatedEntity.equals(message.getRelatedEntity())) {
                message.setMessage(null);
            }
        }
    }

    protected void determineImportanceIndexes(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property, @Nonnull List<SchemaClass> classes,
                                              @Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses,
                                              @Nonnull SchemaExtractorRequestDto request, int totalCountOfProperties) {

        if (isNotTrue(property.getHasDomain()) || SchemaExtractorRequestDto.ImportantIndexesMode.classCoverage.equals(request.getCalculateImportanceIndexes())) {
            log.info(request.getCorrelationId() + " - determineImportanceIndexesForSourceClasses [" + property.getPropertyName() + "]");
            List<SchemaExtractorPropertyLinkedClassInfo> principalSourceClasses = determinePrincipalClasses(schema, property,
                    buildAndSortPropertyLinkedClasses(property.getSourceClasses(), classes), classes, graphOfClasses, request, LinkedClassType.SOURCE, null, null,
                    totalCountOfProperties);
            mapPrincipalClasses(property.getSourceClasses(), principalSourceClasses);
        }

        if (isNotTrue(property.getHasRange()) || SchemaExtractorRequestDto.ImportantIndexesMode.classCoverage.equals(request.getCalculateImportanceIndexes())) {
            log.info(request.getCorrelationId() + " - determineImportanceIndexesForTargetClasses [" + property.getPropertyName() + "]");
            List<SchemaExtractorPropertyLinkedClassInfo> principalTargetClasses = determinePrincipalClasses(schema, property,
                    buildAndSortPropertyLinkedClasses(property.getTargetClasses(), classes), classes, graphOfClasses, request, LinkedClassType.TARGET, null, null,
                    totalCountOfProperties);
            mapPrincipalClasses(property.getTargetClasses(), principalTargetClasses);
        }

        log.info(request.getCorrelationId() + " - determineImportanceIndexesForClassPairSource [" + property.getPropertyName() + "]");
        // set pair target important indexes
        property.getSourceClasses().forEach(sourceClass -> {
            if (isNotTrue(sourceClass.getHasRangeInClassPair()) || SchemaExtractorRequestDto.ImportantIndexesMode.classCoverage.equals(request.getCalculateImportanceIndexes())) {
                List<SchemaExtractorSourceTargetInfo> pairsForSpecificSource = findPairsWithSpecificSource(property.getSourceAndTargetPairs(), sourceClass.getClassName());
                List<SchemaExtractorPropertyLinkedClassInfo> principalPairTargets = determinePrincipalClasses(schema, property,
                        buildAndSortPropertyPairTargets(pairsForSpecificSource, classes), classes, graphOfClasses, request, LinkedClassType.PAIR_SOURCE, sourceClass, null,
                        totalCountOfProperties);
                pairsForSpecificSource.forEach(linkedPair -> {
                    SchemaExtractorPropertyLinkedClassInfo pairWithIndex = principalPairTargets.stream()
                            .filter(pairTarget -> pairTarget.getClassName().equals(linkedPair.getTargetClass())).findFirst().orElse(null);
                    linkedPair.setTargetImportanceIndex((pairWithIndex != null) ? pairWithIndex.getImportanceIndex() : 0);
                });
            }

        });
        log.info(request.getCorrelationId() + " - determineImportanceIndexesForClassPairTarget [" + property.getPropertyName() + "]");
        // set pair source important indexes
        property.getTargetClasses().forEach(targetClass -> {
            if (isNotTrue(targetClass.getHasDomainInClassPair()) || SchemaExtractorRequestDto.ImportantIndexesMode.classCoverage.equals(request.getCalculateImportanceIndexes())) {
                List<SchemaExtractorSourceTargetInfo> pairsForSpecificTarget = findPairsWithSpecificTarget(property.getSourceAndTargetPairs(), targetClass.getClassName());
                List<SchemaExtractorPropertyLinkedClassInfo> principalPairSources = determinePrincipalClasses(schema, property,
                        buildAndSortPropertyPairSources(pairsForSpecificTarget, classes), classes, graphOfClasses, request, LinkedClassType.PAIR_TARGET, null, targetClass,
                        totalCountOfProperties);
                pairsForSpecificTarget.forEach(linkedPair -> {
                    SchemaExtractorPropertyLinkedClassInfo pairWithIndex = principalPairSources.stream()
                            .filter(pairTarget -> pairTarget.getClassName().equals(linkedPair.getSourceClass())).findFirst().orElse(null);
                    linkedPair.setSourceImportanceIndex((pairWithIndex != null) ? pairWithIndex.getImportanceIndex() : 0);
                });
            }
        });
    }

    @Nonnull
    protected List<SchemaExtractorPropertyLinkedClassInfo> determinePrincipalClasses(@Nonnull Schema schema,
                                                                                     @Nonnull SchemaExtractorPropertyNodeInfo property,
                                                                                     @Nonnull List<SchemaExtractorPropertyLinkedClassInfo> propertyLinkedClassesSorted,
                                                                                     @Nonnull List<SchemaClass> classes,
                                                                                     @Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses,
                                                                                     @Nonnull SchemaExtractorRequestDto request,
                                                                                     @Nonnull LinkedClassType linkedClassType,
                                                                                     @Nullable SchemaExtractorClassNodeInfo sourceClass,
                                                                                     @Nullable SchemaExtractorClassNodeInfo targetClass,
                                                                                     int totalCountOfProperties) {

        // set important indexes
        Set<String> importantClasses = new HashSet<>();
        int index = 1;
        for (SchemaExtractorPropertyLinkedClassInfo currentClass : propertyLinkedClassesSorted) {

            // skip owl:Thing and rdf:Resource
            if (OWL_RDF_TOP_LEVEL_RESOURCES.contains(currentClass.getClassName())) {
                currentClass.setImportanceIndex(0);
                continue;
            }

            // add the first real class as important
            if (importantClasses.isEmpty()) {
                importantClasses.add(currentClass.getClassName());
                currentClass.setImportanceIndex(index++);
                continue;
            }

            // check whether processed classes include the current class any subclass or superclass
            boolean isIncludedSubclassOrSuperClass = false;
            for (String includedClass : importantClasses) {
                boolean isIncludedSubClass = isClassAccessibleFromSuperclasses(includedClass, currentClass.getClassName(), classes);
                boolean isIncludedSuperClass = isClassAccessibleFromSubclasses(includedClass, currentClass.getClassName(), classes);
                if (isIncludedSubClass || isIncludedSuperClass) {
                    isIncludedSubclassOrSuperClass = true;
                    break;
                }
            }
            if (isIncludedSubclassOrSuperClass) {
                currentClass.setImportanceIndex(0);
                continue;
            }

            // check whether there is partial intersection and if yes - check case by case
            if (graphOfClasses.get(currentClass.getClassName()) != null) {
                List<SchemaExtractorIntersectionClassDto> currentClassNeighbors = graphOfClasses.get(currentClass.getClassName()).getNeighbors();
                List<String> includedClassesToCheckWith = sortNeighborsByTripleCountDsc(currentClassNeighbors, graphOfClasses).stream()
                        .map(SchemaExtractorIntersectionClassDto::getClassName).filter(importantClasses::contains).collect(Collectors.toList());

                // if there is no intersection, set importance index > 0
                if (includedClassesToCheckWith.isEmpty()) {
                    currentClass.setImportanceIndex(index++);
                    importantClasses.add(currentClass.getClassName());
                    continue;
                }

                // if the selected important indexes mode is ClassCoverage then do not check detailed combinations
                if (SchemaExtractorRequestDto.ImportantIndexesMode.classCoverage.equals(request.getCalculateImportanceIndexes())) {
                    currentClass.setImportanceIndex(index++);
                    importantClasses.add(currentClass.getClassName());
                    continue;
                }

                boolean needToInclude;
                if (SchemaExtractorRequestDto.ImportantIndexesMode.basic.equals(request.getCalculateImportanceIndexes())) {
                    // Basic mode: check intersecting important classes one by one
                    // the current class is not important, if all its property ends are already included in some single important class
                    needToInclude = true;
                    for (String includedClass : includedClassesToCheckWith) {
                        needToInclude = checkNewPrincipalClass(schema, property, currentClass, Collections.singletonList(includedClass), classes, request,
                                linkedClassType, sourceClass, targetClass, totalCountOfProperties);
                        if (!needToInclude) {
                            break;
                        }
                    }
                } else {
                    // UnionBased mode: check whether the property ends are included in the union of intersecting important classes
                    needToInclude = checkNewPrincipalClass(schema, property, currentClass, includedClassesToCheckWith, classes, request,
                            linkedClassType, sourceClass, targetClass, totalCountOfProperties);
                }

                if (needToInclude) {
                    currentClass.setImportanceIndex(index++);
                    importantClasses.add(currentClass.getClassName());
                } else {
                    currentClass.setImportanceIndex(0);
                }
            }
        }

        return propertyLinkedClassesSorted;
    }

    protected boolean checkNewPrincipalClass(@Nonnull Schema schema, @Nonnull SchemaExtractorPropertyNodeInfo property,
                                             @Nonnull SchemaExtractorPropertyLinkedClassInfo currentClass, @Nonnull List<String> existingClasses,
                                             @Nonnull List<SchemaClass> classes, @Nonnull SchemaExtractorRequestDto request,
                                             @Nonnull LinkedClassType linkedClassType,
                                             @Nullable SchemaExtractorClassNodeInfo sourceClass, @Nullable SchemaExtractorClassNodeInfo targetClass,
                                             int totalCountOfProperties) {
        currentClass.setPrincipalWitnessClassificationProperty(null);
        currentClass.setPrincipalWitnessClasses(null);
        boolean isPrincipal = false;
        switch (linkedClassType) {
            case SOURCE:
                isPrincipal = checkNewPrincipalSourceClass(schema, property.getPropertyName(), currentClass, existingClasses, classes, request, totalCountOfProperties);
                break;
            case TARGET:
                isPrincipal = checkNewPrincipalTargetClass(schema, property.getPropertyName(), currentClass, existingClasses, classes, request, totalCountOfProperties);
                break;
            case PAIR_SOURCE:
                if (sourceClass != null && StringUtils.isNotEmpty(sourceClass.getClassName())) {
                    isPrincipal = checkNewPrincipalTargetClassForSource(schema, property.getPropertyName(), sourceClass, currentClass, existingClasses, classes, request, totalCountOfProperties);
                }
                break;
            case PAIR_TARGET:
                if (targetClass != null && StringUtils.isNotEmpty(targetClass.getClassName())) {
                    isPrincipal = checkNewPrincipalSourceClassForTarget(schema, property.getPropertyName(), targetClass, currentClass, existingClasses, classes, request, totalCountOfProperties);
                }
                break;
            default:
                break;
        }
        // a subject / object of the current class outside of the compared classes: none of them is the domain / range
        retractDomainRangeEstimates(schema, property, currentClass, linkedClassType, sourceClass, targetClass);
        return isPrincipal;
    }

    protected boolean checkNewPrincipalSourceClass(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorPropertyLinkedClassInfo newSourceClass,
                                                   @Nonnull List<String> existingClasses,
                                                   @Nonnull List<SchemaClass> classes, @Nonnull SchemaExtractorRequestDto request,
                                                   int totalCountOfProperties) {
        boolean isPrincipalSource = false;

        // check the first 5 classes with the highest triple count
        List<String> classesForCustomFilter = existingClasses.size() <= 5 ? Collections.unmodifiableList(existingClasses) : Collections.unmodifiableList(existingClasses.subList(0, 5));
        for (String classificationProperty : request.getMainClassificationProperties()) {
            List<String> comparedClasses = classesForCustomFilter;
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_SOURCE.name()), CHECK_PRINCIPAL_SOURCE)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, newSourceClass.getClassName(), newSourceClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, newSourceClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);

            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                        propertyName, null, queryBuilder);
            }
            // if the query fails, check additionally only the first biggest class from the list (if the list had more than one class)
            if (queryResponse.hasErrors() && classesForCustomFilter.size() > 1) {
                comparedClasses = Collections.unmodifiableList(existingClasses.subList(0, 1));
                queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_SOURCE.name()), CHECK_PRINCIPAL_SOURCE)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, newSourceClass.getClassName(), newSourceClass.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, newSourceClass.getClassificationProperty())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                            propertyName, null, queryBuilder);
                }
            }
            // a found instance outside of the compared classes: the witness against their domain / range estimates (see retractDomainRangeEstimates)
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                newSourceClass.setPrincipalWitnessClassificationProperty(classificationProperty);
                newSourceClass.setPrincipalWitnessClasses(comparedClasses);
            }
            isPrincipalSource = queryResponse.hasErrors() || !queryResponse.getResults().isEmpty();
            if (isTrue(isPrincipalSource)) break;
        }
        return isPrincipalSource;
    }

    protected boolean checkNewPrincipalTargetClass(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorPropertyLinkedClassInfo newTargetClass,
                                                   @Nonnull List<String> existingClasses,
                                                   @Nonnull List<SchemaClass> classes, @Nonnull SchemaExtractorRequestDto request,
                                                   int totalCountOfProperties) {
        boolean isPrincipalTarget = false;
        // check the first 5 classes with the highest triple count
        List<String> classesForCustomFilter = existingClasses.size() <= 5 ? Collections.unmodifiableList(existingClasses) : Collections.unmodifiableList(existingClasses.subList(0, 5));
        for (String classificationProperty : request.getMainClassificationProperties()) {
            List<String> comparedClasses = classesForCustomFilter;
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_TARGET.name()), CHECK_PRINCIPAL_TARGET)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, newTargetClass.getClassName(), newTargetClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, newTargetClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);

            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                        propertyName, null, queryBuilder);
            }
            // if the query fails, check additionally only the first biggest class from the list (if the list had more than one class)
            if (queryResponse.hasErrors() && classesForCustomFilter.size() > 1) {
                comparedClasses = Collections.unmodifiableList(existingClasses.subList(0, 1));
                queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_TARGET.name()), CHECK_PRINCIPAL_TARGET)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, newTargetClass.getClassName(), newTargetClass.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, newTargetClass.getClassificationProperty())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                            propertyName, null, queryBuilder);
                }
            }
            // a found instance outside of the compared classes: the witness against their domain / range estimates (see retractDomainRangeEstimates)
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                newTargetClass.setPrincipalWitnessClassificationProperty(classificationProperty);
                newTargetClass.setPrincipalWitnessClasses(comparedClasses);
            }
            isPrincipalTarget = queryResponse.hasErrors() || !queryResponse.getResults().isEmpty();
            if (isTrue(isPrincipalTarget)) break;
        }
        return isPrincipalTarget;
    }

    protected boolean checkNewPrincipalTargetClassForSource(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorClassNodeInfo sourceClass,
                                                            @Nonnull SchemaExtractorPropertyLinkedClassInfo newTargetClass,
                                                            @Nonnull List<String> existingClasses, @Nonnull List<SchemaClass> classes, @Nonnull SchemaExtractorRequestDto request,
                                                            int totalCountOfProperties) {
        boolean isPrincipalTarget = false;
        // check the first 5 classes with the highest triple count
        List<String> classesForCustomFilter = existingClasses.size() <= 5 ? Collections.unmodifiableList(existingClasses) : Collections.unmodifiableList(existingClasses.subList(0, 5));
        for (String classificationProperty : request.getMainClassificationProperties()) {
            List<String> comparedClasses = classesForCustomFilter;
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_TARGET_FOR_SOURCE.name()), CHECK_PRINCIPAL_TARGET_FOR_SOURCE)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, newTargetClass.getClassName(), newTargetClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, sourceClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, newTargetClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);

            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                        propertyName, null, queryBuilder);
            }
            // if the query fails, check additionally only the first biggest class from the list (if the list had more than one class)
            if (queryResponse.hasErrors() && classesForCustomFilter.size() > 1) {
                comparedClasses = Collections.unmodifiableList(existingClasses.subList(0, 1));
                queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_TARGET_FOR_SOURCE.name()), CHECK_PRINCIPAL_TARGET_FOR_SOURCE)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, sourceClass.getClassName(), sourceClass.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, newTargetClass.getClassName(), newTargetClass.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, sourceClass.getClassificationProperty())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, newTargetClass.getClassificationProperty())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);

                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                            propertyName, null, queryBuilder);
                }
            }
            // a found instance outside of the compared classes: the witness against their domain / range estimates (see retractDomainRangeEstimates)
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                newTargetClass.setPrincipalWitnessClassificationProperty(classificationProperty);
                newTargetClass.setPrincipalWitnessClasses(comparedClasses);
            }
            isPrincipalTarget = queryResponse.hasErrors() || !queryResponse.getResults().isEmpty();
            if (isTrue(isPrincipalTarget)) break;
        }
        return isPrincipalTarget;
    }

    protected boolean checkNewPrincipalSourceClassForTarget(@Nonnull Schema schema, @Nonnull String propertyName, @Nonnull SchemaExtractorClassNodeInfo targetClass,
                                                            @Nonnull SchemaExtractorPropertyLinkedClassInfo newSourceClass,
                                                            @Nonnull List<String> existingClasses, @Nonnull List<SchemaClass> classes, @Nonnull SchemaExtractorRequestDto request,
                                                            int totalCountOfProperties) {
        boolean isPrincipalSource = false;
        // check the first 5 classes with the highest triple count
        List<String> classesForCustomFilter = existingClasses.size() <= 5 ? Collections.unmodifiableList(existingClasses) : Collections.unmodifiableList(existingClasses.subList(0, 5));
        for (String classificationProperty : request.getMainClassificationProperties()) {
            List<String> comparedClasses = classesForCustomFilter;
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_SOURCE_FOR_TARGET.name()), CHECK_PRINCIPAL_SOURCE_FOR_TARGET)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, newSourceClass.getClassName(), newSourceClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, newSourceClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, targetClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);

            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                        propertyName, null, queryBuilder);
            }
            // if the query fails, check additionally only the first biggest class from the list (if the list had more than one class)
            if (queryResponse.hasErrors() && classesForCustomFilter.size() > 1) {
                comparedClasses = Collections.unmodifiableList(existingClasses.subList(0, 1));
                queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_PRINCIPAL_SOURCE_FOR_TARGET.name()), CHECK_PRINCIPAL_SOURCE_FOR_TARGET)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, newSourceClass.getClassName(), newSourceClass.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_TARGET_FULL, targetClass.getClassName(), targetClass.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_SOURCE, newSourceClass.getClassificationProperty())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_FOR_TARGET, targetClass.getClassificationProperty())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_OTHER, classificationProperty)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, propertyName, false)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildCustomFilterToCheckPrincipalClass(comparedClasses, classes));
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.IMPORTANCE_INDEX,
                            propertyName, null, queryBuilder);
                }
            }
            // a found instance outside of the compared classes: the witness against their domain / range estimates (see retractDomainRangeEstimates)
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                newSourceClass.setPrincipalWitnessClassificationProperty(classificationProperty);
                newSourceClass.setPrincipalWitnessClasses(comparedClasses);
            }
            isPrincipalSource = queryResponse.hasErrors() || !queryResponse.getResults().isEmpty();
            if (isTrue(isPrincipalSource)) break;
        }
        return isPrincipalSource;
    }

    protected String buildCustomFilterToCheckPrincipalClass(@Nonnull List<String> existingClasses, @Nonnull List<SchemaClass> classes) {
        StringBuilder customFilter = new StringBuilder(StringUtils.EMPTY);
        for (int i = 0; i < existingClasses.size(); i++) {
            SchemaClass clazz = findClass(classes, existingClasses.get(i));
            if (clazz == null) {
                continue;
            }
            if (customFilter.length() > 0) {
                customFilter.append(" || ");
            }
            if (clazz.getIsLiteral()) {
                customFilter.append("str(?cc)=\"").append(clazz.getLocalName()).append("\"");
            } else {
                customFilter.append("?cc=<").append(clazz.getFullName()).append(">");
            }
        }
        return customFilter.toString();
    }

    protected String buildValuesClause(@Nonnull Set<String> values, @Nonnull String param) {
        StringBuilder valuesClause = new StringBuilder("VALUES ?").append(param).append(" { ");
        values.forEach(value -> valuesClause.append("<").append(value).append(">").append(" "));
        valuesClause.append("} ");
        return valuesClause.toString();
    }

    protected void formatProperties(@Nonnull Map<String, SchemaExtractorPropertyNodeInfo> properties, @Nonnull Schema schema) {
        for (Map.Entry<String, SchemaExtractorPropertyNodeInfo> p : properties.entrySet()) {

            SchemaExtractorPropertyNodeInfo propertyData = p.getValue();
            SchemaProperty property = new SchemaProperty();
            setLocalNameAndNamespace(p.getKey(), property);
            property.setMaxCardinality(propertyData.getMaxCardinality());
            property.setMaxCardinalityAssertionSize(propertyData.getMaxCardinalityAssertionSize());
            property.setMaxInverseCardinality(propertyData.getMaxInverseCardinality());
            property.setMaxInverseCardinalityAssertionSize(propertyData.getMaxInverseCardinalityAssertionSize());
            property.setTripleCount(propertyData.getTripleCount());
            property.setDistinctTriples(propertyData.getDistinctTriples());
            if (propertyData.getDataTripleCount() != null && propertyData.getDataTripleCount() != -1) {
                property.setDataTripleCount(propertyData.getDataTripleCount());
            }
            if (propertyData.getObjectTripleCount() != null && propertyData.getObjectTripleCount() != -1) {
                property.setObjectTripleCount(propertyData.getObjectTripleCount());
            }
            property.setObjectTripleRatio(propertyData.getObjectTripleRatio());
            property.setBlankNodeObjects(propertyData.getBlankNodeObjects());
            property.setBlankNodeSubjects(propertyData.getBlankNodeSubjects());
            property.setDistinctSubjectsCount(propertyData.getDistinctSubjectsCount());
            property.setDistinctObjectsCount(propertyData.getDistinctObjectsCount());
            property.setClosedSource(propertyData.getIsClosedSource());
            property.setClosedSourceAssertedSize(propertyData.getClosedSourceAssertedSize());
            property.setClosedTarget(propertyData.getIsClosedTarget());
            property.setClosedTargetAssertedSize(propertyData.getClosedTargetAssertedSize());
            property.setSourceClassesOK(propertyData.getSourceClassesOK());
            property.setTargetClassesOK(propertyData.getTargetClassesOK());
            property.setHasFollowersOK(propertyData.getHasFollowersOK());
            property.setHasOutgoingPropertiesOK(propertyData.getHasOutgoingPropertiesOK());
            property.setHasIncomingPropertiesOK(propertyData.getHasIncomingPropertiesOK());
            property.setOutgoingLimit(propertyData.getOutgoingLimit());
            property.setIncomingLimit(propertyData.getIncomingLimit());
            property.setFollowersLimit(propertyData.getFollowersLimit());
            property.getDataTypes().addAll(convertInternalDataTypesToApiDto(propertyData.getDataTypes()));
            property.getSourceClasses().addAll(convertInternalDtoToApiDto(propertyData.getSourceClasses()));
            property.getTargetClasses().addAll(convertInternalDtoToApiDto(propertyData.getTargetClasses()));
            propertyData.getSourceAndTargetPairs().forEach(pair -> {
                if (isFalse(isDuplicatePair(property.getClassPairs(), pair.getSourceClass(), pair.getTargetClass()))) {
                    property.getClassPairs().add(new ClassPair(pair.getSourceClass(), pair.getTargetClass(),
                            pair.getTripleCount(), pair.getIsPrincipalSource(), pair.getSourcePrincipalAssertedSize(), pair.getSourceImportanceIndex(),
                            pair.getIsPrincipalTarget(), pair.getTargetPrincipalAssertedSize(), pair.getTargetImportanceIndex(), pair.getIsAssumed()));
                }
            });
            property.getFollowers().addAll(convertInternalLinkedPropertyToApiDto(propertyData.getFollowers()));
            property.getOutgoingProperties().addAll(convertInternalLinkedPropertyToApiDto(propertyData.getOutgoingProperties()));
            property.getIncomingProperties().addAll(convertInternalLinkedPropertyToApiDto(propertyData.getIncomingProperties()));

            schema.getProperties().add(property);
        }
    }

    protected List<SchemaPropertyLinkedClassDetails> convertInternalDtoToApiDto(@Nonnull List<SchemaExtractorClassNodeInfo> internalDtos) {
        List<SchemaPropertyLinkedClassDetails> linkedClasses = new ArrayList<>();
        for (SchemaExtractorClassNodeInfo internalDto : internalDtos) {
            SchemaPropertyLinkedClassDetails details = new SchemaPropertyLinkedClassDetails(
                    internalDto.getClassName(),
                    internalDto.getTripleCount(), internalDto.getTripleCountBase(), internalDto.getDataTripleCount(), internalDto.getObjectTripleCount(),
                    internalDto.getDistinctSubjectsCount(), internalDto.getDistinctObjectsCount(),
                    internalDto.getIsClosedSource(), internalDto.getClosedSourceAssertedSize(), internalDto.getIsClosedTarget(), internalDto.getClosedTargetAssertedSize(),
                    internalDto.getIsPrincipal(), internalDto.getPrincipalAssertedSize(),
                    internalDto.getMinCardinality(), internalDto.getMinCardinalityAssertionSize(), internalDto.getMaxCardinality(), internalDto.getMaxCardinalityAssertionSize(),
                    internalDto.getMinInverseCardinality(), internalDto.getMinInverseCardinalityAssertionSize(), internalDto.getMaxInverseCardinality(), internalDto.getMaxInverseCardinalityAssertionSize(),
                    internalDto.getImportanceIndex(), internalDto.getDataTypes());
            details.setObjectTripleRatio(internalDto.getObjectTripleRatio());
            details.setCountBaseSampleByProperty(internalDto.getCountBaseSampleByProperty());
            details.setTripleCountEstimated(internalDto.getTripleCountEstimated());
            linkedClasses.add(details);
        }
        return sortPropertyLinkedClassesByImportanceIndexAndTripleCount(linkedClasses);
    }

    protected List<DataType> convertInternalDataTypesToApiDto(@Nonnull List<SchemaExtractorDataTypeInfo> internalDtos) {
        return internalDtos.stream()
                .map(internalDto -> new DataType(
                        internalDto.getDataType(), internalDto.getTripleCount(), internalDto.getTripleCountBase())).
                collect(Collectors.toList());
    }

    protected List<SchemaPropertyLinkedPropertyDetails> convertInternalLinkedPropertyToApiDto(@Nonnull List<SchemaExtractorPropertyRelatedPropertyInfo> internalDtos) {
        return sortPropertyLinkedPropertiesByTripleCount(internalDtos).stream()
                .map(internalDto -> new SchemaPropertyLinkedPropertyDetails(
                        internalDto.getPropertyName(), internalDto.getTripleCount(), internalDto.getTripleCountBase())).
                collect(Collectors.toList());
    }

    protected void buildInstanceNamespaces(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema) {
        if (SchemaExtractorRequestDto.InstanceNamespacesMode.no.equals(request.getCalculateInstanceNamespaces())) {
            return;
        }
        if (SchemaExtractorRequestDto.InstanceNamespacesMode.overview.equals(request.getCalculateInstanceNamespaces())) {
            buildInstanceNamespacesWithOverviewMode(request, schema);
            return;
        }
        if (SchemaExtractorRequestDto.InstanceNamespacesMode.detailed.equals(request.getCalculateInstanceNamespaces())) {
            buildInstanceNamespacesWithDetailedMode(request, schema);
        }
    }

    protected void buildInstanceNamespacesWithOverviewMode(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema) {

        // find instance namespaces for classes with limit
        for (SchemaClass clazz : schema.getClasses()) {
            List<InstanceNamespace> instanceNamespaces = new ArrayList<>();
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INSTANCE_NAMESPACES_FOR_CLASS_WITH_LIMIT.name()), FIND_INSTANCE_NAMESPACES_FOR_CLASS_WITH_LIMIT)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, clazz.getFullName(), clazz.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, request.getSampleLimitForInstanceNamespacesCalculation().toString());
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.INSTANCE_NAMESPACES,
                        clazz.getFullName(), null, queryBuilder);
            }
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                queryResponse.getResults().forEach(queryResult -> {
                    String instanceNamespace = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_NAMESPACE);
                    if (StringUtils.isNotEmpty(instanceNamespace)) {
                        Long count = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_NAMESPACE_COUNT));
                        instanceNamespaces.add(new InstanceNamespace(instanceNamespace, count, request.getSampleLimitForInstanceNamespacesCalculation()));
                    }
                });
            }
            clazz.getInstanceNamespaces().addAll(instanceNamespaces);
        }

        // find instance namespaces for property subjects and objects
        for (SchemaProperty property : schema.getProperties()) {

            List<InstanceNamespace> subjectInstanceNamespaces = new ArrayList<>();
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_SUBJECTS_WITH_LIMIT.name()), FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_SUBJECTS_WITH_LIMIT)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getFullName(), false)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, request.getSampleLimitForInstanceNamespacesCalculation().toString());
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.INSTANCE_NAMESPACES,
                        property.getFullName(), null, queryBuilder);
            }
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                queryResponse.getResults().forEach(queryResult -> {
                    String instanceNamespace = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_NAMESPACE);
                    if (StringUtils.isNotEmpty(instanceNamespace)) {
                        Long count = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_NAMESPACE_COUNT));
                        subjectInstanceNamespaces.add(new InstanceNamespace(instanceNamespace, count, request.getSampleLimitForInstanceNamespacesCalculation()));
                    }
                });
            }
            property.getSubjectInstanceNamespaces().addAll(subjectInstanceNamespaces);

            List<InstanceNamespace> objectInstanceNamespaces = new ArrayList<>();
            queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_OBJECTS_WITH_LIMIT.name()), FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_OBJECTS_WITH_LIMIT)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getFullName(), false)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_LIMIT, request.getSampleLimitForInstanceNamespacesCalculation().toString());
            queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.INSTANCE_NAMESPACES,
                        property.getFullName(), null, queryBuilder);
            }
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                queryResponse.getResults().forEach(queryResult -> {
                    String instanceNamespace = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_NAMESPACE);
                    if (StringUtils.isNotEmpty(instanceNamespace)) {
                        Long count = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_NAMESPACE_COUNT));
                        objectInstanceNamespaces.add(new InstanceNamespace(instanceNamespace, count, request.getSampleLimitForInstanceNamespacesCalculation()));
                    }
                });
            }
            property.getObjectInstanceNamespaces().addAll(objectInstanceNamespaces);
        }
    }

    protected void buildInstanceNamespacesWithDetailedMode(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema) {

        // find instance namespaces for classes
        for (SchemaClass clazz : schema.getClasses()) {
            List<InstanceNamespace> instanceNamespaces = new ArrayList<>();
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INSTANCE_NAMESPACES_FOR_CLASS.name()), FIND_INSTANCE_NAMESPACES_FOR_CLASS)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, clazz.getFullName(), clazz.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY, clazz.getClassificationProperty());
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.INSTANCE_NAMESPACES,
                        clazz.getFullName(), null, queryBuilder);
            }
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                queryResponse.getResults().forEach(queryResult -> {
                    String instanceNamespace = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_NAMESPACE);
                    if (StringUtils.isNotEmpty(instanceNamespace)) {
                        Long count = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_NAMESPACE_COUNT));
                        instanceNamespaces.add(new InstanceNamespace(instanceNamespace, count));
                    }
                });
            }
            clazz.getInstanceNamespaces().addAll(instanceNamespaces);
        }

        // find instance namespaces for property subjects and objects
        for (SchemaProperty property : schema.getProperties()) {

            List<InstanceNamespace> subjectInstanceNamespaces = new ArrayList<>();
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_SUBJECTS.name()), FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_SUBJECTS)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getFullName(), false);
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.INSTANCE_NAMESPACES,
                        property.getFullName(), null, queryBuilder);
            }
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                queryResponse.getResults().forEach(queryResult -> {
                    String instanceNamespace = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_NAMESPACE);
                    if (StringUtils.isNotEmpty(instanceNamespace)) {
                        Long count = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_NAMESPACE_COUNT));
                        subjectInstanceNamespaces.add(new InstanceNamespace(instanceNamespace, count));
                    }
                });
            }
            property.getSubjectInstanceNamespaces().addAll(subjectInstanceNamespaces);

            List<InstanceNamespace> objectInstanceNamespaces = new ArrayList<>();
            queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_OBJECTS.name()), FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_OBJECTS)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_PROPERTY_FULL, property.getFullName(), false);
            queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.INSTANCE_NAMESPACES,
                        property.getFullName(), null, queryBuilder);
            }
            if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                queryResponse.getResults().forEach(queryResult -> {
                    String instanceNamespace = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_NAMESPACE);
                    if (StringUtils.isNotEmpty(instanceNamespace)) {
                        Long count = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_NAMESPACE_COUNT));
                        objectInstanceNamespaces.add(new InstanceNamespace(instanceNamespace, count));
                    }
                });
            }
            property.getObjectInstanceNamespaces().addAll(objectInstanceNamespaces);
        }
    }

    protected void buildPrefixMap(@Nonnull SchemaExtractorRequestDto request, @Nonnull Map<String, String> prefixMap) {
        // collect namespace-prefix defined in the request and in the global config file; prefixes from the request override the system file
        if (request.getPredefinedNamespaces() != null && request.getPredefinedNamespaces().getNamespaceItems() != null) {
            request.getPredefinedNamespaces().getNamespaceItems().forEach(namespaceItem -> prefixMap.put(namespaceItem.getNamespace(), namespaceItem.getPrefix()));
        }
        FileInputStream inputStream = null;
        try {
            inputStream = new FileInputStream(SchemaConstants.GLOBAL_NAMESPACE_PATH);
            SchemaExtractorPredefinedNamespaces globalNamespaces = objectConversionService.getObjectFromJsonStream(inputStream, SchemaExtractorPredefinedNamespaces.class);
            if (globalNamespaces != null && globalNamespaces.getNamespaceItems() != null) {
                globalNamespaces.getNamespaceItems().forEach(namespaceItem -> {
                    if (!prefixMap.containsKey(namespaceItem.getNamespace())) {
                        prefixMap.put(namespaceItem.getNamespace(), namespaceItem.getPrefix());
                    }
                });
            }
        } catch (IOException e) {
            log.error("Cannot read namespaces from the system configuration: namespaces.json file was not found or was incorrectly formatted. The namespaces will be auto generated from the given schema");
        } finally {
            try {
                if (inputStream != null) {
                    inputStream.close();
                }
            } catch (IOException e) {
                log.error("Cannot close input stream when reading from " + GLOBAL_NAMESPACE_PATH);
            }
        }
    }

    protected void buildNamespaceMap(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, String> prefixMap) {
        // 1. collect all namespaces used in the schema
        Set<String> orderedSchemaNamespaces = getAllSchemaNamespacesOrderedByUsageCount(request, schema);

        // 2. print all used namespaces in the schema using prefixes from the request or global file
        int defaultNamespaceIndex = 0;
        int autoGeneratedIndex = 1;
        for (String schemaNamespace : orderedSchemaNamespaces) {
            if (defaultNamespaceIndex == 0) {
                schema.setDefaultNamespace(schemaNamespace);
                schema.getPrefixes().add(new NamespacePrefixEntry(SchemaConstants.DEFAULT_NAMESPACE_PREFIX, schemaNamespace));
                defaultNamespaceIndex++;
            } else {
                if (prefixMap.containsKey(schemaNamespace)) {
                    schema.getPrefixes().add(new NamespacePrefixEntry(prefixMap.get(schemaNamespace), schemaNamespace));
                } else {
                    schema.getPrefixes().add(new NamespacePrefixEntry(SchemaConstants.DEFAULT_NAMESPACE_PREFIX_AUTO + autoGeneratedIndex, schemaNamespace));
                    autoGeneratedIndex++;
                }
            }
        }
    }

    @Nonnull
    protected Set<String> getAllSchemaNamespacesOrderedByUsageCount(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema) {
        Map<String, Long> namespacesWithCounts = new HashMap<>();

        // get all schema class and property namespaces
        for (SchemaClass item : schema.getClasses()) {
            if (StringUtils.isNotEmpty(item.getNamespace())) {
                namespacesWithCounts.merge(item.getNamespace(), 1L, Long::sum);
            }
            item.getInstanceNamespaces().forEach(
                    namespace -> namespacesWithCounts.merge(namespace.getNamespace(), namespace.getCount(), Long::sum));
        }

        for (SchemaProperty item : schema.getProperties()) {
            if (StringUtils.isNotEmpty(item.getNamespace())) {
                namespacesWithCounts.merge(item.getNamespace(), 1L, Long::sum);
            }
            item.getSubjectInstanceNamespaces().forEach(
                    namespace -> namespacesWithCounts.merge(namespace.getNamespace(), namespace.getCount(), Long::sum));
            item.getObjectInstanceNamespaces().forEach(
                    namespace -> namespacesWithCounts.merge(namespace.getNamespace(), namespace.getCount(), Long::sum));
        }

        // order all class and property namespaces by usage count
        Set<String> orderedNamespaces = new LinkedHashSet<>();
        namespacesWithCounts.entrySet().stream()
                .sorted(Map.Entry.comparingByValue(Comparator.reverseOrder()))
                .forEach(entry -> orderedNamespaces.add(entry.getKey()));

        return orderedNamespaces;
    }

    protected void setLocalNameAndNamespace(@Nonnull String fullName, @Nonnull SchemaElement entity) {
        String localName = fullName;
        String namespace = "";

        int localNameIndex = fullName.lastIndexOf("#");
        if (localNameIndex == -1) {
            localNameIndex = fullName.lastIndexOf("/");
        }
        if (localNameIndex != -1) {
            localName = fullName.substring(localNameIndex + 1);
            namespace = fullName.substring(0, localNameIndex + 1);
        }

        entity.setLocalName(localName);
        entity.setFullName(fullName);
        entity.setNamespace(namespace);
    }

    protected boolean isDuplicatePair(@Nonnull List<ClassPair> pairs, @Nullable String source, @Nullable String target) {
        return pairs.stream().anyMatch(p -> p != null
                && ((p.getSourceClass() == null && source == null) || (p.getSourceClass() != null && p.getSourceClass().equals(source)))
                && ((p.getTargetClass() == null && target == null) || (p.getTargetClass() != null && p.getTargetClass().equals(target)))
        );
    }

    protected void findIntersectionClassesAndUpdateClassNeighbors(@Nonnull Schema schema, @Nonnull List<SchemaClass> classes,
                                                                  @Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses, @Nonnull SchemaExtractorRequestDto request,
                                                                  boolean allClassesHaveDistinctCounts) {
        QueryResponse queryResponse;
        // order classes by instance count ascending
        List<SchemaClass> sortedClasses = sortClassesByTripleCountAsc(classes);
        Map<String, List<String>> processedClasses = new HashMap<>();

        SchemaExtractorQueries intersectionQuery = FIND_INTERSECTION_CLASSES_FOR_KNOWN_CLASS;
        SchemaExtractorQueries checkQuery = CHECK_CLASS_INTERSECTION;
        if (SchemaExtractorRequestDto.DistinctQueryMode.yes.equals(request.getExactCountCalculations()) || allClassesHaveDistinctCounts) {
            intersectionQuery = FIND_INTERSECTION_CLASSES_FOR_KNOWN_CLASS_DISTINCT;
            checkQuery = CHECK_CLASS_INTERSECTION_DISTINCT;
        }

        for (SchemaClass classA : sortedClasses) {
            boolean hasErrors = false;
            for (String classificationProperty : request.getPrincipalClassificationProperties()) {
                SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(intersectionQuery.name()), intersectionQuery)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_SOURCE_FULL, classA.getFullName(), classA.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_A, classA.getClassificationProperty())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_B, classificationProperty);
                if (!request.getIncludedClasses().isEmpty()) {
                    queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES,
                            buildValuesClause(classes.stream().map(SchemaClass::getFullName).collect(Collectors.toSet()), SPARQL_QUERY_BINDING_NAME_CLASS_B));
                } else {
                    queryBuilder.withContextParam(SPARQL_QUERY_BINDING_NAME_VALUES, StringUtils.EMPTY);
                }
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, NOTE,
                            intersectionQuery == FIND_INTERSECTION_CLASSES_FOR_KNOWN_CLASS_DISTINCT
                                    ? SchemaExtractorMessage.FunctionalityType.DISTINCT : SchemaExtractorMessage.FunctionalityType.STRUCT,
                            classA.getFullName(), null, queryBuilder);
                }
                if (!queryResponse.hasErrors() && !queryResponse.getResults().isEmpty()) {
                    updateGraphOfClassesWithNeighbors(schema, classA.getFullName(), queryResponse.getResults(), graphOfClasses, request);
                    queryResponse.getResults().clear();
                    hasErrors = false;
                    break;
                }
                if (isFalse(hasErrors)) {
                    hasErrors = queryResponse.hasErrors();
                }
            }
            if (isFalse(hasErrors)) {
                updateProcessedClasses(processedClasses, classA, null);
            }

            if (hasErrors) {
                for (SchemaClass classB : sortedClasses) {
                    // skip the same class
                    if (classA.getFullName().equals(classB.getFullName())) continue;
                    // skip the class which was already successfully processed from the opposite direction
                    if (processedClasses.containsKey(classB.getFullName())) {
                        if (processedClasses.get(classB.getFullName()) == null || processedClasses.get(classB.getFullName()).contains(classA.getFullName())) {
                            continue;
                        }
                    }
                    if (isNotExcludedResource(classB.getFullName(), request.getExcludedNamespaces())
                            && (isNotFalse(classA.getPropertiesInSchema()) || isNotFalse(classB.getPropertiesInSchema()))) {
                        SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_CLASS_INTERSECTION_PLAIN.name()), CHECK_CLASS_INTERSECTION_PLAIN)
                                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, classA.getFullName(), classA.getIsLiteral())
                                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_B_FULL, classB.getFullName(), classB.getIsLiteral())
                                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_A, classA.getClassificationProperty())
                                .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_B, classB.getClassificationProperty());
                        QueryResponse checkQueryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                        if (!checkQueryResponse.hasErrors()) {
                            updateProcessedClasses(processedClasses, classA, classB);
                        } else {
                            addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT_SUB,
                                    classA.getFullName(), null, queryBuilder,
                                    "Check class intersection failed. Assume no intersection.");
                        }
                        if (!checkQueryResponse.hasErrors() && !checkQueryResponse.getResults().isEmpty()) {
                            queryBuilder = new SparqlQueryBuilder(request.getQueries().get(checkQuery.name()), checkQuery)
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, classA.getFullName(), classA.getIsLiteral())
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_B_FULL, classB.getFullName(), classB.getIsLiteral())
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_A, classA.getClassificationProperty())
                                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_B, classB.getClassificationProperty());
                            QueryResponse countQueryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                            if (!countQueryResponse.hasErrors() && !countQueryResponse.getResults().isEmpty()) {
                                Long intersectionCount = SchemaUtil.getLongValueFromString(countQueryResponse.getResults().get(0).getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                                addNeighbor(graphOfClasses, classA.getFullName(), classB.getFullName(), intersectionCount);
                            } else if (countQueryResponse.hasErrors()) {
                                addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.COUNT,
                                        classA.getFullName(), null, queryBuilder,
                                        checkQuery == CHECK_CLASS_INTERSECTION_DISTINCT ? "Check class intersection. Unable to obtain distinct statistics." : "Check class intersection. Unable to obtain statistics.");
                            }
                        }
                    }
                }
            }
        }
    }

    private void updateProcessedClasses(@Nonnull Map<String, List<String>> processedClasses, @Nonnull SchemaClass key, @Nullable SchemaClass neighbor) {
        String keyName = key.getFullName();
        if (neighbor == null) {
            processedClasses.put(keyName, null);
            return;
        }
        processedClasses.computeIfAbsent(keyName, k -> new ArrayList<>()).add(neighbor.getFullName());
    }

    private void addNeighbor(@Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses, @Nonnull String classA, @Nonnull String classB,
                             @Nonnull Long intersectionCount) {

        if (intersectionCount <= 0L) {
            return;
        }

        SchemaExtractorClassNodeInfo nodeA = graphOfClasses.get(classA);
        SchemaExtractorClassNodeInfo nodeB = graphOfClasses.get(classB);
        if (nodeA == null || nodeB == null) {
            return;
        }

        addNeighborIfAbsent(nodeA, classB, intersectionCount);
        addNeighborIfAbsent(nodeB, classA, intersectionCount);
    }

    private void addNeighborIfAbsent(@Nonnull SchemaExtractorClassNodeInfo node, @Nonnull String neighborClassName, @Nonnull Long intersectionCount) {
        boolean exists = node.getNeighbors().stream().anyMatch(n -> neighborClassName.equals(n.getClassName()));
        if (!exists) {
            node.getNeighbors().add(new SchemaExtractorIntersectionClassDto(neighborClassName, intersectionCount));
        }
    }

    protected void updateGraphOfClassesWithNeighbors(@Nonnull Schema schema, @Nonnull String sourceClass, @Nonnull List<QueryResult> queryResults,
                                                     @Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses,
                                                     @Nonnull SchemaExtractorRequestDto request) {
        Set<String> includedClasses = request.getIncludedClasses().stream().map(SchemaExtractorRequestedClassDto::getClassName).collect(Collectors.toSet());
        for (QueryResult queryResult : queryResults) {
            String classB = queryResult.getValueFullName(SchemaConstants.SPARQL_QUERY_BINDING_NAME_CLASS_B);
            if (StringUtils.isNotEmpty(classB)
                    && isNotExcludedResource(classB, request.getExcludedNamespaces())
                    && (includedClasses.isEmpty() || includedClasses.contains(classB))
                    && findClass(schema.getClasses(), classB) != null) {
                Long intersectionCount = SchemaUtil.getLongValueFromString(queryResult.getValue(SchemaConstants.SPARQL_QUERY_BINDING_NAME_INSTANCES_COUNT));
                addNeighbor(graphOfClasses, sourceClass, classB, intersectionCount);
            }
        }
    }

    @Nonnull
    protected Map<String, SchemaExtractorClassNodeInfo> sortGraphOfClassesByNeighborsSizeAsc(@Nonnull Map<String, SchemaExtractorClassNodeInfo> graphOfClasses) {
        // sort classes by neighbors size (ascending)
        return graphOfClasses.entrySet().stream()
                .sorted((o1, o2) -> {
                    Integer o1Size = o1.getValue().getNeighbors().size();
                    Integer o2Size = o2.getValue().getNeighbors().size();
                    int compareResult = o1Size.compareTo(o2Size);
                    if (compareResult != 0) {
                        return compareResult;
                    }
                    compareResult = ObjectUtils.compare(o1.getValue().getTripleCount(), o2.getValue().getTripleCount());
                    if (compareResult != 0) {
                        return compareResult;
                    } else {
                        return nullSafeStringComparator.compare(o1.getValue().getClassName(), o2.getValue().getClassName());
                    }
                })
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (e1, e2) -> e1, LinkedHashMap::new));
    }

    @Nonnull
    protected List<SchemaExtractorIntersectionClassDto> sortNeighborsByTripleCountAsc(@Nonnull List<SchemaExtractorIntersectionClassDto> neighbors,
                                                                                      @Nonnull Map<String, SchemaExtractorClassNodeInfo> classesGraph) {
        // sort class neighbors by triple count (ascending)
        return neighbors.stream()
                .sorted((o1, o2) -> {
                    SchemaExtractorClassNodeInfo class1 = classesGraph.get(o1.getClassName());
                    if (class1 == null || class1.getTripleCount() == null) return -1;
                    SchemaExtractorClassNodeInfo class2 = classesGraph.get(o2.getClassName());
                    if (class2 == null || class2.getTripleCount() == null) return 1;
                    Long neighborInstances1 = class1.getTripleCount();
                    Long neighborInstances2 = class2.getTripleCount();
                    int compareResult = neighborInstances1.compareTo(neighborInstances2);
                    if (compareResult == 0) {
                        return nullSafeStringComparator.compare(class1.getClassName(), class2.getClassName());
                    } else {
                        return compareResult;
                    }
                })
                .collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaExtractorIntersectionClassDto> sortNeighborsByTripleCountDsc(@Nonnull List<SchemaExtractorIntersectionClassDto> neighbors,
                                                                                      @Nonnull Map<String, SchemaExtractorClassNodeInfo> classesGraph) {
        // sort class neighbors by triple count (descending)
        return neighbors.stream()
                .sorted((o1, o2) -> {
                    SchemaExtractorClassNodeInfo class1 = classesGraph.get(o1.getClassName());
                    if (class1 == null || class1.getTripleCount() == null) return -1;
                    SchemaExtractorClassNodeInfo class2 = classesGraph.get(o2.getClassName());
                    if (class2 == null || class2.getTripleCount() == null) return 1;
                    Long neighborInstances1 = class1.getTripleCount();
                    Long neighborInstances2 = class2.getTripleCount();
                    int compareResult = neighborInstances2.compareTo(neighborInstances1);
                    if (compareResult == 0) {
                        return nullSafeStringComparator.compare(class1.getClassName(), class2.getClassName());
                    } else {
                        return compareResult;
                    }
                })
                .collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaClass> sortClassesByTripleCountAsc(@Nonnull List<SchemaClass> classes) {
        // sort classes by triple count (ascending)
        return classes.stream()
                .sorted((c1, c2) -> {
                    int compareResult = nullSafeLongComparator.compare(c1.getInstanceCount(), c2.getInstanceCount());
                    if (compareResult == 0) {
                        return nullSafeStringComparator.compare(c1.getFullName(), c2.getFullName());
                    } else {
                        return compareResult;
                    }
                })
                .collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaClass> sortClassesByTripleCountDesc(@Nonnull List<SchemaClass> classes, @Nonnull Map<String, SchemaExtractorClassNodeInfo> classesGraph) {
        // sort classes by triple count (descending)
        return classes.stream()
                .sorted((o1, o2) -> {
                    SchemaExtractorClassNodeInfo class1 = classesGraph.get(o1.getFullName());
                    if (class1 == null || class1.getTripleCount() == null) return -1;
                    SchemaExtractorClassNodeInfo class2 = classesGraph.get(o2.getFullName());
                    if (class2 == null || class2.getTripleCount() == null) return 1;
                    Long neighborInstances1 = class1.getTripleCount();
                    Long neighborInstances2 = class2.getTripleCount();
                    int compareResult = neighborInstances2.compareTo(neighborInstances1);
                    if (compareResult == 0) {
                        return nullSafeStringComparator.compare(o2.getFullName(), o1.getFullName());
                    } else {
                        return compareResult;
                    }
                })
                .collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaExtractorPropertyLinkedClassInfo> sortPropertyLinkedClassesByTripleCount(@Nonnull List<SchemaExtractorPropertyLinkedClassInfo> propertyLinkedClasses) {
        // sort property classes by triple count (descending) and then by total class triple count (ascending)
        return propertyLinkedClasses.stream()
                .sorted((o1, o2) -> {
                    int compareResult = o2.getPropertyTripleCount().compareTo(o1.getPropertyTripleCount());
                    if (compareResult == 0) {
                        return o1.getClassTotalTripleCount().compareTo(o2.getClassTotalTripleCount());
                    } else {
                        return compareResult;
                    }
                })
                .collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaExtractorPropertyRelatedPropertyInfo> sortPropertyLinkedPropertiesByTripleCount(@Nonnull List<SchemaExtractorPropertyRelatedPropertyInfo> propertyRelatedProperties) {
        // sort properties by triple count (descending) and then by property name (natural)
        return propertyRelatedProperties.stream()
                .sorted((o1, o2) -> {
                    Long indexA = Optional.ofNullable(o1.getTripleCount()).orElse(0L);
                    Long indexB = Optional.ofNullable(o2.getTripleCount()).orElse(0L);
                    int compareResult = indexB.compareTo(indexA);
                    if (compareResult == 0) {
                        return o1.getPropertyName().compareTo(o2.getPropertyName());
                    } else {
                        return compareResult;
                    }
                })
                .collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaPropertyLinkedClassDetails> sortPropertyLinkedClassesByImportanceIndexAndTripleCount(@Nonnull List<SchemaPropertyLinkedClassDetails> propertyLinkedClasses) {
        // sort property classes by importance index (ascending) leaving 0 as last and then by triple count (descending)
        return propertyLinkedClasses.stream()
                .sorted((o1, o2) -> {
                    int indexA = Optional.ofNullable(o1.getImportanceIndex()).orElse(0);
                    int indexB = Optional.ofNullable(o2.getImportanceIndex()).orElse(0);
                    if (indexA == indexB)
                        return Optional.ofNullable(o2.getTripleCount()).orElse(0L).compareTo(Optional.ofNullable(o1.getTripleCount()).orElse(0L));
                    if (indexA == 0) return 1;
                    if (indexB == 0) return -1;
                    return Integer.compare(indexA, indexB);
                })
                .collect(Collectors.toList());
    }

    protected void processSuperclasses(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorClassNodeInfo> classesGraph, @Nonnull List<SchemaClass> classes,
                                       @Nonnull SchemaExtractorRequestDto request) {

        for (Map.Entry<String, SchemaExtractorClassNodeInfo> entry : classesGraph.entrySet()) {

            SchemaClass currentClass = findClass(classes, entry.getKey());
            if (currentClass == null || THING_NAME.equals(currentClass.getLocalName())) {
                continue;
            }

            // sort neighbor list by triple count (ascending)
            List<SchemaExtractorIntersectionClassDto> neighbors = sortNeighborsByTripleCountAsc(entry.getValue().getNeighbors(), classesGraph);

            // find the class with the smallest number of instances but including all current instances
            findSuperClass(schema, currentClass, entry.getValue(), neighbors, classesGraph, classes, request);

        }
    }

    // Match endpoint results by the complete RDF term so classes with the same text retain their own statistics
    // (findClass also matches the local name: "Person"@en and "Person"@lv would be the same class).
    @Nullable
    private SchemaClass findClassByFullName(@Nonnull List<SchemaClass> classes, @Nullable String fullName) {
        return classes.stream().filter(clazz -> clazz.getFullName().equals(fullName)).findFirst().orElse(null);
    }

    protected SchemaClass findClass(@Nonnull List<SchemaClass> classes, @Nullable String className) {
        return classes.stream().filter(
                        schemaClass -> schemaClass.getFullName().equals(className) || schemaClass.getLocalName().equals(className))
                .findFirst().orElse(null);
    }

    protected void findSuperClass(@Nonnull Schema schema, @Nonnull SchemaClass currentClass, @Nonnull SchemaExtractorClassNodeInfo currentClassInfo,
                                  @Nonnull List<SchemaExtractorIntersectionClassDto> neighbors,
                                  @Nonnull Map<String, SchemaExtractorClassNodeInfo> classesGraph, List<SchemaClass> classes,
                                  @Nonnull SchemaExtractorRequestDto request) {

        for (SchemaExtractorIntersectionClassDto neighbor : neighbors) {
            SchemaExtractorClassNodeInfo neighborClassInfo = classesGraph.get(neighbor.getClassName());
            if (neighborClassInfo == null) {
                log.error("The Neighbor [" + neighbor + "] of the class [ " + currentClassInfo.getClassName() + " ] cannot be found in the classes list.");
                continue;
            }
            Long neighborClassTotalInstances = (neighborClassInfo.getTripleCount() != null ? neighborClassInfo.getTripleCount() : 0L);
            Long currentClassInfoTripleCount = (currentClassInfo.getTripleCount() != null ? currentClassInfo.getTripleCount() : 0L);
            if (neighborClassTotalInstances < currentClassInfoTripleCount || neighbor.getInstanceCount() < currentClassInfoTripleCount
                    || neighborClassTotalInstances < request.getMinimalAnalyzedClassSize()) {
                continue;
            }
            SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(CHECK_SUPERCLASS.name()), CHECK_SUPERCLASS)
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_A_FULL, currentClass.getFullName(), currentClass.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASS_B_FULL, neighborClassInfo.getClassName(), neighborClassInfo.getIsLiteral())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_A, currentClass.getClassificationProperty())
                    .withContextParam(SPARQL_QUERY_BINDING_NAME_CLASSIFICATION_PROPERTY_B, neighborClassInfo.getClassificationProperty());
            QueryResponse queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
            if (queryResponse.hasErrors()) {
                addExtractionMessage(schema, MESSAGE, SchemaExtractorMessage.FunctionalityType.STRUCT_SUB,
                        currentClass.getFullName(), null, queryBuilder,
                        "Check superclass failed. Assume no superclass relation.");
            }
            if (!queryResponse.getResults().isEmpty()) {
                continue;
            }
            SchemaClass superClass = findClass(classes, neighbor.getClassName());
            if (!hasCyclicDependency(currentClass, superClass, classes)) {
                currentClass.getSuperClasses().add(neighbor.getClassName());
                if (superClass != null) {
                    superClass.getSubClasses().add(currentClass.getFullName());
                }
                break;
            }
        }
    }

    protected boolean hasCyclicDependency(@Nonnull SchemaClass currentClass, @Nullable SchemaClass newClass, @Nonnull List<SchemaClass> classes) {
        if (newClass == null) {
            return false;
        }
        if (currentClass.getSuperClasses().contains(newClass.getFullName()) || currentClass.getSubClasses().contains(newClass.getFullName())) {
            return true;
        }
        return isClassAccessibleFromSuperclasses(newClass.getFullName(), currentClass.getFullName(), classes);
    }

    protected boolean isClassAccessibleFromSuperclasses(@Nonnull String currentClass, @Nonnull String neighbor, @Nonnull List<SchemaClass> classes) {
        if (currentClass.equals(neighbor)) {
            return true;
        }
        boolean accessible = false;
        SchemaClass current = findClass(classes, currentClass);
        for (String superClass : current.getSuperClasses()) {
            accessible = isClassAccessibleFromSuperclasses(superClass, neighbor, classes);
            if (accessible) {
                break;
            }
        }
        return accessible;
    }

    protected boolean isClassAccessibleFromSubclasses(@Nonnull String currentClass, @Nonnull String neighbor, @Nonnull List<SchemaClass> classes) {
        if (currentClass.equals(neighbor)) {
            return true;
        }
        boolean accessible = false;
        SchemaClass current = findClass(classes, currentClass);
        for (String subClass : current.getSubClasses()) {
            accessible = isClassAccessibleFromSubclasses(subClass, neighbor, classes);
            if (accessible) {
                break;
            }
        }
        return accessible;
    }

    // validate if all links are accessible
    // 1. order classes by instance count (descending)
    // 2. start validation with class X having max instance count
    // 3. check if all links are accessible from X
    // 4. if yes - OK, do nothing
    // 5. if no - add link to the next class which:
    //		a. has fewer instances
    //		b. includes all instances from X
    //		c. is not accessible from X
    // 6. repeat validation
    protected void updateMultipleInheritanceSuperclasses(@Nonnull Schema schema, @Nonnull Map<String, SchemaExtractorClassNodeInfo> classesGraph, @Nonnull List<SchemaClass> classes,
                                                         @Nonnull SchemaExtractorRequestDto request) {

        List<SchemaClass> sortedClasses = sortClassesByTripleCountDesc(classes, classesGraph);

        for (SchemaClass currentClass : sortedClasses) {

            // 1. exclude THING class
            if (THING_NAME.equals(currentClass.getLocalName()) || currentClass.getSuperClasses().isEmpty()) {
                continue;
            }
            if (currentClass.getSuperClasses().size() == 1) {
                SchemaClass superClass = findClass(classes, currentClass.getSuperClasses().stream().findFirst().orElse(null));
                if (superClass == null || THING_NAME.equals(superClass.getLocalName())) {
                    continue;
                }
            }

            SchemaExtractorClassNodeInfo classInfo = classesGraph.get(currentClass.getFullName());
            if (classInfo == null) {
                continue;
            }

            // 2. validate whether all neighbors are accessible
            int maxCounter = classInfo.getNeighbors().size() + 1;
            boolean accessible = validateAllNeighbors(schema, currentClass, classInfo, classes, classesGraph, request);
            while (!accessible && maxCounter != 0) {
                maxCounter--;
                accessible = validateAllNeighbors(schema, currentClass, classInfo, classes, classesGraph, request);
            }
        }
    }

    protected boolean validateAllNeighbors(@Nonnull Schema schema, @Nonnull SchemaClass currentClass, @Nonnull SchemaExtractorClassNodeInfo currentClassInfo, @Nonnull List<SchemaClass> classes,
                                           @Nonnull Map<String, SchemaExtractorClassNodeInfo> classesGraph, @Nonnull SchemaExtractorRequestDto request) {
        boolean accessible = true;
        List<SchemaExtractorIntersectionClassDto> notAccessibleNeighbors = new ArrayList<>();
        for (SchemaExtractorIntersectionClassDto neighbor : currentClassInfo.getNeighbors()) {
            SchemaClass neighborClass = findClass(classes, neighbor.getClassName());
            if (THING_NAME.equals(neighborClass.getLocalName())) {
                continue;
            }
            boolean isAccessibleSuperClass = isClassAccessibleFromSuperclasses(currentClass.getFullName(), neighbor.getClassName(), classes);
            boolean isAccessibleSubClass = isClassAccessibleFromSubclasses(currentClass.getFullName(), neighbor.getClassName(), classes);
            if (!isAccessibleSuperClass && !isAccessibleSubClass) {
                accessible = false;
                notAccessibleNeighbors.add(neighbor);
            }
        }
        if (!accessible) {
            List<SchemaExtractorIntersectionClassDto> sortedNeighbors = sortNeighborsByTripleCountAsc(notAccessibleNeighbors, classesGraph);
            findSuperClass(schema, currentClass, currentClassInfo, sortedNeighbors, classesGraph, classes, request);
        }

        return accessible;
    }

    protected boolean isNotExcludedResource(@Nullable String resourceId, @Nonnull List<String> excludedResources) {
        return StringUtils.isNotEmpty(resourceId) && excludedResources.stream().noneMatch(resourceId::startsWith);
    }

    @Nonnull
    protected List<SchemaExtractorSourceTargetInfo> findPairsWithSpecificSource(@Nonnull List<SchemaExtractorSourceTargetInfo> allPairs, @Nonnull String sourceClass) {
        return allPairs.stream().filter(pair -> sourceClass.equals(pair.getSourceClass())).collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaExtractorSourceTargetInfo> findPairsWithSpecificTarget(@Nonnull List<SchemaExtractorSourceTargetInfo> allPairs, @Nonnull String targetClass) {
        return allPairs.stream().filter(pair -> targetClass.equals(pair.getTargetClass())).collect(Collectors.toList());
    }

    @Nonnull
    protected List<SchemaExtractorPropertyLinkedClassInfo> buildAndSortPropertyLinkedClasses(@Nonnull List<SchemaExtractorClassNodeInfo> propertyLinkedClasses, @Nonnull List<SchemaClass> classes) {
        // prepare data - classes with property triple count and total class instance count
        List<SchemaExtractorPropertyLinkedClassInfo> classesForProcessing = new ArrayList<>();
        propertyLinkedClasses.forEach(linkedClass -> {
            SchemaClass schemaClass = findClass(classes, linkedClass.getClassName());
            if (schemaClass != null) {
                SchemaExtractorPropertyLinkedClassInfo newItem = new SchemaExtractorPropertyLinkedClassInfo();
                newItem.setClassName(linkedClass.getClassName());
                newItem.setClassTotalTripleCount(schemaClass.getInstanceCount());
                newItem.setPropertyTripleCount(linkedClass.getTripleCount());
                newItem.setClassificationProperty(linkedClass.getClassificationProperty());
                newItem.setIsLiteral(schemaClass.getIsLiteral());
                classesForProcessing.add(newItem);
            }
        });

        // sort property classes by triple count (descending) and then by total class triple count (ascending)
        return sortPropertyLinkedClassesByTripleCount(classesForProcessing);
    }

    protected void mapPrincipalClasses(@Nonnull List<SchemaExtractorClassNodeInfo> propertyLinkedClasses, @Nonnull List<SchemaExtractorPropertyLinkedClassInfo> principalClasses) {
        propertyLinkedClasses.forEach(linkedClass -> {
            SchemaExtractorPropertyLinkedClassInfo classInfo = principalClasses.stream()
                    .filter(c -> c.getClassName().equals(linkedClass.getClassName())).findFirst().orElse(null);
            linkedClass.setImportanceIndex((classInfo != null) ? classInfo.getImportanceIndex() : 0);
        });
    }

    @Nonnull
    protected List<SchemaExtractorPropertyLinkedClassInfo> buildAndSortPropertyPairTargets(@Nonnull List<SchemaExtractorSourceTargetInfo> propertyLinkedPairs,
                                                                                           @Nonnull List<SchemaClass> classes) {
        List<SchemaExtractorPropertyLinkedClassInfo> classesForProcessing = new ArrayList<>();
        propertyLinkedPairs.forEach(linkedPair -> {
            SchemaClass schemaClass = findClass(classes, linkedPair.getTargetClass());
            if (schemaClass != null) {
                SchemaExtractorPropertyLinkedClassInfo newItem = new SchemaExtractorPropertyLinkedClassInfo();
                newItem.setClassName(linkedPair.getTargetClass());
                newItem.setClassTotalTripleCount(schemaClass.getInstanceCount());
                newItem.setPropertyTripleCount(linkedPair.getTripleCount());
                newItem.setClassificationProperty(linkedPair.getClassificationPropertyForTarget());
                newItem.setIsLiteral(schemaClass.getIsLiteral());
                classesForProcessing.add(newItem);
            }
        });
        // sort property classes by triple count (descending) and then by total class triple count (ascending)
        return sortPropertyLinkedClassesByTripleCount(classesForProcessing);
    }

    @Nonnull
    protected List<SchemaExtractorPropertyLinkedClassInfo> buildAndSortPropertyPairSources(@Nonnull List<SchemaExtractorSourceTargetInfo> propertyLinkedPairs,
                                                                                           @Nonnull List<SchemaClass> classes) {
        List<SchemaExtractorPropertyLinkedClassInfo> classesForProcessing = new ArrayList<>();
        propertyLinkedPairs.forEach(linkedPair -> {
            SchemaClass schemaClass = findClass(classes, linkedPair.getSourceClass());
            if (schemaClass != null) {
                SchemaExtractorPropertyLinkedClassInfo newItem = new SchemaExtractorPropertyLinkedClassInfo();
                newItem.setClassName(linkedPair.getSourceClass());
                newItem.setClassTotalTripleCount(schemaClass.getInstanceCount());
                newItem.setPropertyTripleCount(linkedPair.getTripleCount());
                newItem.setClassificationProperty(linkedPair.getClassificationPropertyForSource());
                newItem.setIsLiteral(schemaClass.getIsLiteral());
                classesForProcessing.add(newItem);
            }
        });
        // sort property classes by triple count (descending) and then by total class triple count (ascending)
        return sortPropertyLinkedClassesByTripleCount(classesForProcessing);
    }

    protected void buildLabels(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull Map<String, String> prefixMap) {
        request.getIncludedLabels().forEach(label -> {
            findLabelProperty(label, prefixMap);
            if (label.getLabelProperty() != null) {
                log.info(request.getCorrelationId() + " - findLabelsForClasses" + label);
                buildLabelsForSchemaElements(request, schema, label, schema.getClasses());
                log.info(request.getCorrelationId() + " - findLabelsForProperties " + label);
                buildLabelsForSchemaElements(request, schema, label, schema.getProperties());
            }
        });
    }

    protected void findLabelProperty(@Nonnull SchemaExtractorRequestedLabelDto label, @Nonnull Map<String, String> prefixMap) {
        // request contains full property name
        if (label.getLabelPropertyFullOrPrefix().contains("://")) {
            label.setLabelProperty(label.getLabelPropertyFullOrPrefix());
            return;
        }
        // request does not contain correctly formatted requested label information
        if (!label.getLabelPropertyFullOrPrefix().contains(":")) {
            log.error("Cannot convert requested label prefix [" + label.getLabelPropertyFullOrPrefix() + "]. Label information will not be extracted");
            return;
        }
        // request contains property in prefix:name format
        String prefix = label.getLabelPropertyFullOrPrefix().split(":")[0];
        String name = label.getLabelPropertyFullOrPrefix().split(":")[1];

        String namespace = prefixMap.entrySet().stream()
                .filter(entry -> prefix.equals(entry.getValue()))
                .map(Map.Entry::getKey).findFirst().orElse(null);
        if (namespace == null) {
            log.error("Cannot convert requested label prefix [" + label.getLabelPropertyFullOrPrefix() + "]. Label information will not be extracted");
            label.setLabelProperty(null);
        } else {
            label.setLabelProperty(namespace + name);
        }
    }

    protected void buildLabelsForSchemaElements(@Nonnull SchemaExtractorRequestDto request, @Nonnull Schema schema, @Nonnull SchemaExtractorRequestedLabelDto label,
                                                @Nonnull List<? extends SchemaElement> elements) {
        elements.forEach(element -> {
            QueryResponse queryResponse;
            if (label.getLanguages().isEmpty()) {
                SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_LABEL.name()), FIND_LABEL)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_RESOURCE1, element.getFullName(), element.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_RESOURCE2, label.getLabelProperty(), false);
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.LABELS,
                            element.getFullName(), null, queryBuilder);
                }
            } else {
                SparqlQueryBuilder queryBuilder = new SparqlQueryBuilder(request.getQueries().get(FIND_LABEL_WITH_LANG.name()), FIND_LABEL_WITH_LANG)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_RESOURCE1, element.getFullName(), element.getIsLiteral())
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_RESOURCE2, label.getLabelProperty(), false)
                        .withContextParam(SPARQL_QUERY_BINDING_NAME_CUSTOM_FILTER, buildFilterWithLanguages(label.getLanguages()));
                queryResponse = sparqlEndpointProcessor.read(request, queryBuilder);
                if (queryResponse.hasErrors()) {
                    addExtractionMessage(schema, NOTE, SchemaExtractorMessage.FunctionalityType.LABELS,
                            element.getFullName(), null, queryBuilder);
                }
            }
            for (QueryResult queryResult : queryResponse.getResults()) {
                String value = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_VALUE);
                String language = queryResult.getValue(SPARQL_QUERY_BINDING_NAME_LANGUAGE);
                if (StringUtils.isNotEmpty(value)) {
                    if (StringUtils.isNotEmpty(language)) {
                        element.getLabels().add(new Label(label.getLabelPropertyFullOrPrefix(), value, language));
                    } else {
                        element.getLabels().add(new Label(label.getLabelPropertyFullOrPrefix(), value));
                    }
                }
            }
        });
    }

    protected String buildFilterWithLanguages(@Nonnull List<String> languages) {
        StringBuilder customFilter = new StringBuilder("lang(?z) = ''");
        languages.forEach(lang -> customFilter.append(" || lang(?z) = '").append(lang).append("'"));
        return customFilter.toString();
    }

    @Nonnull
    private SchemaExtractorQueries selectQuery(@Nonnull SchemaExtractorRequestDto.DistinctQueryMode distinctMode,
                                               @Nonnull SchemaExtractorQueries regularQuery, @Nonnull SchemaExtractorQueries distinctQuery) {
        if (SchemaExtractorRequestDto.DistinctQueryMode.yes.equals(distinctMode)) {
            return distinctQuery;
        }
        return regularQuery;
    }

    // no non-literal objects by the counts: the URL value count is 0, or the triple count is 0 or equal to the literal value count (a value sample is not enough)
    private boolean hasConfirmedNoNonLiteralObjects(@Nonnull SchemaExtractorPropertyNodeInfo property) {
        Long objectCount = property.getObjectTripleCount();
        if (objectCount != null) {
            return objectCount == 0;
        }
        Long total = nonNegativeCount(property.getTripleCount());
        return total != null && (total == 0 || total.equals(property.getDataTripleCount()));
    }

    // The value sample found no non-literal objects, but target classes were found: the ratio is corrected with the found target class triple counts n
    // (at most 1000) against 1000 literal values, n / (1000 + n), so at most 0.50 and at least 0.01; the value counts are not changed
    private void correctSampledObjectTripleRatio(@Nonnull SchemaExtractorPropertyNodeInfo property) {
        long literalBase = 1000;
        long objectCount = 0;
        for (SchemaExtractorClassNodeInfo targetClass : property.getTargetClasses()) {
            Long count = nonNegativeCount(targetClass.getTripleCount());
            if (count != null) {
                objectCount += Math.min(count, literalBase - objectCount);
            }
        }
        BigDecimal ratio = BigDecimal.valueOf(objectCount).divide(BigDecimal.valueOf(literalBase + objectCount), 2, RoundingMode.HALF_UP);
        property.setObjectTripleRatio(ratio.max(BigDecimal.valueOf(1, 2)));
        property.setNonLiteralObjectsExistence(true);
    }

}
