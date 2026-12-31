package io.gluonify.plasma.fermion.client;

/**
 * A {@code Start} as it goes out, written when it was submitted: the payload belongs to the caller, who may change it afterwards.
 *
 * @param correlationId the instance
 * @param workflow      the workflow
 * @param frame         the serialized {@code Start}
 * @param size          UTF-8 size of the frame
 * @author David CABILLIC
 */
record WrittenStart(String correlationId, String workflow, String frame, long size) {
}
