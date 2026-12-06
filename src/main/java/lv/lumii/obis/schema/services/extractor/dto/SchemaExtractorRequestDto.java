package lv.lumii.obis.schema.services.extractor.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorPredefinedNamespaces;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedClassDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedLabelDto;
import lv.lumii.obis.schema.services.extractor.v2.dto.SchemaExtractorRequestedPropertyDto;

import javax.annotation.Nonnull;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static lv.lumii.obis.schema.constants.SchemaConstants.RDF_TYPE;

@Setter
@Getter
@AllArgsConstructor
@NoArgsConstructor
public class SchemaExtractorRequestDto {

    /**
     * DEPRECATED enums for old services
     */
    public enum ExtractionMode {excludeDataTypesAndCardinalities, excludeCardinalities, full}

    public enum ExtractionVersion {manySmallQueries, manySmallQueriesWithDirectProperties, fewComplexQueries}

    /**
     * Actual properties for new services
     */

    public enum CalculatePropertyFeatureMode {none, propertyLevelOnly, propertyLevelAndClassContext}

    public enum ShowIntersectionClassesMode {yes, no}

    public enum DistinctQueryMode {yes, no, auto}

    public enum ImportantIndexesMode {basic, unionBased, classCoverage, no}

    public enum InstanceNamespacesMode {no, detailed, overview}

    public enum DistinctSubjectsAndObjectsMode {no, propertyLevel, yes}

    public enum BlankNodeMode {no, targetsOnly, full}

    public enum PropertyRelationsCheckMode {limits, limitsPlusSimple, limitsPlus}

    public enum NoClassesLoggingOptions {yes, no, sourcesOnly}

    public enum FineTuneTripleCountsMode {All, CPRels, None}

    private String correlationId;

    private String endpointUrl;
    private String graphName;

    private Boolean calculateSubClassRelations;
    private Boolean calculateMultipleInheritanceSuperclasses;
    private Boolean requireClasses;
    private Boolean validateClassesList;
    private Boolean validatePropertiesList;
    private Boolean calculatePropertyPropertyRelations;
    private Boolean checkClassPropertyRelationsForNewProperties;
    private PropertyRelationsCheckMode propertyPropertyLinkCheckBackupMode;
    private Boolean calculateSourceAndTargetPairs;
    private FineTuneTripleCountsMode fineTuneTripleCounts;
    private Boolean calculateDomainsAndRanges;
    private DistinctSubjectsAndObjectsMode includeDistinctSubjectsAndObjects;
    private BlankNodeMode computeBlankNodeStatistics;
    private ImportantIndexesMode calculateImportanceIndexes;
    private Boolean calculateClosedClassSets;
    private CalculatePropertyFeatureMode calculateCardinalities;
    private Boolean estimateCardinalities;
    private Boolean estimateClosedSourceTarget;
    private Boolean estimateDomainRange;
    private CalculatePropertyFeatureMode calculateDataTypes;
    private Long sampleLimitForDataTypeCalculation;

    @JsonIgnore
    private Long sampleLimitForPropertyClassRelationCalculation;
    @JsonIgnore
    private Long sampleLimitForPropertyToPropertyRelationCalculation;

    private InstanceNamespacesMode calculateInstanceNamespaces;
    private Long sampleLimitForInstanceNamespacesCalculation;
    private Integer minimalAnalyzedClassSize;
    private List<String> principalClassificationProperties;
    private List<String> classificationPropertiesWithConnectionsOnly;
    private List<String> simpleClassificationProperties;
    private ShowIntersectionClassesMode addIntersectionClasses;
    private DistinctQueryMode exactCountCalculations;
    private Boolean calculateDistinctTriples;
    @JsonIgnore
    private Long maxInstanceLimitForExactCount;
    private List<SchemaExtractorRequestedLabelDto> includedLabels;
    private List<SchemaExtractorRequestedClassDto> includedClasses;
    private List<SchemaExtractorRequestedPropertyDto> includedProperties;
    private List<String> excludedNamespaces;
    private SchemaExtractorPredefinedNamespaces predefinedNamespaces;

