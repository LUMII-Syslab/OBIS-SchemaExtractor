package lv.lumii.obis.schema.services.common;

import java.io.IOException;

/**
 * An HTTP 200 response whose body is empty (thrown by {@link SparqlResponseHttpClient} while reading the response). Jena wraps it,
 * keeping it as a cause; {@link SparqlResponseHttpClient#isEmptyHttp200Body(Throwable)} finds it.
 */
final class EmptyHttp200BodyException extends IOException {

    EmptyHttp200BodyException() {
        super("HTTP 200 response body is empty");
    }
}
