package io.gluonify.plasma.fermion.client;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;

/**
 * The warnings, and the information lines, a class logs until this is closed.
 *
 * @author David CABILLIC
 */
final class CapturedWarnings extends Handler implements AutoCloseable {

    private final List<String> messages = new CopyOnWriteArrayList<>();

    private final List<String> notes = new CopyOnWriteArrayList<>();

    private final Logger logger;

    CapturedWarnings(final Class<?> source) {

        logger = Logger.getLogger(source.getName());
        logger.addHandler(this);
    }

    /** The warnings that contain this text. */
    List<String> with(final String text) {

        return messages.stream().filter(m -> m.contains(text)).toList();
    }

    /** The information lines that contain this text. */
    List<String> notes(final String text) {

        return notes.stream().filter(m -> m.contains(text)).toList();
    }

    @Override
    public void publish(final LogRecord entry) {

        if (entry.getLevel().intValue() == Level.WARNING.intValue()) {
            messages.add(ExtLogRecord.wrap(entry).getFormattedMessage());
        }
        if (entry.getLevel().intValue() == Level.INFO.intValue()) {
            notes.add(ExtLogRecord.wrap(entry).getFormattedMessage());
        }
    }

    @Override
    public void flush() {
        // nothing is kept back
    }

    @Override
    public void close() {

        logger.removeHandler(this);
    }
}
