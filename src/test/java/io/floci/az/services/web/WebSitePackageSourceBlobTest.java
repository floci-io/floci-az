package io.floci.az.services.web;

import io.floci.az.core.auth.UserDelegationKeyMaterial;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A package URL that names a floci blob is read as a Get Blob of that URL: the SAS, snapshot, customer-provided key
 * and path rules are the Blob service's own.
 */
@QuarkusTest
class WebSitePackageSourceBlobTest {

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String CONTAINER = "pkgs";
    private static final String HOST = "https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER + "/";
    private static final String CUSTOMER_PROVIDED_KEY = "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=";
    private static final String CUSTOMER_PROVIDED_KEY_SHA256 = "hhAJ7E1Zn6sfQKvHbm+JiAz/WDPHnFSMmfkEXxkc2Qs=";

    @Inject
    WebSitePackageSource source;

    @Inject
    UserDelegationKeyMaterial keyMaterial;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
    }

    private static void putBlob(String name, String content) {
        given().urlEncodingEnabled(false)
            .header("x-ms-blob-type", "BlockBlob")
            .body(content)
            .when().put("/" + ACCOUNT + "/" + CONTAINER + "/" + name)
            .then().statusCode(201);
    }

    private String read(String url) throws IOException {
        try (InputStream in = source.open(url)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void aBlobWithoutASasIsRead() throws IOException {
        putBlob("app.zip", "v1");

        assertEquals("v1", read(HOST + "app.zip"));
    }

    @Test
    void aBlobIsReadWithAValidSas() throws IOException {
        putBlob("app.zip", "v1");

        assertEquals("v1", read(HOST + "app.zip?" + sas("app.zip", OffsetDateTime.now(ZoneOffset.UTC).plusHours(1))));
    }

    @Test
    void aSasWhoseSignatureDoesNotMatchIsRefusedAndNotShown() {
        putBlob("app.zip", "v1");
        String forged = sas("app.zip", OffsetDateTime.now(ZoneOffset.UTC).plusHours(1))
            .replaceAll("sig=[^&]+", "sig=Zm9yZ2VkLXNpZ25hdHVyZQ%3D%3D");

        IOException failure = assertThrows(IOException.class, () -> read(HOST + "app.zip?" + forged));

        assertTrue(failure.getMessage().contains("answered 403"), failure.getMessage());
        assertFalse(failure.getMessage().contains("sig="), failure.getMessage());
    }

    @Test
    void anExpiredSasIsRefused() {
        putBlob("app.zip", "v1");
        String expired = sas("app.zip", OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1));

        IOException failure = assertThrows(IOException.class, () -> read(HOST + "app.zip?" + expired));

        assertTrue(failure.getMessage().contains("answered 403"), failure.getMessage());
    }

    @Test
    void aSnapshotUrlRunsTheSnapshotNotTheCurrentBlob() throws IOException {
        putBlob("app.zip", "pinned");
        String snapshot = given()
            .when().put("/{account}/{container}/app.zip?comp=snapshot", ACCOUNT, CONTAINER)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");
        putBlob("app.zip", "newer");

        assertEquals("pinned", read(HOST + "app.zip?snapshot=" + snapshot));
        assertEquals("newer", read(HOST + "app.zip"));
        IOException missing = assertThrows(IOException.class,
            () -> read(HOST + "app.zip?snapshot=2020-01-01T00:00:00.0000000Z"));
        assertTrue(missing.getMessage().contains("answered 404"), missing.getMessage());
    }

    @Test
    void aBlobWrittenWithACustomerProvidedKeyIsRefused() {
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body("secret package")
            .when().put("/{account}/{container}/app.zip", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        IOException failure = assertThrows(IOException.class, () -> read(HOST + "app.zip"));

        assertTrue(failure.getMessage().contains("BlobUsesCustomerSpecifiedEncryption"), failure.getMessage());
    }

    @Test
    void emptyAndDotSegmentsSelectTheBlobGetBlobSelects() {
        putBlob("releases/app.zip", "single");
        putBlob("releases/beta/app.zip", "beta");

        for (String path : List.of("releases/app.zip", "releases//app.zip", "releases/./app.zip",
                "other/../releases/app.zip", "releases/beta//app.zip", "releases/beta/../app.zip")) {
            io.restassured.response.Response get = given().urlEncodingEnabled(false)
                .when().get("/" + ACCOUNT + "/" + CONTAINER + "/" + path);
            String expected = get.statusCode() == 200 ? get.asString() : "answered " + get.statusCode();
            String actual;
            try {
                actual = read(HOST + path);
            } catch (IOException e) {
                actual = e.getMessage().replaceAll(".*(answered \\d+).*", "$1");
            }
            assertEquals(expected, actual, "the package of " + path + " is the blob Get Blob reads");
        }
    }

    @Test
    void aMissingBlobFailsWithoutItsSas() {
        IOException failure = assertThrows(IOException.class, () -> read(HOST + "app.zip?sig=secret"));

        assertTrue(failure.getMessage().contains(HOST + "app.zip"), failure.getMessage());
        assertFalse(failure.getMessage().contains("secret"), failure.getMessage());
    }

    /** A user delegation SAS that reads {@code blobName}, signed with the emulator's delegation key. */
    private String sas(String blobName, OffsetDateTime expiry) {
        OffsetDateTime start = expiry.minusHours(2).withNano(0);
        String st = start.toString();
        String se = expiry.withNano(0).toString();
        String version = "2024-11-04";
        String stringToSign = String.join("\n",
            "r", st, se, "/blob/" + ACCOUNT + "/" + CONTAINER + "/" + blobName,
            UserDelegationKeyMaterial.SIGNED_OBJECT_ID, UserDelegationKeyMaterial.SIGNED_TENANT_ID,
            st, se, "b", version,
            "", "", "", "", "", version, "b", "", "", "", "", "", "", "");
        return "sv=" + version + "&st=" + st + "&se=" + se
            + "&skoid=" + UserDelegationKeyMaterial.SIGNED_OBJECT_ID
            + "&sktid=" + UserDelegationKeyMaterial.SIGNED_TENANT_ID
            + "&skt=" + st + "&ske=" + se + "&sks=b&skv=" + version
            + "&sr=b&sp=r&sig=" + java.net.URLEncoder.encode(hmac(keyMaterial.signingKeyForAccount(ACCOUNT),
                stringToSign), StandardCharsets.UTF_8);
    }

    private static String hmac(String base64Key, String stringToSign) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(base64Key), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to sign test SAS", e);
        }
    }
}
