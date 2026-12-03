package lv.lumii.obis.schema.services.extractor.v2.dto;

import lombok.Getter;
import lombok.Setter;

import javax.annotation.Nonnull;
import java.util.List;

@Setter
@Getter
public class SchemaExtractorPropertyLinkedClassInfo {

    private String className;
    private Long classTotalTripleCount;
    private Long propertyTripleCount;
    private Integer importanceIndex;

    private String classificationProperty;

    private Boolean isLiteral;

    private Integer sourcePrincipalAssertedSize;
    private Integer targetPrincipalAssertedSize;

    // the counterexample found by the last successful domain / range or importance index check of this class: some subject / object
    // (by this classification property) is in none of these classes; null if the check found none
    private String principalWitnessClassificationProperty;
    private List<String> principalWitnessClasses;

    @Nonnull
    public Long getClassTotalTripleCount() {
        if (classTotalTripleCount == null) {
            classTotalTripleCount = 0L;
        }
        return classTotalTripleCount;
    }

    @Nonnull
    public Long getPropertyTripleCount() {
        if (propertyTripleCount == null) {
            propertyTripleCount = 0L;
        }
        return propertyTripleCount;
    }

    @Nonnull
    public Integer getImportanceIndex() {
        if (importanceIndex == null) {
            importanceIndex = 0;
        }
        return importanceIndex;
    }
}
