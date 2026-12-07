package lv.lumii.obis.schema.services.extractor.v2;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Captures the console lines of the extractor (the SchemaExtractor logger, without the per entity detail lines) while it is open;
 * the tests log only warnings otherwise (logback-test.xml).
 */
class ExtractorConsoleCapture implements AutoCloseable {

    private final Logger logger = (Logger) LoggerFactory.getLogger(SchemaExtractor.class);
    private final Level previousLevel = logger.getLevel();
    private final boolean previousAdditive = logger.isAdditive();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    ExtractorConsoleCapture() {
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        logger.setAdditive(false);
    }

    List<String> lines() {
        return appender.list.stream().filter(event -> event.getLoggerName().equals(logger.getName())).map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
        logger.setAdditive(previousAdditive);
        appender.stop();
    }
}
