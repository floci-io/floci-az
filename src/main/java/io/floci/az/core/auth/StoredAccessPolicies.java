package io.floci.az.core.auth;

import io.floci.az.core.SignedIdentifiers;

import java.util.Optional;

/** Looks up the stored access policy a service SAS names in its {@code si} field. */
public interface StoredAccessPolicies {

    /** The policy {@code id} stored on {@code container}; empty when the container holds no such policy. */
    Optional<SignedIdentifiers.SignedIdentifier> find(String account, String container, String id);
}
