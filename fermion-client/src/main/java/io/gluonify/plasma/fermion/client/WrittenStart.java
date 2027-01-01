package io.gluonify.plasma.fermion.client;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A {@code Start} as it goes out, written when it was submitted: the payload belongs to the caller, who may change it afterwards.
 *
 * @param id       the instance
 * @param workflow the workflow
 * @param frame    the serialized {@code Start}
 * @param size     UTF-8 size of the frame
 * @author David CABILLIC
 */
record WrittenStart(Id id, String workflow, String frame, long size) {

    /**
     * The start of an instance.
     *
     * @param correlationId the instance
     * @param workflow      the workflow
     * @param frame         the serialized {@code Start}
     * @param size          UTF-8 size of the frame
     */
    WrittenStart(final String correlationId, final String workflow, final String frame, final long size) {

        this(new Id(correlationId), workflow, frame, size);
    }

    /** The instance. */
    String correlationId() {

        return id.correlationId();
    }

    /**
     * What is left of a start once its frame is let go: its instance, and whether the application was told that its outcome is unknown. Another call for the
     * same instance makes another one.
     *
     * @author David CABILLIC
     */
    static final class Id {

        private final String correlationId;

        private final AtomicBoolean told = new AtomicBoolean();

        Id(final String correlationId) {

            this.correlationId = correlationId;
        }

        String correlationId() {

            return correlationId;
        }

        /** Whether the application was told of it: it then decides, and the client does not send it again. */
        boolean isTold() {

            return told.get();
        }

        /** Whether the application is to be told of it: true once, never without an instance to name. */
        boolean toTell() {

            return correlationId != null && told.compareAndSet(false, true);
        }
    }
}