    private Long veryLargeQueryTimeout;
    private Long largeQueryTimeout;
    private Long smallQueryTimeout;

    private Long delayOnFailure;
    private Long waitingTimeForEndpoint;

    private Boolean enableLogging;

    private Boolean skipCertificateValidation;

    private NoClassesLoggingOptions logNoClassesForProperty;

    private Boolean crossCheckTargetClassesOnNonLiteralPropertyObjectCheckFailure;

    @JsonIgnore
    private Map<String, String> queries;

    @JsonIgnore
    private Set<String> allClassificationProperties;
    @JsonIgnore
    private Set<String> mainClassificationProperties;

    @JsonIgnore
    private Boolean postMethod;
    @JsonIgnore
    private Boolean getMethodAvailable;
    @JsonIgnore
    private Boolean postMethodAvailable;
    @JsonIgnore
    private String acceptHeaderForSparqlResults;

    /**
     * DEPRECATED properties for old services
     */
    @JsonIgnore
    private ExtractionVersion version;
    @JsonIgnore
    private ExtractionMode mode;
    @JsonIgnore
    private Boolean excludeSystemClasses;
    @JsonIgnore
    private Boolean excludeMetaDomainClasses;
    @JsonIgnore
    private Boolean excludePropertiesWithoutClasses;

    public SchemaExtractorRequestDto(@Nonnull String correlationId) {
        this.correlationId = correlationId;
    }

    @Nonnull
    public List<SchemaExtractorRequestedClassDto> getIncludedClasses() {
        if (includedClasses == null) {
            includedClasses = new ArrayList<>();
        }
        return includedClasses;
    }

    @Nonnull
    public List<SchemaExtractorRequestedPropertyDto> getIncludedProperties() {
        if (includedProperties == null) {
            includedProperties = new ArrayList<>();
        }
        return includedProperties;
    }

    @Nonnull
    public List<SchemaExtractorRequestedLabelDto> getIncludedLabels() {
        if (includedLabels == null) {
            includedLabels = new ArrayList<>();
        }
        return includedLabels;
    }

    @Nonnull
    public Map<String, String> getQueries() {
        if (queries == null) {
            queries = new HashMap<>();
        }
        return queries;
    }

    @Nonnull
    public Boolean getCalculateSubClassRelations() {
        if (calculateSubClassRelations == null) {
            return Boolean.TRUE;
        }
        return calculateSubClassRelations;
    }

    @Nonnull
    public Boolean getCalculateMultipleInheritanceSuperclasses() {
        if (calculateMultipleInheritanceSuperclasses == null) {
            calculateMultipleInheritanceSuperclasses = Boolean.TRUE;
        }
        return calculateMultipleInheritanceSuperclasses;
    }

    @Nonnull
    public Boolean getRequireClasses() {
        if (requireClasses == null) {
            requireClasses = Boolean.TRUE;
        }
        return requireClasses;
    }

    @Nonnull
    public Boolean getValidateClassesList() {
        if (validateClassesList == null) {
            validateClassesList = Boolean.TRUE;
        }
        return validateClassesList;
    }

    @Nonnull
    public Boolean getValidatePropertiesList() {
        if (validatePropertiesList == null) {
            validatePropertiesList = Boolean.TRUE;
        }
        return validatePropertiesList;
    }

    @Nonnull
    public Boolean getCalculatePropertyPropertyRelations() {
        if (calculatePropertyPropertyRelations == null) {
            return Boolean.TRUE;
        }
        return calculatePropertyPropertyRelations;
    }

    @Nonnull
    public Boolean getCheckClassPropertyRelationsForNewProperties() {
        if (checkClassPropertyRelationsForNewProperties == null) {
            return Boolean.FALSE;
        }
        return checkClassPropertyRelationsForNewProperties;
    }

