package io.gluonify.plasma.fermion.client;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Counts the lines with an exception a class logs as errors until this is closed.
 *
 * @author David CABILLIC
 */
final class CapturedErrors extends Handler implements AutoCloseable {

    private final AtomicInteger count = new AtomicInteger();

    private final Logger logger;

    CapturedErrors(final Class<?> source) {

        logger = Logger.getLogger(source.getName());
        logger.addHandler(this);
    }

    int count() {

        return count.get();
    }

    @Override
    public void publish(final LogRecord entry) {

        if (entry.getLevel().intValue() > Level.WARNING.intValue() && entry.getThrown() != null) {
            count.incrementAndGet();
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
