package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Objects;
import org.jose4j.jwt.consumer.JwtContext;
import org.jose4j.jwt.consumer.Validator;
import org.jose4j.jwx.JsonWebStructure;

/**
 * Refuses a token whose signing key was last read too long ago ({@link KeyReads#LONGEST}): the provider may have withdrawn it since. Quarkus keeps the keys it knows
 * for as long as it cannot read others, and gives every token of every tenant to the validators of the application, once its signature is verified.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
@Unremovable
public class KeyAge implements Validator {

    /** The refusal, by which {@link SigningKeys} tells it from a bad token. */
    static final String TOO_OLD = "its signing key was last read from the identity provider too long ago";

    private final KeyReads reads;

    /**
     * The validator of the application.
     *
     * @param reads Knows when each key was read
     */
    @Inject
    public KeyAge(final KeyReads reads) {

        this.reads = reads;
    }

    @Override
    public String validate(final JwtContext token) {

        return token.getJoseObjects().stream().map(JsonWebStructure::getKey).filter(Objects::nonNull).anyMatch(reads::tooOld) ? TOO_OLD : null;
    }
}