    @Nonnull
    public Boolean getCalculateSourceAndTargetPairs() {
        if (calculateSourceAndTargetPairs == null) {
            return Boolean.TRUE;
        }
        return calculateSourceAndTargetPairs;
    }

    @Nonnull
    public PropertyRelationsCheckMode getPropertyPropertyLinkCheckBackupMode() {
        if (propertyPropertyLinkCheckBackupMode == null) {
            return PropertyRelationsCheckMode.limitsPlus;
        }
        return propertyPropertyLinkCheckBackupMode;
    }

    @Nonnull
    public FineTuneTripleCountsMode getFineTuneTripleCounts() {
        if (fineTuneTripleCounts == null) {
            return FineTuneTripleCountsMode.None;
        }
        return fineTuneTripleCounts;
    }

    @Nonnull
    public Boolean getCalculateDomainsAndRanges() {
        if (calculateDomainsAndRanges == null) {
            return Boolean.TRUE;
        }
        return calculateDomainsAndRanges;
    }

    @Nonnull
    public ImportantIndexesMode getCalculateImportanceIndexes() {
        if (calculateImportanceIndexes == null) {
            return ImportantIndexesMode.basic;
        }
        return calculateImportanceIndexes;
    }

    @Nonnull
    public Boolean getCalculateClosedClassSets() {
        if (calculateClosedClassSets == null) {
            return Boolean.TRUE;
        }
        return calculateClosedClassSets;
    }

    @Nonnull
    public CalculatePropertyFeatureMode getCalculateDataTypes() {
        if (calculateDataTypes == null) {
            return CalculatePropertyFeatureMode.propertyLevelAndClassContext;
        }
        return calculateDataTypes;
    }

    @Nonnull
    public CalculatePropertyFeatureMode getCalculateCardinalities() {
        if (calculateCardinalities == null) {
            return CalculatePropertyFeatureMode.propertyLevelAndClassContext;
        }
        return calculateCardinalities;
    }

    @Nonnull
    public Boolean getEstimateCardinalities() {
        return estimateCardinalities == null ? Boolean.FALSE : estimateCardinalities;
    }

    @Nonnull
    public Boolean getEstimateClosedSourceTarget() {
        return estimateClosedSourceTarget == null ? Boolean.FALSE : estimateClosedSourceTarget;
    }

    @Nonnull
    public Boolean getEstimateDomainRange() {
        return estimateDomainRange == null ? Boolean.FALSE : estimateDomainRange;
    }

    @Nonnull
    public InstanceNamespacesMode getCalculateInstanceNamespaces() {
        if (calculateInstanceNamespaces == null) {
            return InstanceNamespacesMode.no;
        }
        return calculateInstanceNamespaces;
    }

    @Nonnull
    public Integer getMinimalAnalyzedClassSize() {
        if (minimalAnalyzedClassSize == null) {
            return 1;
        }
        return minimalAnalyzedClassSize;
    }

    @Nonnull
    public List<String> getPrincipalClassificationProperties() {
        if (principalClassificationProperties == null) {
            principalClassificationProperties = Collections.singletonList(RDF_TYPE);
        }
        return principalClassificationProperties;
    }

    @Nonnull
    public List<String> getClassificationPropertiesWithConnectionsOnly() {
        if (classificationPropertiesWithConnectionsOnly == null) {
            classificationPropertiesWithConnectionsOnly = new ArrayList<>();
        }
        return classificationPropertiesWithConnectionsOnly;
    }

    @Nonnull
    public List<String> getSimpleClassificationProperties() {
        if (simpleClassificationProperties == null) {
            simpleClassificationProperties = new ArrayList<>();
        }
        return simpleClassificationProperties;
    }

