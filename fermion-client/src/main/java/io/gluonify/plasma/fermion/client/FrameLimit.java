package io.gluonify.plasma.fermion.client;

import io.quarkus.logging.Log;
import java.util.Optional;

/**
 * Fermion's limit on one WebSocket frame: past it, fermion cuts the connection. A longer message leaves in several frames, unless the application raises
 * {@link #PROPERTY}: Quarkus applies it after what a connector asks for, so this client cannot lower it, and says so.
 *
 * @author David CABILLIC
 */
final class FrameLimit {

    /** The largest frame fermion reads, in bytes; also what Quarkus sends at most by default. */
    static final int BYTES = 65_536;

    /** Sets, for every WebSocket client of the application, the largest frame sent and the largest frame read. */
    static final String PROPERTY = "quarkus.websockets-next.client.max-frame-size";

    private FrameLimit() {
    }

    /**
     * Warns when the application's setting makes this client send frames fermion refuses.
     *
     * @param configured the value of {@link #PROPERTY}, if set
     */
    static void check(final Optional<Integer> configured) {

        configured.filter(size -> size > BYTES).ifPresent(size -> Log.warnv("fermion-client=frame-limit {0}={1,number,#}: a message over {2,number,#} bytes"
                + " leaves in one frame, and fermion cuts the connection on it; remove this setting", PROPERTY, size, BYTES));
    }
}
