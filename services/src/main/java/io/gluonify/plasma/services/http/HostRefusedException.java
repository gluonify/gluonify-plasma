package io.gluonify.plasma.services.http;

/**
 * A host that a service must not call for a customer: one of its addresses is not public. The message names neither the host nor the address: it may reach the
 * customer, and would describe the internal network.
 *
 * @author David CABILLIC
 */
public final class HostRefusedException extends RequestRefusedException {

    private static final long serialVersionUID = 1L;

    HostRefusedException() {

        super("the host does not have public addresses only");
    }
}
