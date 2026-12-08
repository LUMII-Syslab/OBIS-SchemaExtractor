package lv.lumii.obis.schema.services.extractor.v2;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Captures the console lines of the extractor (the SchemaExtractor logger, without the per entity detail lines, or the logger of the given
 * class) at INFO while it is open; the tests log only warnings otherwise (logback-test.xml).
 */
class ExtractorConsoleCapture implements AutoCloseable {

    private final Logger logger;
    private final Level previousLevel;
    private final boolean previousAdditive;
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    ExtractorConsoleCapture() {
        this(SchemaExtractor.class);
    }

    ExtractorConsoleCapture(Class<?> loggerClass) {
        logger = (Logger) LoggerFactory.getLogger(loggerClass);
        previousLevel = logger.getLevel();
        previousAdditive = logger.isAdditive();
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
