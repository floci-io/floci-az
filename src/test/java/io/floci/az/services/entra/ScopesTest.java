package io.floci.az.services.entra;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScopesTest {

    @Test
    void graphIsRecognisedByItsUrlInEveryCloud() {
        assertTrue(Scopes.isGraph(Scopes.GRAPH_APP_ID));
        assertTrue(Scopes.isGraph("https://graph.microsoft.com/"));
        assertTrue(Scopes.isGraph("https://graph.microsoft.us"));
        assertTrue(Scopes.isGraph("https://microsoftgraph.chinacloudapi.cn"));
        assertFalse(Scopes.isGraph("https://storage.azure.com"));
    }

    @Test
    void graphsAppIdIsWrittenBackAsTheRequestsCloudsGraphUrl() {
        assertEquals("https://graph.microsoft.us/User.Read",
                Scopes.resourceScope(Scopes.GRAPH_APP_ID, "User.Read", "https://graph.microsoft.us"));
        assertEquals("https://graph.microsoft.com/User.Read",
                Scopes.resourceScope(Scopes.GRAPH_APP_ID, "User.Read", "https://graph.microsoft.com/"));
        assertEquals("https://storage.azure.com/user_impersonation",
                Scopes.resourceScope("https://storage.azure.com", "user_impersonation", "https://graph.microsoft.us"));
    }
}
