package io.gluonify.plasma.fermion.client;

/**
 * The client has stopped with its application, or stops: the workflow was not submitted and will not be. Submit it on another node, or after the restart. The
 * Python kit's {@code FermionStoppedError}.
 *
 * @author David CABILLIC
 */
public class FermionStoppedException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /**
     * The start of a workflow.
     *
     * @param workflow the workflow
     */
    public FermionStoppedException(final String workflow) {

        super("the fermion client has stopped: the start of workflow " + workflow + " was not sent, submit it on another node or after the restart");
    }
}
