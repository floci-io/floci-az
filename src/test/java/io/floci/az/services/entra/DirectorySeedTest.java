package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DirectorySeedTest {

    @TempDir
    Path temp;

    @Test
    void startupCanProvisionPasswordUsersWithoutPersistingTheirPlaintextPassword() throws Exception {
        Path file = temp.resolve("password-seed.json");
        Files.writeString(file, """
                {"users":[{"id":"password-user","userPrincipalName":"reader@example.test",
                  "accountEnabled":false,"passwordProfile":{"password":"local-user-test-password",
                    "forceChangePasswordNextSignIn":true,"forceChangePasswordNextSignInWithMfa":false}}]}
                """);
        GraphDirectoryStore store = new GraphDirectoryStore(new InMemoryStorage<>(), "tenant", file.toString());
        store.seed();
        DirectoryObject user = store.get("tenant", DirectoryEntitySet.USERS, "password-user").orElseThrow();
        assertFalse(user.props().path("accountEnabled").asBoolean());
        assertTrue(user.props().path("passwordProfile").path("forceChangePasswordNextSignIn").asBoolean());
        assertFalse(user.props().path("passwordProfile").has("password"));
        SecretHasher.SecretHash hash = CoreJackson.jsonMapper().treeToValue(user.props().path("passwordProfile")
                .path("secretHash"), SecretHasher.SecretHash.class);
        assertTrue(SecretHasher.matches(hash, "local-user-test-password"));
        store.seed();
        assertEquals(user.props(), store.get("tenant", DirectoryEntitySet.USERS, "password-user").orElseThrow().props(),
                "repeat startup must preserve the password profile");
    }

    @Test
    void userProfilePropertiesAreStoredOnlyWhenGiven() throws Exception {
        Path file = temp.resolve("profile-seed.json");
        Files.writeString(file, """
                {"users":[
                  {"id":"full","userPrincipalName":"full@example.test","givenName":"Ada","surname":"Byron",
                    "jobTitle":"Engineer","officeLocation":"Building 1","mobilePhone":"+1 555 0100",
                    "preferredLanguage":"en-US","businessPhones":["+1 555 0101"],"userType":"Guest"},
                  {"id":"bare","userPrincipalName":"bare@example.test","officeLocation":null}
                ]}
                """);
        GraphDirectoryStore store = new GraphDirectoryStore(new InMemoryStorage<>(), "tenant");
        DirectorySeed.load(file, "tenant", store);

        DirectoryObject full = store.get("tenant", DirectoryEntitySet.USERS, "full").orElseThrow();
        assertEquals("Ada", full.text("givenName"));
        assertEquals("Byron", full.text("surname"));
        assertEquals("Engineer", full.text("jobTitle"));
        assertEquals("Building 1", full.text("officeLocation"));
        assertEquals("+1 555 0100", full.text("mobilePhone"));
        assertEquals("en-US", full.text("preferredLanguage"));
        assertEquals("Guest", full.text("userType"));
        assertEquals("+1 555 0101", full.props().path("businessPhones").get(0).asString());
        DirectoryObject bare = store.get("tenant", DirectoryEntitySet.USERS, "bare").orElseThrow();
        assertFalse(bare.props().has("officeLocation"));
        assertFalse(bare.props().has("businessPhones"));
        assertFalse(bare.props().has("userType"));
    }

    @Test
    void seededSecretKeyIdsAreStableGuidsAcrossDirectoryRecreation() throws Exception {
        Path file = temp.resolve("seed.json");
        Files.writeString(file, """
                {"applications":[
                  {"id":"first","appId":"aaaaaaaa-1111-1111-1111-111111111111","clientSecret":"first-secret"},
                  {"id":"second","appId":"bbbbbbbb-1111-1111-1111-111111111111","clientSecret":"second-secret"}
                ]}
                """);
        GraphDirectoryStore original = new GraphDirectoryStore(new InMemoryStorage<>(), "tenant");
        GraphDirectoryStore recreated = new GraphDirectoryStore(new InMemoryStorage<>(), "tenant");
        DirectorySeed.load(file, "tenant", original);
        DirectorySeed.load(file, "tenant", original);
        DirectorySeed.load(file, "tenant", recreated);
        assertEquals(1, original.list("tenant", DirectoryEntitySet.SERVICE_PRINCIPALS).stream()
                .filter(sp -> "aaaaaaaa-1111-1111-1111-111111111111".equals(sp.text("appId"))).count(),
                "a seeded registration has one service principal, to assign app roles on");

        String first = original.get("tenant", DirectoryEntitySet.APPLICATIONS, "first").orElseThrow()
                .props().path("passwordCredentials").get(0).path("keyId").asString();
        assertEquals(first, UUID.fromString(first).toString());
        assertEquals(first, recreated.get("tenant", DirectoryEntitySet.APPLICATIONS, "first").orElseThrow()
                .props().path("passwordCredentials").get(0).path("keyId").asString());
        String second = original.get("tenant", DirectoryEntitySet.APPLICATIONS, "second").orElseThrow()
                .props().path("passwordCredentials").get(0).path("keyId").asString();
        assertEquals(second, UUID.fromString(second).toString());
        assertNotEquals(first, second);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"users\":{}}",
            "{\"user\":[]}",
            "{\"users\":[{\"id\":\"u\"}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\",\"officeLocation\":7}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\",\"officeLocation\":\" \"}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\",\"userType\":\"Admin\"}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\",\"businessPhones\":\"1\"}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\",\"businessPhones\":[1]}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\",\"businessPhones\":[\"1\",\"2\"]}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\"},{\"id\":\"u\",\"userPrincipalName\":\"b@b\"}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\"},{\"id\":\"v\",\"userPrincipalName\":\"A@B\"}]}",
            "{\"users\":[{\"id\":\"u\",\"userPrincipalName\":\"a@b\"}],\"groups\":[{\"id\":\"g\",\"displayName\":\"Role\",\"members\":[\"missing\"]}]}"
    })
    void invalidSeedIsRejectedBeforeConfiguredObjectsAreWritten(String json) throws Exception {
        GraphDirectoryStore store = new GraphDirectoryStore(new InMemoryStorage<>(), "tenant");
        Path file = temp.resolve("seed.json");
        Files.writeString(file, json);
        assertThrows(IllegalArgumentException.class, () -> DirectorySeed.load(file, "tenant", store));
        for (DirectoryEntitySet set : DirectoryEntitySet.values()) {
            assertTrue(store.list("tenant", set).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"accountEnabled\":\"false\"", "\"passwordProfile\":null",
            "\"passwordProfile\":{\"password\":\" \"}", "\"passwordProfile\":{\"secretHash\":{}}",
            "\"passwordProfile\":{\"forceChangePasswordNextSignIn\":\"true\"}",
            "\"passwordProfile\":{\"forceChangePasswordNextSignInWithMfa\":null}"})
    void malformedPasswordProfilesFailStartupBeforeAnyConfiguredObjectsAreWritten(String properties) throws Exception {
        Path file = temp.resolve("invalid-password-seed.json");
        Files.writeString(file, "{\"users\":[{\"id\":\"first\",\"userPrincipalName\":\"first@example.test\"},"
                + "{\"id\":\"invalid\",\"userPrincipalName\":\"invalid@example.test\"," + properties + "}]}");
        GraphDirectoryStore store = new GraphDirectoryStore(new InMemoryStorage<>(), "tenant", file.toString());
        assertThrows(IllegalArgumentException.class, store::seed);
        assertTrue(store.get("tenant", DirectoryEntitySet.USERS, "first").isEmpty());
        assertTrue(store.get("tenant", DirectoryEntitySet.USERS, "invalid").isEmpty());
    }

    @Test
    void selectedTenantDoesNotWriteIntoTheDefaultDirectory() throws Exception {
        GraphDirectoryStore store = new GraphDirectoryStore(new InMemoryStorage<>(), "default");
        Path file = temp.resolve("seed.json");
        Files.writeString(file, """
                {"tenantId":"other","users":[{"id":"u","userPrincipalName":"user@example.test"}]}
                """);
        DirectorySeed.load(file, "default", store);
        assertTrue(store.get("default", DirectoryEntitySet.USERS, "u").isEmpty());
        assertTrue(store.get("other", DirectoryEntitySet.USERS, "u").isPresent());
    }

    @Test
    void parserErrorsDoNotExposeSeedSecrets() throws Exception {
        GraphDirectoryStore store = new GraphDirectoryStore(new InMemoryStorage<>(), "tenant");
        Path file = temp.resolve("seed.json");
        Files.writeString(file, "{\"clientSecret\":\"private-example-secret\",broken}");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DirectorySeed.load(file, "tenant", store));
        assertFalse(error.toString().contains("private-example-secret"));
        assertNull(error.getCause());
    }
}
