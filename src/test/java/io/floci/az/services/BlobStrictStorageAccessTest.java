package io.floci.az.services;

import io.floci.az.core.auth.UserDelegationKeyMaterial;
import io.floci.az.services.entra.EntraStore;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * {@code parity-overrides.strict-storage-access} on its own: every Blob request needs a credential the account's keys
 * or the emulator's Entra signed, or a container whose public access level allows the anonymous read.
 */
@QuarkusTest
@TestProfile(BlobStrictStorageAccessTest.StrictAuthProfile.class)
class BlobStrictStorageAccessTest {

    public static class StrictAuthProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.parity-overrides.strict-storage-access", "true");
        }
    }

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String DEV_KEY =
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";
    private static final String OTHER_KEY = Base64.getEncoder().encodeToString(new byte[64]);
    private static final String VERSION = "2025-01-05";

    @Inject
    UserDelegationKeyMaterial keyMaterial;

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void anonymousRequestsToAPrivateContainerAreRefused() {
        createContainer("private-c", null);
        putBlob("private-c", "a.txt", "secret");

        given().get("/" + ACCOUNT + "/private-c/a.txt").then().statusCode(403)
                .body(containsString("AuthorizationFailure"));
        given().head("/" + ACCOUNT + "/private-c/a.txt").then().statusCode(403);
        given().get("/" + ACCOUNT + "/private-c?restype=container&comp=list").then().statusCode(403);
        given().get("/" + ACCOUNT + "?comp=list").then().statusCode(403);
        given().header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/private-c/b.txt").then().statusCode(403);
        given().delete("/" + ACCOUNT + "/private-c/a.txt").then().statusCode(403);

        signed("GET", "/private-c/a.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/private-c/a.txt")
                .then().statusCode(200).body(equalTo("secret"));
    }

    @Test
    void sharedKeyWithTheWrongKeyOrAccountIsRefused() {
        createContainer("keys-c", null);
        signed("PUT", "/keys-c", Map.of("restype", "container"), null, OTHER_KEY)
                .put("/" + ACCOUNT + "/keys-c-2?restype=container").then().statusCode(403);
        given().header("x-ms-version", VERSION).header("x-ms-date", now())
                .header("Authorization", "SharedKey otheraccount:" + Base64.getEncoder().encodeToString(new byte[32]))
                .get("/" + ACCOUNT + "/keys-c?restype=container").then().statusCode(403);
    }

    @Test
    void onlyABearerTokenTheEmulatorIssuedForStorageIsAccepted() {
        createContainer("bearer-c", null);
        putBlob("bearer-c", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/bearer-c/a.txt";

        given().auth().oauth2(tokenFor("https://storage.azure.com")).get(blob).then().statusCode(200)
                .body(equalTo("secret"));
        given().header("Authorization", "Bearer anything").get(blob).then().statusCode(401)
                .body(containsString("InvalidAuthenticationInfo"));
        given().auth().oauth2(tokenFor("https://vault.azure.net")).get(blob).then().statusCode(401);
    }

    @Test
    void aTamperedSharedKeyRequestIsRefused() {
        createContainer("tamper-c", null);
        // Signed for one blob, sent to another.
        signed("GET", "/tamper-c/a.txt", Map.of(), null, DEV_KEY)
                .get("/" + ACCOUNT + "/tamper-c/b.txt").then().statusCode(403);
    }

    @Test
    void aJunkSasCannotReachOperationsWithoutTheirOwnSasCheck() {
        createContainer("junk-c", null);
        putBlob("junk-c", "a.txt", "secret");
        String junk = "sv=" + VERSION + "&sig=junk&sr=b&sp=rwdl&se=2099-01-01T00:00:00Z";
        String base = "/" + ACCOUNT;

        given().get(base + "?restype=service&comp=properties&" + junk).then().statusCode(403);
        given().put(base + "?restype=service&comp=properties&" + junk).then().statusCode(403);
        given().post(base + "?restype=service&comp=userdelegationkey&" + junk).then().statusCode(403);
        given().put(base + "/junk-c2?restype=container&" + junk).then().statusCode(403);
        given().get(base + "/junk-c?restype=container&comp=list&" + junk).then().statusCode(403);
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "15")
                .put(base + "/junk-c/a.txt?comp=lease&" + junk).then().statusCode(403);
        given().header("x-ms-meta-x", "1").put(base + "/junk-c/a.txt?comp=metadata&" + junk).then().statusCode(403);
        given().contentType("multipart/mixed; boundary=batch_x").body("--batch_x--".getBytes())
                .post(base + "/junk-c?restype=container&comp=batch&" + junk).then().statusCode(403);
        given().get(base + "/junk-c/a.txt?" + junk).then().statusCode(403);
    }

    @Test
    void anAccountSasNeedsAnAccountKeySignatureAtTheServiceLevel() {
        createContainer("acct-c", null);
        String expiry = Instant.now().plusSeconds(3600).toString().replaceAll("\\.\\d+Z$", "Z");
        String fields = ACCOUNT + "\nl\nb\ns\n\n" + expiry + "\n\nhttps,http\n2022-11-02\n\n";
        Map<String, String> query = Map.of("comp", "list", "sv", "2022-11-02", "ss", "b", "srt", "s", "sp", "l",
                "se", expiry, "spr", "https,http");

        given().queryParams(query).queryParam("sig", hmac(DEV_KEY, fields)).get("/" + ACCOUNT)
                .then().statusCode(200).body(containsString("acct-c"));
        given().queryParams(query).queryParam("sig", hmac(OTHER_KEY, fields)).get("/" + ACCOUNT)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aUserDelegationSasIsCheckedAtTheGate() {
        createContainer("ud-c", null);
        putBlob("ud-c", "a.txt", "secret");

        given().queryParams(userDelegationSas("ud-c", "a.txt", keyMaterial.signingKeyForAccount(ACCOUNT)))
                .get("/" + ACCOUNT + "/ud-c/a.txt").then().statusCode(200).body(equalTo("secret"));
        given().queryParams(userDelegationSas("ud-c", "a.txt", OTHER_KEY))
                .get("/" + ACCOUNT + "/ud-c/a.txt").then().statusCode(403);
    }

    @Test
    void anonymousDataLakeRequestsAreRefusedToo() {
        createContainer("dfs-c", null);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
                .head("/dfs-c?resource=filesystem").then().statusCode(403);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
                .put("/dfs-c/new-dir?resource=directory").then().statusCode(403);
    }

    @Test
    void anUnknownPublicAccessValueStaysPrivate() {
        createContainer("odd-level", "everyone");
        putBlob("odd-level", "a.txt", "secret");
        given().get("/" + ACCOUNT + "/odd-level/a.txt").then().statusCode(403);
    }

    @Test
    void blobLevelPublicAccessAllowsAnonymousBlobReadsOnly() {
        createContainer("pub-blob", "blob");
        putBlob("pub-blob", "a.txt", "hello");

        given().get("/" + ACCOUNT + "/pub-blob/a.txt").then().statusCode(200).body(equalTo("hello"));
        given().head("/" + ACCOUNT + "/pub-blob/a.txt").then().statusCode(200);
        given().get("/" + ACCOUNT + "/pub-blob?restype=container&comp=list").then().statusCode(403);
        given().get("/" + ACCOUNT + "/pub-blob/a.txt?comp=tags").then().statusCode(403);
        given().header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/pub-blob/b.txt").then().statusCode(403);
        given().delete("/" + ACCOUNT + "/pub-blob/a.txt").then().statusCode(403);
    }

    @Test
    void containerLevelPublicAccessAlsoAllowsAnonymousListing() {
        createContainer("pub-cont", "container");
        putBlob("pub-cont", "a.txt", "hello");

        given().get("/" + ACCOUNT + "/pub-cont?restype=container&comp=list").then().statusCode(200);
        given().get("/" + ACCOUNT + "/pub-cont?restype=container").then().statusCode(200)
                .header("x-ms-blob-public-access", "container");
        given().get("/" + ACCOUNT + "?comp=list").then().statusCode(403);
    }

    @Test
    void anonymousCallersCannotReadOrChangeAContainerAcl() {
        createContainer("acl-public", "container");

        given().get("/" + ACCOUNT + "/acl-public?restype=container&comp=acl").then().statusCode(403)
                .body(containsString("AuthorizationFailure"));
        given().put("/" + ACCOUNT + "/acl-public?restype=container&comp=acl").then().statusCode(403);
    }

    @Test
    void makingAContainerPrivateThroughItsAclEndsAnonymousReads() {
        createContainer("acl-flip", "blob");
        putBlob("acl-flip", "a.txt", "open");
        given().get("/" + ACCOUNT + "/acl-flip/a.txt").then().statusCode(200);

        signed("PUT", "/acl-flip", Map.of("restype", "container", "comp", "acl"), null, DEV_KEY)
                .put("/" + ACCOUNT + "/acl-flip?restype=container&comp=acl").then().statusCode(200);

        given().get("/" + ACCOUNT + "/acl-flip/a.txt").then().statusCode(403);
    }

    @Test
    void aSasNamingAStoredPolicyPassesTheGateOnlyWhileThePolicyExists() {
        createContainer("acl-si", null);
        putBlob("acl-si", "a.txt", "kept");
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        byte[] acl = ("<SignedIdentifiers><SignedIdentifier><Id>p1</Id><AccessPolicy><Expiry>" + expiry
                + "</Expiry><Permission>r</Permission></AccessPolicy></SignedIdentifier></SignedIdentifiers>")
                .getBytes(StandardCharsets.UTF_8);
        signed("PUT", "/acl-si", Map.of("restype", "container", "comp", "acl"), acl, DEV_KEY)
                .put("/" + ACCOUNT + "/acl-si?restype=container&comp=acl").then().statusCode(200);

        given().queryParams(storedPolicySas("acl-si", "p1")).get("/" + ACCOUNT + "/acl-si/a.txt")
                .then().statusCode(200).body(equalTo("kept"));
        given().queryParams(storedPolicySas("acl-si", "nope")).get("/" + ACCOUNT + "/acl-si/a.txt")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    private static void createContainer(String name, String publicAccess) {
        TreeMap<String, String> ms = new TreeMap<>();
        if (publicAccess != null) {
            ms.put("x-ms-blob-public-access", publicAccess);
        }
        signedWith(ms, "PUT", "/" + name, Map.of("restype", "container"), null, DEV_KEY)
                .put("/" + ACCOUNT + "/" + name + "?restype=container").then().statusCode(201);
    }

    private static void putBlob(String container, String blob, String content) {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        signedWith(new TreeMap<>(Map.of("x-ms-blob-type", "BlockBlob")), "PUT", "/" + container + "/" + blob,
                Map.of(), body, DEV_KEY)
                .put("/" + ACCOUNT + "/" + container + "/" + blob).then().statusCode(201);
    }

    private static RequestSpecification signed(String method, String resource, Map<String, String> query,
                                               byte[] body, String key) {
        return signedWith(new TreeMap<>(), method, resource, query, body, key);
    }

    /**
     * Signs like the Azure SDKs do for a path-style emulator URL: the canonicalized resource repeats the account
     * ({@code /account/account/container/blob}).
     */
    private static RequestSpecification signedWith(TreeMap<String, String> msHeaders, String method, String resource,
                                                   Map<String, String> query, byte[] body, String key) {
        msHeaders.put("x-ms-date", now());
        msHeaders.put("x-ms-version", VERSION);
        String contentType = body == null ? "" : "application/octet-stream";
        String contentLength = body == null || body.length == 0 ? "" : Integer.toString(body.length);
        StringBuilder toSign = new StringBuilder(method).append('\n')
                .append("\n\n").append(contentLength).append("\n\n").append(contentType)
                .append("\n\n\n\n\n\n\n");
        msHeaders.forEach((n, v) -> toSign.append(n).append(':').append(v).append('\n'));
        toSign.append('/').append(ACCOUNT).append('/').append(ACCOUNT).append(resource);
        new TreeMap<>(query).forEach((n, v) -> toSign.append('\n').append(n).append(':').append(v));

        RequestSpecification spec = given().config(RestAssured.config().encoderConfig(
                EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)));
        msHeaders.forEach(spec::header);
        spec.header("Authorization", "SharedKey " + ACCOUNT + ":" + hmac(key, toSign.toString()));
        if (body != null) {
            spec.contentType(contentType).body(body);
        }
        return spec;
    }

    private static String tokenFor(String resource) {
        return given().formParam("grant_type", "client_credentials")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
                .formParam("scope", resource + "/.default")
                .when().post("/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token")
                .then().statusCode(200).extract().path("access_token");
    }

    /** A user delegation SAS (version 2019-12-12 layout) for one blob, read permission, signed with {@code key}. */
    private static Map<String, String> userDelegationSas(String container, String blob, String key) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).withNano(0);
        String st = now.minusMinutes(5).toString();
        String se = now.plusHours(1).toString();
        String version = "2019-12-12";
        String stringToSign = String.join("\n", "r", st, se, "/blob/" + ACCOUNT + "/" + container + "/" + blob,
                UserDelegationKeyMaterial.SIGNED_OBJECT_ID, UserDelegationKeyMaterial.SIGNED_TENANT_ID, st, se, "b",
                version, "", "", version, "b", "", "", "", "", "", "");
        return Map.ofEntries(Map.entry("sv", version), Map.entry("st", st), Map.entry("se", se),
                Map.entry("skoid", UserDelegationKeyMaterial.SIGNED_OBJECT_ID),
                Map.entry("sktid", UserDelegationKeyMaterial.SIGNED_TENANT_ID), Map.entry("skt", st),
                Map.entry("ske", se), Map.entry("sks", "b"), Map.entry("skv", version), Map.entry("sr", "b"),
                Map.entry("sp", "r"), Map.entry("sig", hmac(key, stringToSign)));
    }

    /**
     * A container service SAS (2020-12-06 layout) that takes its permissions and expiry from stored policy
     * {@code id}.
     */
    private static Map<String, String> storedPolicySas(String container, String id) {
        String version = "2020-12-06";
        String stringToSign = String.join("\n", "", "", "", "/blob/" + ACCOUNT + "/" + container, id, "", "",
                version, "c", "", "", "", "", "", "", "");
        return Map.of("sv", version, "sr", "c", "si", id, "sig", hmac(DEV_KEY, stringToSign));
    }

    private static String now() {
        return DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.now().atOffset(ZoneOffset.UTC));
    }

    private static String hmac(String key, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
