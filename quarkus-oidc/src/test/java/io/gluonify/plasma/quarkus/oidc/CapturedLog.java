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

    private final Logger logger = Logger.getLogger(KeyRefresher.class.getName());

    private final String start;

    CapturedLog(final String tenant) {

        start = "OIDC tenant " + tenant + ":";
        logger.addHandler(this);
    }

    /** How many records were logged at this level. */
    long count(final Level level) {

        return levels.stream().filter(l -> l.intValue() == level.intValue()).count();
    }

    @Override
    protected void doPublish(final ExtLogRecord entry) {

        if (entry.getFormattedMessage().startsWith(start)) {
            levels.add(entry.getLevel());
        }
    }

    @Override
    public void close() {

        logger.removeHandler(this);
    }
}
