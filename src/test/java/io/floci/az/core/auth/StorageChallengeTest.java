package io.floci.az.core.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StorageChallengeTest {

    @Test
    void valueIsLearnsFormWithTheEmulatorAsAuthority() {
        assertEquals("Bearer authorization_uri=http://localhost:4577/t-1/oauth2/authorize "
                        + "resource_id=https://storage.azure.com",
                StorageChallenge.value("http://localhost:4577", "t-1"));
    }
}
