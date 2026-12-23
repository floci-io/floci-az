package io.floci.az.services.blob;

import io.floci.az.core.arm.ArmResourceId;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlobRoleAccessTest {
    private static final String SUB = "/subscriptions/00000000-0000-0000-0000-000000000001";
    private static final String GROUP = SUB + "/resourceGroups/lab";
    private static final ArmResourceId ACCOUNT = ArmResourceId.parse(
            GROUP + "/providers/Microsoft.Storage/storageAccounts/sample").orElseThrow();
    private static final String LANDING = ACCOUNT.id() + "/blobServices/default/containers/landing";
    private static final String PREFIX = SUB + "/providers/Microsoft.Authorization/roleDefinitions/";
    private static final String READER = PREFIX + "2a2b9908-6ea1-4ae2-8e65-a410df84e7d1";
    private static final String WRITER = PREFIX + "ba92f5b4-2d11-453d-a403-e96b0029c9fe";

    private Map<String, Object> grant(String scope, String role) {
        return Map.of("properties", Map.of("principalId", "user", "scope", scope, "roleDefinitionId", role));
    }

    @Test
    void readerInheritsOnlyWithinScope() {
        for (String scope : new String[]{SUB, GROUP, ACCOUNT.id(), LANDING}) {
            Map<String, Object> grant = grant(scope, READER);
            assertTrue(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "GET"));
            assertTrue(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "HEAD"));
            assertFalse(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "PUT"));
            assertFalse(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "PATCH"));
            assertFalse(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "DELETE"));
        }
    }

    @Test
    void contributorRequiresExactPrincipalAndScope() {
        Map<String, Object> grant = grant(LANDING, WRITER);
        assertTrue(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "PUT"));
        assertTrue(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "PATCH"));
        assertTrue(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing", "DELETE"));
        assertFalse(BlobRoleAccess.grants(grant, "other", ACCOUNT, "landing", "GET"));
        assertFalse(BlobRoleAccess.grants(grant, "user", ACCOUNT, "landing2", "GET"));
        assertFalse(BlobRoleAccess.grants(grant(GROUP + "2", WRITER), "user", ACCOUNT, "landing", "GET"));
        assertFalse(BlobRoleAccess.grants(grant(SUB, "unknown"), "user", ACCOUNT, "landing", "GET"));
    }
}
