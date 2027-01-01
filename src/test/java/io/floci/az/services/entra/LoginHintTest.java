package io.floci.az.services.entra;

import io.floci.core.json.CoreJackson;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Who {@code login_hint} signs in at the authorize endpoint. */
@QuarkusTest
class LoginHintTest {

    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String REDIRECT = "https://app.local/callback";

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String address = "Ana." + run + "@Partner.test";
    private final List<String> users = new ArrayList<>();

    @Inject
    GraphDirectoryStore store;

    @AfterEach
    void cleanUp() {
        users.forEach(id -> store.delete(TENANT, DirectoryEntitySet.USERS, id));
    }

    @Test
    void aGuestSignsInWithTheirOwnAddress() {
        String guest = user("ana." + run + "_partner.test#EXT#@example.test", address);
        assertEquals(guest, signedIn(address));
        assertEquals(guest, signedIn(address.toUpperCase(Locale.ROOT)));
        assertEquals(guest, signedIn("ana." + run + "_partner.test#ext#@example.test"));
    }

    @Test
    void aUserPrincipalNameWinsOverAnotherUsersMail() {
        user("first-" + run + "@example.test", address);
        String named = user(address, null);
        assertEquals(named, signedIn(address));
    }

    @Test
    void anAddressTwoUsersShareNamesNeither() {
        user("first-" + run + "@example.test", address);
        user("second-" + run + "@example.test", address.toLowerCase(Locale.ROOT));
        assertEquals(EntraStore.DEV_USER_OBJECT_ID, signedIn(address));
    }

    @Test
    void aDotlessIIsAnotherLetter() {
        user("first-" + run + "@example.test", "ana@d\u0131-" + run + ".test");
        assertEquals(EntraStore.DEV_USER_OBJECT_ID, signedIn("ana@di-" + run + ".test"));
    }

    @Test
    void anUnknownOrAbsentHintSignsInTheDevUser() {
        user("someone-" + run + "@example.test", null);
        assertEquals(EntraStore.DEV_USER_OBJECT_ID, signedIn("nobody-" + run + "@example.test"));
        assertEquals(EntraStore.DEV_USER_OBJECT_ID, signedIn(""));
        assertEquals(EntraStore.DEV_USER_OBJECT_ID, signedIn(null));
    }

    private String user(String principalName, String mail) {
        String id = UUID.randomUUID().toString();
        users.add(id);
        store.put(GraphDirectoryStore.user(TENANT, id, principalName, "Test user", mail));
        return id;
    }

    /** The {@code oid} of the ID token an authorization request with {@code loginHint} leads to. */
    private static String signedIn(String loginHint) {
        RequestSpecification request = given().redirects().follow(false)
                .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
                .queryParam("redirect_uri", REDIRECT)
                .queryParam("scope", "openid");
        if (loginHint != null) {
            request.queryParam("login_hint", loginHint);
        }
        String query = URI.create(request.when().get("/{tenant}/oauth2/v2.0/authorize", TENANT)
                .then().statusCode(302).extract().header("Location")).getQuery();
        String idToken = given().contentType("application/x-www-form-urlencoded")
                .formParam("grant_type", "authorization_code")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("redirect_uri", REDIRECT)
                .formParam("code", query.replaceAll("(?:.*&)?code=([^&]+).*", "$1"))
                .when().post("/{tenant}/oauth2/v2.0/token", TENANT)
                .then().statusCode(200).extract().path("id_token");
        return CoreJackson.jsonMapper().readTree(Base64.getUrlDecoder().decode(idToken.split("\\.")[1]))
                .path("oid").asString();
    }
}
