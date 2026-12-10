package lv.lumii.obis.schema.model.v2;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

@Setter
@Getter
public class TripleCount {

    private Long tripleCount;
    private Long tripleCountBase;
    private Boolean countBaseSampleByProperty;
    private Boolean tripleCountEstimated;

    /**
     * The count is found from partial data only (LIMIT based query, a sample of instances or partially covered instances);
     * such counts are recounted with individual queries when fineTuneTripleCounts is All or CPRels.
     * Internal run state, not part of the schema JSON.
     */
    @JsonIgnore
    private boolean partialCount;

    public TripleCount(Long tripleCount, Long tripleCountBase) {
        this.tripleCount = tripleCount;
        this.tripleCountBase = tripleCountBase;
    }

}
