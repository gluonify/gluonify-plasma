package io.gluonify.plasma.quarkus.oidc;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import org.jboss.logmanager.ExtHandler;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.Logger;

/**
 * The lines {@link KeyRefresher} logs about one tenant while this is open.
 *
 * @author David CABILLIC
 */
final class CapturedLog extends ExtHandler {

    private final List<Level> levels = new CopyOnWriteArrayList<>();

    private final List<String> messages = new CopyOnWriteArrayList<>();

    private final Logger logger;

    private final String start;

    CapturedLog(final String tenant) {

        this(KeyRefresher.class, "OIDC tenant " + tenant + ":");
    }

    /** What a class logs, of the messages that start with this text. */
    CapturedLog(final Class<?> source, final String start) {

        this.start = start;
        logger = Logger.getLogger(source.getName());
        logger.addHandler(this);
    }

    /** How many records were logged at this level. */
    long count(final Level level) {

        return levels.stream().filter(l -> l.intValue() == level.intValue()).count();
    }

    /** Every message, one per line. */
    String text() {

        return String.join("\n", messages);
    }

    @Override
    protected void doPublish(final ExtLogRecord entry) {

        if (entry.getFormattedMessage().startsWith(start)) {
            levels.add(entry.getLevel());
            messages.add(entry.getFormattedMessage());
        }
    }

    @Override
    public void close() {

        logger.removeHandler(this);
    }
}