    @Nonnull
    public List<String> getExcludedNamespaces() {
        if (excludedNamespaces == null) {
            excludedNamespaces = new ArrayList<>();
        }
        return excludedNamespaces;
    }

    @Nonnull
    public Boolean getEnableLogging() {
        if (enableLogging == null) {
            enableLogging = Boolean.TRUE;
        }
        return enableLogging;
    }

    @Nonnull
    public ShowIntersectionClassesMode getAddIntersectionClasses() {
        if (addIntersectionClasses == null) {
            addIntersectionClasses = ShowIntersectionClassesMode.yes;
        }
        return addIntersectionClasses;
    }

    @Nonnull
    public DistinctQueryMode getExactCountCalculations() {
        if (exactCountCalculations == null) {
            exactCountCalculations = DistinctQueryMode.no;
        }
        return exactCountCalculations;
    }

    @Nonnull
    public Boolean getSkipCertificateValidation() {
        if (skipCertificateValidation == null) {
            skipCertificateValidation = Boolean.FALSE;
        }
        return skipCertificateValidation;
    }

    @Nonnull
    public Boolean getCalculateDistinctTriples() {
        if (calculateDistinctTriples == null) {
            calculateDistinctTriples = Boolean.TRUE;
        }
        return calculateDistinctTriples;
    }

    @Nonnull
    public Long getSampleLimitForInstanceNamespacesCalculation() {
        if (sampleLimitForInstanceNamespacesCalculation == null) {
            sampleLimitForInstanceNamespacesCalculation = 1000L;
        }
        return sampleLimitForInstanceNamespacesCalculation;
    }

    @Nonnull
    public Set<String> getAllClassificationProperties() {
        if (allClassificationProperties == null) {
            allClassificationProperties =
                    Stream.of(getPrincipalClassificationProperties(), getClassificationPropertiesWithConnectionsOnly(), getSimpleClassificationProperties())
                            .flatMap(Collection::stream)
                            .collect(Collectors.toSet());
        }
        return allClassificationProperties;
    }

    @Nonnull
    public Set<String> getMainClassificationProperties() {
        if (mainClassificationProperties == null) {
            mainClassificationProperties =
                    Stream.of(getPrincipalClassificationProperties(), getClassificationPropertiesWithConnectionsOnly())
                            .flatMap(Collection::stream)
                            .collect(Collectors.toSet());
        }
        return mainClassificationProperties;
    }

    @Nonnull
    public Boolean getPostMethod() {
        if (postMethod == null) {
            return Boolean.FALSE;
        }
        return postMethod;
    }

    @Nonnull
    public Long getVeryLargeQueryTimeout() {
        if(veryLargeQueryTimeout == null) {
            return 0L;
        }
        return veryLargeQueryTimeout;
    }

    @Nonnull
    public Long getLargeQueryTimeout() {
        if(largeQueryTimeout == null) {
            return 0L;
        }
        return largeQueryTimeout;
    }

    @Nonnull
    public Long getSmallQueryTimeout() {
        if(smallQueryTimeout == null) {
            return 0L;
        }
        return smallQueryTimeout;
    }

    @Nonnull
    public Long getDelayOnFailure() {
        if(delayOnFailure == null) {
            return 0L;
        }
        return delayOnFailure;
    }

    @Nonnull
    public Long getWaitingTimeForEndpoint() {
        if(waitingTimeForEndpoint == null) {
            return 0L;
        }
        return waitingTimeForEndpoint;
    }

    @Nonnull
    public NoClassesLoggingOptions getLogNoClassesForProperty() {
        if (logNoClassesForProperty == null) {
            logNoClassesForProperty = NoClassesLoggingOptions.no;
        }
        return logNoClassesForProperty;
    }

    @Nonnull
    public String printMainParameters() {
        return "{ \"correlationId\":\"" + this.correlationId + "\",\"endpointUrl\":\"" + this.endpointUrl + "\",\"graphName\":\"" + this.graphName + "\" }";
    }
}
