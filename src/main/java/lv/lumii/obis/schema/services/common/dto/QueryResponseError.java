package lv.lumii.obis.schema.services.common.dto;

import lombok.Getter;
import lombok.Setter;

@Setter
@Getter
public class QueryResponseError {

    public static final int NOT_ACCEPTABLE_CODE = 406;
    public static final String NOT_ACCEPTABLE_MSG = "Not Acceptable";
    public static final String EMPTY_SELECT_RESPONSE_MSG = "Empty SELECT response body";

    private int errorStatusCode;
    private String responseMessage;
    // User-friendly description of an HTTPS certificate validation failure (with remedies), null for other failures.
    private String certificateError;

    public QueryResponseError(int errorStatusCode, String responseMessage) {
        this.errorStatusCode = errorStatusCode;
        this.responseMessage = responseMessage;
    }
}
