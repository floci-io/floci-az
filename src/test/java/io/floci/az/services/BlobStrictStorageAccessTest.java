package io.floci.az.services;

import io.floci.az.core.auth.UserDelegationKeyMaterial;
import io.floci.az.services.entra.EntraStore;
import io.floci.az.testing.StorageSigning;
import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.DEV_KEY;
import static io.floci.az.testing.StorageSigning.OTHER_KEY;
import static io.floci.az.testing.StorageSigning.hmac;
import static io.floci.az.testing.StorageSigning.now;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * {@code parity-overrides.strict-storage-access} on its own: every Blob request needs a credential the account's keys
 * or the emulator's Entra signed, or a container whose public access level allows the anonymous read.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class BlobStrictStorageAccessTest {

    private static final Matcher<String> CHALLENGE = matchesPattern(
            "Bearer authorization_uri=http://[^ ]+/00000000-0000-0000-0000-000000000002/oauth2/authorize "
                    + "resource_id=https://storage\\.azure\\.com");

    private static final String VERSION = "2025-01-05";
    private static final String ARM_ACCOUNT = "/subscriptions/sub-strict/resourceGroups/rg-strict"
            + "/providers/Microsoft.Storage/storageAccounts/" + ACCOUNT;
    private static final String ARM_CONTAINERS = ARM_ACCOUNT + "/blobServices/default/containers/";
    private static final String ARM_API = "?api-version=2023-01-01";

    @Inject
    UserDelegationKeyMaterial keyMaterial;

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    /** Deleting the shared default account closes it for writes, which must not outlast the test. */
    @AfterEach
    void reopenTheDefaultAccount() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    /**
     * On an account that allows public access, Azure answers a refused anonymous request {@code 401} from service
     * version 2019-12-12 (Learn, "Prevent anonymous read access"), with the code the Java SDK's recorded tests show.
     */
    @Test
    void anonymousRequestsToAPrivateContainerAreRefused() {
        createContainer("private-c", null);
        putBlob("private-c", "a.txt", "secret");

        given().header("x-ms-version", VERSION).get("/" + ACCOUNT + "/private-c/a.txt").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE)
                .body(containsString("Server failed to authenticate the request."));
        given().head("/" + ACCOUNT + "/private-c/a.txt").then().statusCode(401)
                .header("WWW-Authenticate", CHALLENGE);
        given().get("/" + ACCOUNT + "/private-c?restype=container&comp=list").then().statusCode(401);
        given().get("/" + ACCOUNT + "?comp=list").then().statusCode(401);
        given().header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/private-c/b.txt").then().statusCode(401);
        given().delete("/" + ACCOUNT + "/private-c/a.txt").then().statusCode(401);

        signed("GET", "/private-c/a.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/private-c/a.txt")
                .then().statusCode(200).body(equalTo("secret"));
    }

    @Test
    void sharedKeyWithTheWrongKeyOrAccountIsRefused() {
        createContainer("keys-c", null);
        signed("PUT", "/keys-c", Map.of("restype", "container"), null, OTHER_KEY)
                .put("/" + ACCOUNT + "/keys-c-2?restype=container").then().statusCode(403)
                .header("WWW-Authenticate", nullValue());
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
                .get("/" + ACCOUNT + "/tamper-c/b.txt").then().statusCode(403)
                .header("WWW-Authenticate", nullValue());
    }

    @Test
    void aJunkSasCannotReachOperationsWithoutTheirOwnSasCheck() {
        createContainer("junk-c", null);
        putBlob("junk-c", "a.txt", "secret");
        String junk = "sv=" + VERSION + "&sig=junk&sr=b&sp=rwdl&se=2099-01-01T00:00:00Z";
        String base = "/" + ACCOUNT;

        // A service SAS reaches nothing at the service level, whatever it carries.
        given().get(base + "?restype=service&comp=properties&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure")
                .header("WWW-Authenticate", nullValue());
        given().put(base + "?restype=service&comp=properties&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure");
        given().post(base + "?restype=service&comp=userdelegationkey&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure");
        // Below the service level its signature is checked first.
        given().put(base + "/junk-c2?restype=container&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
        given().get(base + "/junk-c?restype=container&comp=list&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "15")
                .put(base + "/junk-c/a.txt?comp=lease&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
        given().header("x-ms-meta-x", "1").put(base + "/junk-c/a.txt?comp=metadata&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
        given().contentType("multipart/mixed; boundary=batch_x").body("--batch_x--".getBytes())
                .post(base + "/junk-c?restype=container&comp=batch&" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
        given().get(base + "/junk-c/a.txt?" + junk).then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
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
        // Lease Blob has no permission check of its own, so only the gate can refuse a forged one.
        given().queryParams(userDelegationSas("ud-c", "a.txt", "w", OTHER_KEY))
                .header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "15")
                .put("/" + ACCOUNT + "/ud-c/a.txt?comp=lease").then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
        given().queryParams(userDelegationSas("ud-c", "a.txt", "w", keyMaterial.signingKeyForAccount(ACCOUNT)))
                .header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "15")
                .put("/" + ACCOUNT + "/ud-c/a.txt?comp=lease").then().statusCode(201);
    }

    @Test
    void aRefusedBearerTokenCarriesTheChallenge() {
        createContainer("bearer-c", null);
        putBlob("bearer-c", "a.txt", "secret");

        given().auth().oauth2("anything").get("/" + ACCOUNT + "/bearer-c/a.txt").then().statusCode(401)
                .header("WWW-Authenticate", CHALLENGE);
    }

    /**
     * The challenge is followed the way a client would: an authorization code from the advertised v1
     * {@code authorization_uri}, asked for the advertised {@code resource_id}, redeemed at the tenant's v1 token
     * endpoint, gives a token the gate accepts.
     */
    @Test
    void theChallengesAuthorizationUriIssuesATokenTheGateAccepts() {
        createContainer("challenge-c", null);
        putBlob("challenge-c", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/challenge-c/a.txt";

        String challenge = given().get(blob).then().statusCode(401).extract().header("WWW-Authenticate");
        Map<String, String> parameters = challengeParameters(challenge);
        URI authorize = URI.create(parameters.get("authorization_uri"));

        String location = given().redirects().follow(false)
                .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
                .queryParam("redirect_uri", "https://app.local/callback")
                .queryParam("response_type", "code")
                .queryParam("resource", parameters.get("resource_id"))
                .get(authorize.getPath()).then().statusCode(302).extract().header("Location");
        String code = URI.create(location).getQuery().replaceFirst("^code=([^&]+).*$", "$1");
        String token = given().formParam("grant_type", "authorization_code")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("redirect_uri", "https://app.local/callback")
                .formParam("code", code)
                .post(authorize.getPath().replace("/oauth2/authorize", "/oauth2/token"))
                .then().statusCode(200).extract().path("access_token");

        given().auth().oauth2(token).header("x-ms-version", VERSION).get(blob).then().statusCode(200)
                .body(equalTo("secret"));
    }

    /**
     * A host-style request's challenge must not name the storage host as the authority: that host routes to storage
     * before Entra, so following the advertised {@code authorization_uri} would never reach the sign-in page.
     */
    @Test
    void aHostStyleChallengesAuthorizationUriReachesEntra() {
        createContainer("host-c", null);
        putBlob("host-c", "a.txt", "secret");

        String challenge = given().header("Host", ACCOUNT + ".blob.core.windows.net").get("/host-c/a.txt")
                .then().statusCode(401).extract().header("WWW-Authenticate");
        URI authorize = URI.create(challengeParameters(challenge).get("authorization_uri"));

        given().redirects().follow(false).header("Host", authorize.getAuthority())
                .queryParam("client_id", EntraStore.DEV_CLIENT_ID)
                .queryParam("redirect_uri", "https://app.local/callback")
                .queryParam("response_type", "code")
                .queryParam("resource", challengeParameters(challenge).get("resource_id"))
                .get(authorize.getPath()).then().statusCode(302);
    }

    private static Map<String, String> challengeParameters(String challenge) {
        Map<String, String> parameters = new HashMap<>();
        for (String part : challenge.substring("Bearer ".length()).split(" ")) {
            int eq = part.indexOf('=');
            parameters.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return parameters;
    }

    @Test
    void anonymousDataLakeRequestsAreRefusedToo() {
        createContainer("dfs-c", null);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
                .head("/dfs-c?resource=filesystem").then().statusCode(401)
                .header("WWW-Authenticate", CHALLENGE);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
                .put("/dfs-c/new-dir?resource=directory").then().statusCode(401);
    }

    @Test
    void anUnknownPublicAccessValueIsRefusedAndCreatesNoContainer() {
        TreeMap<String, String> ms = new TreeMap<>();
        ms.put("x-ms-blob-public-access", "everyone");
        signedWith(ms, "PUT", "/odd-level", Map.of("restype", "container"), null, DEV_KEY)
                .put("/" + ACCOUNT + "/odd-level?restype=container").then().statusCode(400)
                .header("x-ms-error-code", "InvalidHeaderValue");
        signed("GET", "/odd-level", Map.of("restype", "container"), null, DEV_KEY)
                .get("/" + ACCOUNT + "/odd-level?restype=container").then().statusCode(404);
    }

    @Test
    void blobLevelPublicAccessAllowsAnonymousBlobReadsOnly() {
        createContainer("pub-blob", "blob");
        putBlob("pub-blob", "a.txt", "hello");

        given().get("/" + ACCOUNT + "/pub-blob/a.txt").then().statusCode(200).body(equalTo("hello"));
        given().head("/" + ACCOUNT + "/pub-blob/a.txt").then().statusCode(200);
        given().get("/" + ACCOUNT + "/pub-blob?restype=container&comp=list").then().statusCode(401);
        given().get("/" + ACCOUNT + "/pub-blob/a.txt?comp=tags").then().statusCode(401);
        given().header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/pub-blob/b.txt").then().statusCode(401);
        given().delete("/" + ACCOUNT + "/pub-blob/a.txt").then().statusCode(401);
    }

    /**
     * A malformed {@code X-Forwarded-Proto} must not turn the gate's answer into a server error: a public read is
     * still served, and a refused one still gets its challenged 401, with the transport's scheme.
     */
    @Test
    void aForwardedProtoOfOnlyCommasKeepsTheGatesAnswers() {
        createContainer("pub-comma", "blob");
        putBlob("pub-comma", "a.txt", "hello");

        given().header("X-Forwarded-Proto", ",").get("/" + ACCOUNT + "/pub-comma/a.txt").then().statusCode(200)
                .body(equalTo("hello"));
        given().header("X-Forwarded-Proto", ",").get("/" + ACCOUNT + "/pub-comma?restype=container&comp=list")
                .then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE);
    }

    @Test
    void containerLevelPublicAccessAlsoAllowsAnonymousListing() {
        createContainer("pub-cont", "container");
        putBlob("pub-cont", "a.txt", "hello");

        given().get("/" + ACCOUNT + "/pub-cont?restype=container&comp=list").then().statusCode(200);
        given().get("/" + ACCOUNT + "/pub-cont?restype=container").then().statusCode(200)
                .header("x-ms-blob-public-access", "container");
        given().get("/" + ACCOUNT + "?comp=list").then().statusCode(401);
    }

    @Test
    void aBlobLevelSetThroughArmAllowsAnonymousBlobReads() {
        createContainer("arm-pub", null);
        putBlob("arm-pub", "a.txt", "hello");
        given().get("/" + ACCOUNT + "/arm-pub/a.txt").then().statusCode(401);

        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Blob\"}}")
                .put(ARM_CONTAINERS + "arm-pub" + ARM_API).then().statusCode(200)
                .body("properties.publicAccess", equalTo("Blob"));

        given().get("/" + ACCOUNT + "/arm-pub/a.txt").then().statusCode(200).body(equalTo("hello"));
        given().get("/" + ACCOUNT + "/arm-pub?restype=container&comp=list").then().statusCode(401);
        signed("GET", "/arm-pub", Map.of("restype", "container", "comp", "acl"), null, DEV_KEY)
                .get("/" + ACCOUNT + "/arm-pub?restype=container&comp=acl").then().statusCode(200)
                .header("x-ms-blob-public-access", "blob");
        given().get(ARM_CONTAINERS + "arm-pub" + ARM_API).then().statusCode(200)
                .body("properties.publicAccess", equalTo("Blob"));
    }

    @Test
    void anonymousCallersCannotReadOrChangeAContainerAcl() {
        createContainer("acl-public", "container");

        given().get("/" + ACCOUNT + "/acl-public?restype=container&comp=acl").then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
        given().put("/" + ACCOUNT + "/acl-public?restype=container&comp=acl").then().statusCode(401);
    }

    /**
     * Learn's anonymous access page: anonymous callers can't read container metadata, even in a container-level public
     * container. Get and Set Container Metadata are refused; Get Container Properties is checked in
     * {@link #anonymousContainerPropertiesLeaveOutTheMetadata}.
     */
    @Test
    void anonymousCallersCannotReadOrChangeContainerMetadata() {
        createContainer("meta-public", "container");
        String metadata = "/" + ACCOUNT + "/meta-public?restype=container&comp=metadata";

        given().get(metadata).then().statusCode(401).body(containsString("NoAuthenticationInformation"));
        given().head(metadata).then().statusCode(401);
        given().header("x-ms-meta-x", "1").put(metadata).then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
    }

    /**
     * Learn's anonymous access page: an anonymous caller reads a container-level public container's properties, but
     * not its metadata, so Get Container Properties leaves out the {@code x-ms-meta-*} headers for that caller only.
     */
    @Test
    void anonymousContainerPropertiesLeaveOutTheMetadata() {
        TreeMap<String, String> ms = new TreeMap<>(Map.of("x-ms-blob-public-access", "container",
                "x-ms-meta-color", "blue"));
        signedWith(ms, "PUT", "/meta-props", Map.of("restype", "container"), null, DEV_KEY)
                .put("/" + ACCOUNT + "/meta-props?restype=container").then().statusCode(201);
        String properties = "/" + ACCOUNT + "/meta-props?restype=container";

        given().get(properties).then().statusCode(200)
                .header("x-ms-blob-public-access", "container").header("x-ms-meta-color", nullValue());
        given().head(properties).then().statusCode(200).header("x-ms-meta-color", nullValue());
        signed("GET", "/meta-props", Map.of("restype", "container"), null, DEV_KEY)
                .get(properties).then().statusCode(200).header("x-ms-meta-color", "blue");
    }

    @Test
    void anAccountSasNeedsContainerReadOrWriteForContainerMetadata() {
        createContainer("acct-meta", null);
        String metadata = "/" + ACCOUNT + "/acct-meta?restype=container&comp=metadata";

        given().queryParams(accountSas("c", "rl")).header("x-ms-meta-k", "v").put(metadata)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("o", "w")).header("x-ms-meta-k", "v").put(metadata)
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
        given().queryParams(accountSas("c", "w")).header("x-ms-meta-k", "v").put(metadata).then().statusCode(200);

        given().queryParams(accountSas("c", "wl")).get(metadata)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("o", "r")).get(metadata)
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
        given().queryParams(accountSas("c", "r")).get(metadata).then().statusCode(200).header("x-ms-meta-k", "v");
    }

    /**
     * Learn's Get and Set Container ACL pages authorize with Microsoft Entra ID or Shared Key only, and the account
     * SAS table has no row for them: no SAS of any kind reaches the ACL, whatever it grants. A live probe against
     * Azure on 2026-12-13 answered an account SAS AuthorizationPermissionMismatch and a service or user delegation
     * SAS AuthorizationFailure.
     */
    @Test
    void noSasReachesTheContainerAcl() {
        createContainer("sas-acl", null);
        String acl = "/" + ACCOUNT + "/sas-acl?restype=container&comp=acl";
        String key = keyMaterial.signingKeyForAccount(ACCOUNT);

        given().queryParams(accountSas("sco", "rwdlacup")).get(acl)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().queryParams(accountSas("sco", "rwdlacup")).put(acl)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().queryParams(accountSas("c", "rwdl")).put(acl)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().queryParams(containerSas("sas-acl", "racwdl")).get(acl)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(userDelegationSas("sas-acl", null, "racwdl", key)).put(acl)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationFailure");
        signed("GET", "/sas-acl", Map.of("restype", "container", "comp", "acl"), null, DEV_KEY)
                .get(acl).then().statusCode(200);
    }

    @Test
    void makingAContainerPrivateThroughItsAclEndsAnonymousReads() {
        createContainer("acl-flip", "blob");
        putBlob("acl-flip", "a.txt", "open");
        given().get("/" + ACCOUNT + "/acl-flip/a.txt").then().statusCode(200);

        signed("PUT", "/acl-flip", Map.of("restype", "container", "comp", "acl"), null, DEV_KEY)
                .put("/" + ACCOUNT + "/acl-flip?restype=container&comp=acl").then().statusCode(200);

        given().get("/" + ACCOUNT + "/acl-flip/a.txt").then().statusCode(401);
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

    @Test
    void eachBatchSubRequestIsCheckedWithItsOwnCredential() {
        createContainer("batch-c", null);
        putBlob("batch-c", "a.txt", "a");
        putBlob("batch-c", "b.txt", "b");
        putBlob("batch-c", "c.txt", "c");
        String boundary = "batch_strict";
        String body = deletePart(boundary, 1, "batch-c", "a.txt", DEV_KEY)
                + deletePart(boundary, 2, "batch-c", "b.txt", OTHER_KEY)
                + deletePart(boundary, 3, "batch-c", "c.txt", null)
                + "--" + boundary + "--\r\n";

        String response = signedWith(new TreeMap<>(), "POST", "/batch-c",
                Map.of("restype", "container", "comp", "batch"), body.getBytes(StandardCharsets.UTF_8),
                "multipart/mixed; boundary=" + boundary, DEV_KEY)
                .post("/" + ACCOUNT + "/batch-c?restype=container&comp=batch")
                .then().statusCode(202).extract().asString();

        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
        assertThat(response, containsString("Content-ID: 2\r\n\r\nHTTP/1.1 403"));
        assertThat(response, containsString("Content-ID: 3\r\n\r\nHTTP/1.1 401"));
        assertThat(response, containsString("NoAuthenticationInformation"));
        assertThat(response, containsString("WWW-Authenticate: Bearer authorization_uri="));
        assertThat(response, containsString("resource_id=https://storage.azure.com"));
        signed("GET", "/batch-c/a.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/batch-c/a.txt")
                .then().statusCode(404);
        signed("GET", "/batch-c/b.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/batch-c/b.txt")
                .then().statusCode(200);
        signed("GET", "/batch-c/c.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/batch-c/c.txt")
                .then().statusCode(200);
    }

    @Test
    void aCopyFromAPrivateSourceWithoutASasNeedsTheAccountKey() {
        createContainer("copy-src", null);
        createContainer("copy-dst", null);
        putBlob("copy-src", "a.txt", "source");
        String source = "http://localhost/" + ACCOUNT + "/copy-src/a.txt";

        given().queryParams(containerSas("copy-dst", "cw")).header("x-ms-copy-source", source)
                .put("/" + ACCOUNT + "/copy-dst/by-sas.txt").then().statusCode(403)
                .body(containsString("CannotVerifyCopySource"));

        signedWith(new TreeMap<>(Map.of("x-ms-copy-source", source)), "PUT", "/copy-dst/by-key.txt", Map.of(),
                null, DEV_KEY)
                .put("/" + ACCOUNT + "/copy-dst/by-key.txt").then().statusCode(202);
    }

    @Test
    void aCopyFromAPublicSourceNeedsNoSas() {
        createContainer("copy-pub", "blob");
        createContainer("copy-dst2", null);
        putBlob("copy-pub", "a.txt", "source");

        given().queryParams(containerSas("copy-dst2", "cw"))
                .header("x-ms-copy-source", "http://localhost/" + ACCOUNT + "/copy-pub/a.txt")
                .put("/" + ACCOUNT + "/copy-dst2/copied.txt").then().statusCode(202);
    }

    @Test
    void anAccountSasMustGrantTheServicePropertiesPermission() {
        String properties = "/" + ACCOUNT + "?restype=service&comp=properties";

        given().queryParams(accountSas("s", "lw")).get(properties)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("s", "r")).get(properties).then().statusCode(200);
        given().queryParams(accountSas("s", "rl")).put(properties)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("s", "w")).put(properties).then().statusCode(202);
    }

    @Test
    void anAccountSasMustGrantTheLeaseAndBlobPermissions() {
        createContainer("acct-lease", null);
        putBlob("acct-lease", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/acct-lease/a.txt";

        given().queryParams(accountSas("o", "rcl")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(blob + "?comp=lease")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("o", "d")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(blob + "?comp=lease")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("o", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(blob + "?comp=lease").then().statusCode(201);
        given().queryParams(accountSas("o", "rl")).header("x-ms-lease-action", "break")
                .put(blob + "?comp=lease")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("o", "d")).header("x-ms-lease-action", "break")
                .put(blob + "?comp=lease").then().statusCode(202);
        given().queryParams(accountSas("o", "wl")).get(blob)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("o", "r")).get(blob).then().statusCode(200).body(equalTo("secret"));
    }

    @Test
    void anAccountSasDeleteBreaksALeaseOnlyFromVersion20170729() {
        createContainer("acct-oldbreak", null);
        putBlob("acct-oldbreak", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/acct-oldbreak/a.txt?comp=lease";
        String container = "/" + ACCOUNT + "/acct-oldbreak?restype=container&comp=lease";
        given().queryParams(accountSas("o", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "-1").put(blob).then().statusCode(201);
        given().queryParams(accountSas("c", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "-1").put(container).then().statusCode(201);

        given().queryParams(io.floci.az.testing.StorageSigning.accountSas("b", "o", "d").version("2016-05-31").query())
                .header("x-ms-lease-action", "break").put(blob)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(io.floci.az.testing.StorageSigning.accountSas("b", "c", "d").version("2016-05-31").query())
                .header("x-ms-lease-action", "break").put(container)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(io.floci.az.testing.StorageSigning.accountSas("b", "o", "w").version("2016-05-31").query())
                .header("x-ms-lease-action", "break").put(blob).then().statusCode(202);
        given().queryParams(io.floci.az.testing.StorageSigning.accountSas("b", "o", "d").version("2017-07-29").query())
                .header("x-ms-lease-action", "break").put(blob).then().statusCode(202);
        given().queryParams(io.floci.az.testing.StorageSigning.accountSas("b", "c", "d").version("2017-07-29").query())
                .header("x-ms-lease-action", "break").put(container).then().statusCode(202);
    }

    /**
     * The request's {@code x-ms-version}, when it sends one, decides whether Delete breaks a lease, not the SAS's
     * {@code sv}: a live probe against Azure on 2026-12-13 on Lease Container. Lease Blob is held to the same rule.
     */
    @Test
    void theRequestVersionDecidesWhetherAnAccountSasDeleteBreaksABlobLease() {
        createContainer("acct-verbreak", null);
        putBlob("acct-verbreak", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/acct-verbreak/a.txt?comp=lease";
        given().queryParams(accountSas("o", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "-1").put(blob).then().statusCode(201);

        given().queryParams(StorageSigning.accountSas("b", "o", "d").version("2022-11-02").query())
                .header("x-ms-version", "2017-04-17").header("x-ms-lease-action", "break").put(blob)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(StorageSigning.accountSas("b", "o", "d").version("2017-04-17").query())
                .header("x-ms-version", "2025-11-05").header("x-ms-lease-action", "break").put(blob)
                .then().statusCode(202);
    }

    /** A service SAS Lease Blob break follows the request's {@code x-ms-version} the same way. */
    @Test
    void theRequestVersionDecidesWhetherAServiceSasDeleteBreaksABlobLease() {
        createContainer("svc-verbreak", null);
        putBlob("svc-verbreak", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/svc-verbreak/a.txt?comp=lease";
        given().queryParams(containerSas("svc-verbreak", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "-1").put(blob).then().statusCode(201);

        given().queryParams(containerSas("svc-verbreak", "d")).header("x-ms-version", "2017-04-17")
                .header("x-ms-lease-action", "break").put(blob)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(containerSas("svc-verbreak", "d")).header("x-ms-version", "2025-11-05")
                .header("x-ms-lease-action", "break").put(blob).then().statusCode(202);
    }

    @Test
    void anAccountSasRenameNeedsWriteAndDelete() {
        createContainer("acct-ren", null);
        putBlob("acct-ren", "old.txt", "moved");
        String source = "/acct-ren/old.txt?" + queryString(accountSas("o", "wd"));

        List<String> errorCodes = given().queryParams(accountSas("o", "rwc"))
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", source).put("/acct-ren/new.txt")
                .then().statusCode(403).body("error.code", equalTo("AuthorizationPermissionMismatch"))
                .extract().headers().getValues("x-ms-error-code");
        assertThat(errorCodes, contains("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("o", "wd")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", source).put("/acct-ren/new.txt")
                .then().statusCode(201);
    }

    /**
     * A live probe against Azure on 2026-12-13: an account SAS on the destination, {@code sp=wd} or {@code sp=cd},
     * with a bare rename source (no SAS of its own) got 403 AuthorizationPermissionMismatch, and nothing moved.
     */
    @Test
    void anAccountSasRenameWithABareSourceIsRefused() {
        createContainer("acct-bare", null);
        putBlob("acct-bare", "old.txt", "stays");

        for (String permissions : new String[] {"wd", "cd"}) {
            given().queryParams(accountSas("o", permissions)).header("Host", ACCOUNT + ".dfs.core.windows.net")
                    .header("x-ms-rename-source", "/acct-bare/old.txt").put("/acct-bare/new.txt")
                    .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        }
        given().queryParams(accountSas("o", "r")).get("/" + ACCOUNT + "/acct-bare/old.txt").then().statusCode(200)
                .body(equalTo("stays"));
        given().queryParams(accountSas("o", "r")).get("/" + ACCOUNT + "/acct-bare/new.txt").then().statusCode(404);
    }

    @Test
    void aServiceSasMustGrantWriteToLeaseAndWriteOrDeleteToBreak() {
        createContainer("svc-lease", null);
        putBlob("svc-lease", "a.txt", "secret");
        String lease = "/" + ACCOUNT + "/svc-lease/a.txt?comp=lease";

        given().queryParams(containerSas("svc-lease", "rcl")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(containerSas("svc-lease", "d")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(containerSas("svc-lease", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease).then().statusCode(201);
        given().queryParams(containerSas("svc-lease", "rl")).header("x-ms-lease-action", "break").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(containerSas("svc-lease", "d")).header("x-ms-lease-action", "break").put(lease)
                .then().statusCode(202);
    }

    @Test
    void aUserDelegationSasMustGrantWriteToLeaseAndWriteOrDeleteToBreak() {
        createContainer("ud-lease", null);
        putBlob("ud-lease", "a.txt", "secret");
        String lease = "/" + ACCOUNT + "/ud-lease/a.txt?comp=lease";
        String key = keyMaterial.signingKeyForAccount(ACCOUNT);

        given().queryParams(userDelegationSas("ud-lease", "a.txt", "r", key)).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(userDelegationSas("ud-lease", "a.txt", "w", key)).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease).then().statusCode(201);
        given().queryParams(userDelegationSas("ud-lease", "a.txt", "r", key)).header("x-ms-lease-action", "break")
                .put(lease).then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(userDelegationSas("ud-lease", "a.txt", "d", key)).header("x-ms-lease-action", "break")
                .put(lease).then().statusCode(202);
    }

    @Test
    void anAccountSasMustGrantWriteToLeaseAContainerAndWriteOrDeleteToBreak() {
        createContainer("acct-clease", null);
        String lease = "/" + ACCOUNT + "/acct-clease?restype=container&comp=lease";

        given().queryParams(accountSas("c", "d")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("c", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease).then().statusCode(201);
        given().queryParams(accountSas("c", "rl")).header("x-ms-lease-action", "break").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("c", "d")).header("x-ms-lease-action", "break").put(lease)
                .then().statusCode(202);
    }

    @Test
    void aServiceSasCannotLeaseAContainer() {
        createContainer("svc-clease", null);
        String lease = "/" + ACCOUNT + "/svc-clease?restype=container&comp=lease";

        given().queryParams(containerSas("svc-clease", "rwdl")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(containerSas("svc-clease", "rwdl")).header("x-ms-lease-action", "break").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(accountSas("c", "w")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease).then().statusCode(201);
    }

    @Test
    void aUserDelegationSasCannotLeaseAContainer() {
        createContainer("ud-clease", null);
        String lease = "/" + ACCOUNT + "/ud-clease?restype=container&comp=lease";
        String key = keyMaterial.signingKeyForAccount(ACCOUNT);

        given().queryParams(userDelegationSas("ud-clease", null, "rwdl", key)).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(userDelegationSas("ud-clease", null, "rwdl", key))
                .get("/" + ACCOUNT + "/ud-clease?restype=container&comp=list").then().statusCode(200);
    }

    @Test
    void aBlobScopedServiceSasCannotLeaseItsContainer() {
        createContainer("svc-bclease", null);
        putBlob("svc-bclease", "a.txt", "secret");
        String lease = "/" + ACCOUNT + "/svc-bclease?restype=container&comp=lease";

        given().queryParams(blobSas("svc-bclease", "a.txt", "rwd")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(blobScopedSasOverContainer("svc-bclease", "rwd")).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(lease)
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
    }

    @Test
    void aServiceSasCannotCreateDeleteOrReadAContainer() {
        createContainer("svc-cont", null);
        Map<String, String> sas = containerSas("svc-cont", "racwdl");
        String container = "/" + ACCOUNT + "/svc-cont?restype=container";

        given().queryParams(sas).get(container).then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(sas).head(container).then().statusCode(403);
        given().queryParams(sas).header("x-ms-meta-x", "1").put(container + "&comp=metadata")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(sas).get(container + "&comp=metadata")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(sas).delete(container).then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(containerSas("svc-new", "racwdl")).put("/" + ACCOUNT + "/svc-new?restype=container")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));

        given().queryParams(sas).get(container + "&comp=list").then().statusCode(200);
        signed("GET", "/svc-cont", Map.of("restype", "container"), null, DEV_KEY).get(container)
                .then().statusCode(200);
    }

    @Test
    void aUserDelegationSasCannotCreateDeleteOrReadAContainerOrFilesystem() {
        createContainer("ud-cont", null);
        String key = keyMaterial.signingKeyForAccount(ACCOUNT);
        Map<String, String> sas = userDelegationSas("ud-cont", null, "racwdlm", key);
        String container = "/" + ACCOUNT + "/ud-cont?restype=container";
        String host = ACCOUNT + ".dfs.core.windows.net";

        given().queryParams(sas).get(container).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(sas).header("x-ms-meta-x", "1").put(container + "&comp=metadata")
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(sas).get(container + "&comp=metadata").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(sas).delete(container).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(userDelegationSas("ud-new", null, "racwdl", key))
                .put("/" + ACCOUNT + "/ud-new?restype=container")
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(sas).header("Host", host).delete("/ud-cont?resource=filesystem")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));

        given().queryParams(sas).get(container + "&comp=list").then().statusCode(200);
        given().queryParams(sas).header("Host", host).get("/ud-cont?resource=filesystem&recursive=false")
                .then().statusCode(200);
    }

    @Test
    void aServiceSasCannotCreateDeleteOrReadADataLakeFilesystem() {
        createContainer("svc-fs", null);
        Map<String, String> sas = containerSas("svc-fs", "racwdlm");
        String host = ACCOUNT + ".dfs.core.windows.net";

        given().queryParams(sas).header("Host", host).head("/svc-fs?resource=filesystem").then().statusCode(403);
        given().queryParams(sas).header("Host", host).header("X-Http-Method-Override", "PATCH")
                .put("/svc-fs?resource=filesystem").then().statusCode(403);
        given().queryParams(sas).header("Host", host).delete("/svc-fs?resource=filesystem")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(containerSas("svc-fs2", "racwdlm")).header("Host", host)
                .put("/svc-fs2?resource=filesystem").then().statusCode(403).body(containsString("AuthorizationFailure"));

        given().queryParams(sas).header("Host", host).get("/svc-fs?resource=filesystem&recursive=false")
                .then().statusCode(200);
        signed("GET", "/svc-fs", Map.of("restype", "container"), null, DEV_KEY)
                .get("/" + ACCOUNT + "/svc-fs?restype=container").then().statusCode(200);
    }

    /**
     * Learn's Move-AzDataLakeGen2Item renames with a container SAS of read, write and delete: the destination needs
     * Write, the source Read and Delete. Move ({@code m}) alone covers both sides. The source carries the same SAS, as
     * Azure renames only a source that carries a SAS of its own ({@link #aSasRenameWithABareSourceIsRefused}).
     */
    @Test
    void aServiceSasRenamesWithMoveOrWithReadDeleteAndWrite() {
        createContainer("svc-ren", null);
        putBlob("svc-ren", "old.txt", "moved");
        String host = ACCOUNT + ".dfs.core.windows.net";

        for (String permissions : new String[] {"rcd", "cwd", "rcw"}) {
            Map<String, String> sas = containerSas("svc-ren", permissions);
            given().queryParams(sas).header("Host", host)
                    .header("x-ms-rename-source", "/svc-ren/old.txt?" + queryString(sas)).put("/svc-ren/new.txt")
                    .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        }

        Map<String, String> readWriteDelete = containerSas("svc-ren", "rwd");
        given().queryParams(readWriteDelete).header("Host", host)
                .header("x-ms-rename-source", "/svc-ren/old.txt?" + queryString(readWriteDelete))
                .put("/svc-ren/new.txt").then().statusCode(201);
        Map<String, String> move = containerSas("svc-ren", "m");
        given().queryParams(move).header("Host", host)
                .header("x-ms-rename-source", "/svc-ren/new.txt?" + queryString(move)).put("/svc-ren/newer.txt")
                .then().statusCode(201);
    }

    @Test
    void aUserDelegationSasRenamesWithMoveOrWithReadDeleteAndWrite() {
        createContainer("ud-ren", null);
        putBlob("ud-ren", "old.txt", "moved");
        String key = keyMaterial.signingKeyForAccount(ACCOUNT);
        String host = ACCOUNT + ".dfs.core.windows.net";

        Map<String, String> readCreateDelete = userDelegationSas("ud-ren", null, "rcd", key);
        given().queryParams(readCreateDelete).header("Host", host)
                .header("x-ms-rename-source", "/ud-ren/old.txt?" + queryString(readCreateDelete))
                .put("/ud-ren/new.txt").then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        Map<String, String> readWriteDelete = userDelegationSas("ud-ren", null, "rwd", key);
        given().queryParams(readWriteDelete).header("Host", host)
                .header("x-ms-rename-source", "/ud-ren/old.txt?" + queryString(readWriteDelete))
                .put("/ud-ren/new.txt").then().statusCode(201);
        Map<String, String> move = userDelegationSas("ud-ren", null, "m", key);
        given().queryParams(move).header("Host", host)
                .header("x-ms-rename-source", "/ud-ren/new.txt?" + queryString(move)).put("/ud-ren/newer.txt")
                .then().statusCode(201);
    }

    /**
     * A live probe against Azure on 2026-12-13: with a bare rename source (no SAS of its own) every SAS on the
     * destination got 403 AuthorizationPermissionMismatch, a container SAS of Move or of every permission and a blob
     * SAS of Move among them, and nothing moved. A user delegation SAS was not probed and is held to the same rule.
     */
    @Test
    void aSasRenameWithABareSourceIsRefused() {
        createContainer("bare-ren", null);
        putBlob("bare-ren", "old.txt", "stays");
        String host = ACCOUNT + ".dfs.core.windows.net";
        String key = keyMaterial.signingKeyForAccount(ACCOUNT);
        List<Map<String, String>> destinations = List.of(containerSas("bare-ren", "m"),
                containerSas("bare-ren", "rwd"), containerSas("bare-ren", "racwdlm"),
                blobSas("bare-ren", "new.txt", "m"), userDelegationSas("bare-ren", null, "m", key));

        for (Map<String, String> sas : destinations) {
            given().queryParams(sas).header("Host", host).header("x-ms-rename-source", "/bare-ren/old.txt")
                    .put("/bare-ren/new.txt")
                    .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        }
        signed("GET", "/bare-ren/old.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/bare-ren/old.txt")
                .then().statusCode(200).body(equalTo("stays"));
        signed("GET", "/bare-ren/new.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/bare-ren/new.txt")
                .then().statusCode(404);
    }

    @Test
    void aRenameSourceIsCheckedWithTheSasItCarries() {
        createContainer("src-ren", null);
        putBlob("src-ren", "old.txt", "moved");

        given().queryParams(blobSas("src-ren", "new.txt", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/src-ren/old.txt?" + queryString(blobSas("src-ren", "old.txt", "rw")))
                .put("/src-ren/new.txt")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(blobSas("src-ren", "new.txt", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/src-ren/old.txt?" + queryString(blobSas("src-ren", "old.txt", "m")))
                .put("/src-ren/new.txt")
                .then().statusCode(201);
        given().queryParams(blobSas("src-ren", "newer.txt", "w")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/src-ren/new.txt?" + queryString(blobSas("src-ren", "new.txt", "rd")))
                .put("/src-ren/newer.txt")
                .then().statusCode(201);
    }

    @Test
    void anAccountSasRenameChecksTheSasItsSourceCarries() {
        createContainer("acct-ren", null);
        putBlob("acct-ren", "a.txt", "moved");
        putBlob("acct-ren", "b.txt", "moved");
        String host = ACCOUNT + ".dfs.core.windows.net";

        given().queryParams(accountSas("o", "cwd")).header("Host", host)
                .header("x-ms-rename-source", "/acct-ren/a.txt?" + queryString(blobSas("acct-ren", "a.txt", "rw")))
                .put("/acct-ren/a2.txt")
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().queryParams(accountSas("o", "cwd")).header("Host", host)
                .header("x-ms-rename-source", "/acct-ren/a.txt?" + queryString(accountSas("o", "r")))
                .put("/acct-ren/a2.txt")
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given().queryParams(accountSas("o", "cwd")).header("Host", host)
                .header("x-ms-rename-source", "/acct-ren/a.txt?" + queryString(blobSas("acct-ren", "a.txt", "m")))
                .put("/acct-ren/a2.txt").then().statusCode(201);
        given().queryParams(accountSas("o", "cwd")).header("Host", host)
                .header("x-ms-rename-source", "/acct-ren/b.txt?" + queryString(accountSas("o", "cwd")))
                .put("/acct-ren/b2.txt").then().statusCode(201);
        // Azure renames only a source that carries a SAS of its own (live probe, 2026-12-13).
        given().queryParams(accountSas("o", "cwd")).header("Host", host)
                .header("x-ms-rename-source", "/acct-ren/b2.txt").put("/acct-ren/b3.txt")
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
    }

    @Test
    void anAccountSasOutsideItsTimeWindowIsRefused() {
        String soon = Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.SECONDS).toString();
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String past = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(accountSas("s", "l", soon, later)).get("/" + ACCOUNT + "?comp=list")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("s", "l", "", past)).get("/" + ACCOUNT + "?comp=list")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("s", "l", past, later)).get("/" + ACCOUNT + "?comp=list")
                .then().statusCode(200);
    }

    @Test
    void dotSegmentsSentOnTheWireCannotWidenADirectorySas() throws Exception {
        createContainer("wire-c", null);
        putBlob("wire-c", "other/f", "outside");
        String sas = queryString(directorySas("wire-c", "dir", "w"));

        // A raw socket, so no client library can collapse or re-encode the dot segments before they are sent.
        assertThat(rawLeaseStatus("/" + ACCOUNT + "/wire-c/dir/%2E%2E/other/f?comp=lease&" + sas),
                containsString(" 403 "));
        assertThat(rawLeaseStatus("/" + ACCOUNT + "/wire-c/dir/../other/f?comp=lease&" + sas),
                containsString(" 403 "));
        signed("GET", "/wire-c/other/f", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/wire-c/other/f")
                .then().statusCode(200).header("x-ms-lease-state", "available");
    }

    /** The status line of a Lease Blob acquire sent over a plain socket with {@code target} exactly as given. */
    private static String rawLeaseStatus(String target) throws java.io.IOException {
        try (java.net.Socket socket = new java.net.Socket("localhost", RestAssured.port)) {
            String request = "PUT " + target + " HTTP/1.1\r\nHost: localhost:" + RestAssured.port
                    + "\r\nx-ms-lease-action: acquire\r\nx-ms-lease-duration: 15\r\nContent-Length: 0\r\n"
                    + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            return reader.readLine();
        }
    }

    @Test
    void aDirectorySasCannotLeaseOutsideItsDirectoryThroughDotSegments() {
        createContainer("dot-c", null);
        putBlob("dot-c", "dir/f", "inside");
        putBlob("dot-c", "other/f", "outside");
        String sas = queryString(directorySas("dot-c", "dir", "w"));

        leaseWithRawUrl("/" + ACCOUNT + "/dot-c/dir/f?comp=lease&" + sas).then().statusCode(201);
        leaseWithRawUrl("/" + ACCOUNT + "/dot-c/dir/%2E%2E/other/f?comp=lease&" + sas).then().statusCode(403)
                .body(containsString("AuthenticationFailed"));
        leaseWithRawUrl("/" + ACCOUNT + "/dot-c/dir/../other/f?comp=lease&" + sas).then().statusCode(403)
                .body(containsString("AuthenticationFailed"));

        signed("GET", "/dot-c/other/f", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/dot-c/other/f")
                .then().statusCode(200).header("x-ms-lease-state", "available");
    }

    @Test
    void aDirectorySasCannotRenameOutsideItsDirectoryThroughDotSegments() {
        createContainer("dot-ren", null);
        putBlob("dot-ren", "dir/old.txt", "moved");
        String sas = queryString(directorySas("dot-ren", "dir", "m"));

        given().urlEncodingEnabled(false).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/dot-ren/dir/old.txt?" + sas)
                .put("/dot-ren/dir/%2E%2E/other/new.txt?" + sas)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().urlEncodingEnabled(false).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/dot-ren/dir/old.txt?" + sas)
                .put("/dot-ren/dir/new.txt?" + sas)
                .then().statusCode(201);
    }

    /**
     * Behind a {@code %2F}-encoded slash a {@code ..} is not resolved by the HTTP layer, only once the path is
     * decoded. The gate checks the blob the handler acts on, so the directory SAS is checked against {@code other/f}.
     */
    @Test
    void aDirectorySasCannotLeaseOutsideItsDirectoryThroughEncodedSlashes() {
        createContainer("dot-enc", null);
        putBlob("dot-enc", "dir/f", "inside");
        putBlob("dot-enc", "other/f", "outside");
        String sas = queryString(directorySas("dot-enc", "dir", "w"));

        leaseWithRawUrl("/" + ACCOUNT + "/dot-enc/dir%2F..%2Fother%2Ff?comp=lease&" + sas).then().statusCode(403)
                .body(containsString("AuthenticationFailed"));
        signed("GET", "/dot-enc/other/f", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/dot-enc/other/f")
                .then().statusCode(200).header("x-ms-lease-state", "available");

        // A dot segment that stays inside the signed directory still reaches the blob it resolves to.
        leaseWithRawUrl("/" + ACCOUNT + "/dot-enc/dir%2F.%2Ff?comp=lease&" + sas).then().statusCode(201);
        signed("GET", "/dot-enc/dir/f", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/dot-enc/dir/f")
                .then().statusCode(200).header("x-ms-lease-state", "leased");
    }

    @Test
    void aDirectorySasCannotRenameOutsideItsDirectoryThroughEncodedSlashes() {
        createContainer("dot-enc-ren", null);
        putBlob("dot-enc-ren", "dir/old.txt", "moved");
        // The destination's parent must exist, or the rename stops at 404 whatever the gate decided.
        putBlob("dot-enc-ren", "other/keep.txt", "parent");
        String sas = queryString(directorySas("dot-enc-ren", "dir", "m"));

        given().urlEncodingEnabled(false).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/dot-enc-ren/dir/old.txt")
                .put("/dot-enc-ren/dir%2F..%2Fother%2Fnew.txt?" + sas)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        signed("GET", "/dot-enc-ren/other/new.txt", Map.of(), null, DEV_KEY)
                .get("/" + ACCOUNT + "/dot-enc-ren/other/new.txt").then().statusCode(404);
        signed("GET", "/dot-enc-ren/dir/old.txt", Map.of(), null, DEV_KEY)
                .get("/" + ACCOUNT + "/dot-enc-ren/dir/old.txt").then().statusCode(200);
    }

    @Test
    void aDirectorySasListsThePathsUnderItsDirectory() {
        createContainer("dir-list", null);
        putBlob("dir-list", "dir/f", "inside");
        putBlob("dir-list", "dir/sub/g", "deeper");
        putBlob("dir-list", "other/f", "outside");
        String host = ACCOUNT + ".dfs.core.windows.net";

        given().queryParams(directorySas("dir-list", "dir", "l")).header("Host", host)
                .get("/dir-list?resource=filesystem&directory=dir&recursive=true")
                .then().statusCode(200).body(containsString("dir/f")).body(not(containsString("other/f")));
        // sdd=1: a subdirectory of the signed directory is still in scope.
        given().queryParams(directorySas("dir-list", "dir", "l")).header("Host", host)
                .get("/dir-list?resource=filesystem&directory=dir/sub&recursive=true")
                .then().statusCode(200).body(containsString("dir/sub/g")).body(not(containsString("other/f")));
        given().queryParams(directorySas("dir-list", "dir", "l")).header("Host", host)
                .get("/dir-list?resource=filesystem&recursive=true")
                .then().statusCode(403);
        given().queryParams(directorySas("dir-list", "dir", "l")).header("Host", host)
                .get("/dir-list?resource=filesystem&directory=other&recursive=true")
                .then().statusCode(403);
        given().queryParams(directorySas("dir-list", "dir", "l")).header("Host", host)
                .get("/dir-list?resource=filesystem&directory=dir/../other&recursive=true")
                .then().statusCode(not(equalTo(200))).body(not(containsString("other/f")));
        given().queryParams(directorySas("dir-list", "dir", "r")).header("Host", host)
                .get("/dir-list?resource=filesystem&directory=dir&recursive=true")
                .then().statusCode(403);
    }

    private static io.restassured.response.Response leaseWithRawUrl(String url) {
        return given().urlEncodingEnabled(false).header("x-ms-lease-action", "acquire")
                .header("x-ms-lease-duration", "15").put(url);
    }

    @Test
    void aRenameSourceAccountSasOutsideItsTimeWindowIsRefused() {
        createContainer("exp-ren", null);
        putBlob("exp-ren", "old.txt", "moved");
        String past = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString();
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(blobSas("exp-ren", "new.txt", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/exp-ren/old.txt?" + queryString(accountSas("o", "wd", "", past)))
                .put("/exp-ren/new.txt")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(blobSas("exp-ren", "new.txt", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/exp-ren/old.txt?" + queryString(accountSas("o", "wd", later, later)))
                .put("/exp-ren/new.txt")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(blobSas("exp-ren", "new.txt", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/exp-ren/old.txt?" + queryString(accountSas("o", "wd", "", later)))
                .put("/exp-ren/new.txt")
                .then().statusCode(201);
    }

    @Test
    void aServiceSasOutsideItsTimeWindowIsRefused() {
        createContainer("svc-time", null);
        putBlob("svc-time", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/svc-time/a.txt";
        String past = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString();
        String soon = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS).toString();
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(containerSas("svc-time", "r", "", past)).get(blob)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(containerSas("svc-time", "r", soon, later)).get(blob)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(containerSas("svc-time", "r", past, later)).get(blob)
                .then().statusCode(200).body(equalTo("secret"));
    }

    @Test
    void aStoredPolicyThatHasNotStartedIsRefused() {
        createContainer("si-start", null);
        putBlob("si-start", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/si-start/a.txt";
        String past = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString();
        String soon = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS).toString();
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();

        setContainerPolicy("si-start", "p1", soon, later, "r");
        given().queryParams(storedPolicySas("si-start", "p1")).get(blob)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));

        setContainerPolicy("si-start", "p1", past, later, "r");
        given().queryParams(storedPolicySas("si-start", "p1")).get(blob).then().statusCode(200);
    }

    @Test
    void aUserDelegationSasCannotNameAStoredPolicy() {
        createContainer("ud-si", null);
        putBlob("ud-si", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/ud-si/a.txt";
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        setContainerPolicy("ud-si", "p1", "", later, "r");
        Map<String, String> sas = userDelegationSas("ud-si", "a.txt", keyMaterial.signingKeyForAccount(ACCOUNT));
        Map<String, String> withPolicy = new HashMap<>(sas);
        withPolicy.put("si", "p1");

        given().queryParams(withPolicy).get(blob)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(sas).get(blob).then().statusCode(200).body(equalTo("secret"));
    }

    @Test
    void aSasCannotRepeatTheExpiryItsStoredPolicySets() {
        createContainer("si-both", null);
        putBlob("si-both", "a.txt", "secret");
        String blob = "/" + ACCOUNT + "/si-both/a.txt";
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();

        setContainerPolicy("si-both", "p1", "", later, "r");
        given().queryParams(storedPolicySasWithExpiry("si-both", "p1", later)).get(blob)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(storedPolicySas("si-both", "p1")).get(blob).then().statusCode(200);
    }

    @Test
    void aRenameNeedsAServiceSasVersionThatKnowsMove() {
        createContainer("old-sv", null);
        putBlob("old-sv", "old.txt", "moved");

        Map<String, String> moveBeforeMove = legacyContainerSas("old-sv", "m", "2019-12-12");
        given().queryParams(moveBeforeMove)
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/old-sv/old.txt?" + queryString(moveBeforeMove)).put("/old-sv/new.txt")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        Map<String, String> move = legacyContainerSas("old-sv", "m", "2020-02-10");
        given().queryParams(move)
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/old-sv/old.txt?" + queryString(move)).put("/old-sv/new.txt")
                .then().statusCode(201);
        Map<String, String> readWriteDelete = legacyContainerSas("old-sv", "rwd", "2019-12-12");
        given().queryParams(readWriteDelete)
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/old-sv/new.txt?" + queryString(readWriteDelete))
                .put("/old-sv/newer.txt")
                .then().statusCode(201);
    }

    /**
     * A rename source whose query carries no SAS is a source without one, refused as a bare source is. Azure was
     * probed with a bare source path only; a query of other parameters is taken the same way here.
     */
    @Test
    void aRenameSourceWhoseQueryCarriesNoSasIsRefused() {
        createContainer("nosig-ren", null);
        putBlob("nosig-ren", "old.txt", "moved");

        given().queryParams(blobSas("nosig-ren", "new.txt", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/nosig-ren/old.txt?foo=bar").put("/nosig-ren/new.txt")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(containerSas("nosig-ren", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/nosig-ren/old.txt?foo=bar").put("/nosig-ren/new.txt")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        signed("GET", "/nosig-ren/old.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/nosig-ren/old.txt")
                .then().statusCode(200).body(equalTo("moved"));
    }

    @Test
    void aMalformedRenameSourceIsTheHandlersBadRequest() {
        createContainer("bad-ren", null);

        given().queryParams(containerSas("bad-ren", "m")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/bad-ren").put("/bad-ren/new.txt")
                .then().statusCode(400).body(containsString("InvalidSourceUri"));
    }

    /**
     * An account that disallows public access refuses an anonymous request as a private container does: 401
     * NoAuthenticationInformation with the challenge, on the blob and Data Lake hosts alike.
     */
    @Test
    void anAccountThatDisallowsPublicAccessRefusesAnonymousReads() {
        createContainer("no-pub", "container");
        putBlob("no-pub", "a.txt", "hello");
        given().get("/" + ACCOUNT + "/no-pub/a.txt").then().statusCode(200).body(equalTo("hello"));

        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"allowBlobPublicAccess\":false}}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);

        given().get("/" + ACCOUNT + "/no-pub/a.txt").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE);
        given().get("/" + ACCOUNT + "/no-pub?restype=container&comp=list").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE);
        given().get("/" + ACCOUNT + "?comp=list").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
                .get("/no-pub?resource=filesystem&recursive=false").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
                .head("/no-pub/?action=getStatus").then().statusCode(401)
                .header("WWW-Authenticate", CHALLENGE);
        given().header("x-ms-blob-type", "BlockBlob").body("x".getBytes())
                .put("/" + ACCOUNT + "/no-pub/b.txt").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE);
        signed("GET", "/no-pub/a.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/no-pub/a.txt")
                .then().statusCode(200);

        given().contentType("application/json").body("{\"properties\":{\"allowBlobPublicAccess\":true}}")
                .patch(ARM_ACCOUNT + ARM_API).then().statusCode(200);
        given().get("/" + ACCOUNT + "/no-pub/a.txt").then().statusCode(200).body(equalTo("hello"));
    }

    /**
     * The case probed against Azure on 2026-12-13: a container at level {@code blob}, then the account's
     * {@code allowBlobPublicAccess} set to false. The anonymous read got 401 NoAuthenticationInformation with the
     * Bearer challenge, and Get Container ACL with a key still returned the stored level.
     */
    @Test
    void anAnonymousBlobReadOnAnAccountThatDisallowsPublicAccessGetsTheChallengeAndKeepsTheStoredLevel() {
        createContainer("probe-pub", "blob");
        putBlob("probe-pub", "a.txt", "hello");
        given().get("/" + ACCOUNT + "/probe-pub/a.txt").then().statusCode(200).body(equalTo("hello"));

        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"allowBlobPublicAccess\":false}}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);

        given().get("/" + ACCOUNT + "/probe-pub/a.txt").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE)
                .body(containsString("Server failed to authenticate the request. Please refer to the information in "
                        + "the www-authenticate header."));
        signed("GET", "/probe-pub", Map.of("restype", "container", "comp", "acl"), null, DEV_KEY)
                .get("/" + ACCOUNT + "/probe-pub?restype=container&comp=acl").then().statusCode(200)
                .header("x-ms-blob-public-access", "blob");

        given().delete(ARM_ACCOUNT + ARM_API).then().statusCode(200);
    }

    /**
     * A live probe against Azure on 2026-12-13, on an account whose {@code allowBlobPublicAccess} is false: an empty or
     * blank {@code x-ms-blob-public-access} got 409 PublicAccessNotPermitted on Create Container and Set Container
     * ACL, although that value means private; {@code foo} got 400 InvalidHeaderValue on both, the value check running
     * before the account check; and Set Container ACL without the header answered 200.
     */
    @Test
    void anAccountThatDisallowsPublicAccessRefusesEveryPresentPublicAccessHeader() {
        createContainer("hdr-private", null);
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"allowBlobPublicAccess\":false}}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);
        Map<String, String> create = Map.of("restype", "container");
        Map<String, String> acl = Map.of("restype", "container", "comp", "acl");
        String createPath = "/" + ACCOUNT + "/hdr-new?restype=container";
        String aclPath = "/" + ACCOUNT + "/hdr-private?restype=container&comp=acl";

        for (String value : new String[] {"", "   "}) {
            signedWithPublicAccess(value, "PUT", "/hdr-new", create).put(createPath).then().statusCode(409)
                    .header("x-ms-error-code", "PublicAccessNotPermitted")
                    .body(containsString("Public access is not permitted on this storage account."));
            signedWithPublicAccess(value, "PUT", "/hdr-private", acl).put(aclPath).then().statusCode(409)
                    .header("x-ms-error-code", "PublicAccessNotPermitted")
                    .body(containsString("Public access is not permitted on this storage account."));
        }
        signed("GET", "/hdr-new", create, null, DEV_KEY).get(createPath).then().statusCode(404);

        signedWithPublicAccess("foo", "PUT", "/hdr-new", create).put(createPath).then().statusCode(400)
                .header("x-ms-error-code", "InvalidHeaderValue")
                .body(containsString("<HeaderName>x-ms-blob-public-access</HeaderName>"))
                .body(containsString("<HeaderValue>foo</HeaderValue>"));
        signedWithPublicAccess("foo", "PUT", "/hdr-private", acl).put(aclPath).then().statusCode(400)
                .header("x-ms-error-code", "InvalidHeaderValue")
                .body(containsString("<HeaderValue>foo</HeaderValue>"));
        signed("PUT", "/hdr-private", acl, null, DEV_KEY).put(aclPath).then().statusCode(200);

        given().delete(ARM_ACCOUNT + ARM_API).then().statusCode(200);
    }

    /**
     * A live probe against Azure on 2026-12-13 of Set Container ACL's check order: on an account that disallows public
     * access a bad header value is 400 InvalidHeaderValue, then any present header is 409 PublicAccessNotPermitted,
     * and only then is the body read, so an empty header or {@code container} with a malformed body is the 409. On an
     * account that allows public access the same empty header and body is 400 InvalidXmlDocument.
     */
    @Test
    void setContainerAclRefusesThePublicAccessHeaderBeforeReadingTheBody() {
        createContainer("acl-order", null);
        Map<String, String> acl = Map.of("restype", "container", "comp", "acl");
        String aclPath = "/" + ACCOUNT + "/acl-order?restype=container&comp=acl";
        byte[] malformed = "<SignedIdentifiers><SignedIdentifier>".getBytes(StandardCharsets.UTF_8);

        signedWith(new TreeMap<>(Map.of("x-ms-blob-public-access", "")), "PUT", "/acl-order", acl, malformed,
                "application/xml", DEV_KEY).put(aclPath).then().statusCode(400)
                .header("x-ms-error-code", "InvalidXmlDocument");

        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"allowBlobPublicAccess\":false}}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);

        for (String value : new String[] {"", "container"}) {
            signedWith(new TreeMap<>(Map.of("x-ms-blob-public-access", value)), "PUT", "/acl-order", acl, malformed,
                    "application/xml", DEV_KEY).put(aclPath).then().statusCode(409)
                    .header("x-ms-error-code", "PublicAccessNotPermitted");
        }
        signedWith(new TreeMap<>(Map.of("x-ms-blob-public-access", "foo")), "PUT", "/acl-order", acl, malformed,
                "application/xml", DEV_KEY).put(aclPath).then().statusCode(400)
                .header("x-ms-error-code", "InvalidHeaderValue");
        signed("PUT", "/acl-order", acl, malformed, DEV_KEY).put(aclPath).then().statusCode(400)
                .header("x-ms-error-code", "InvalidXmlDocument");

        given().delete(ARM_ACCOUNT + ARM_API).then().statusCode(200);
    }

    /**
     * Azure has defaulted {@code allowBlobPublicAccess} to false for new accounts since late 2023, so under strict
     * access an ARM account that leaves it unset allows no public level, and its ARM GET says so.
     */
    @Test
    void anArmAccountThatLeavesPublicAccessUnsetAllowsNoPublicLevel() {
        createContainer("unset-pub", "blob");
        putBlob("unset-pub", "a.txt", "hello");
        given().get("/" + ACCOUNT + "/unset-pub/a.txt").then().statusCode(200);

        given().contentType("application/json").body("{\"location\":\"eastus\"}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200)
                .body("properties.allowBlobPublicAccess", equalTo(false));
        given().get(ARM_ACCOUNT + ARM_API).then().statusCode(200)
                .body("properties.allowBlobPublicAccess", equalTo(false));

        given().get("/" + ACCOUNT + "/unset-pub/a.txt").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation")
                .header("WWW-Authenticate", CHALLENGE);
        signedWith(new TreeMap<>(Map.of("x-ms-blob-public-access", "blob")), "PUT", "/unset-new",
                Map.of("restype", "container"), null, DEV_KEY)
                .put("/" + ACCOUNT + "/unset-new?restype=container").then().statusCode(409)
                .header("x-ms-error-code", "PublicAccessNotPermitted");
        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Blob\"}}")
                .put(ARM_CONTAINERS + "unset-arm" + ARM_API).then().statusCode(409)
                .body("error.code", equalTo("PublicAccessNotPermitted"));

        given().contentType("application/json").body("{\"properties\":{\"allowBlobPublicAccess\":true}}")
                .patch(ARM_ACCOUNT + ARM_API).then().statusCode(200)
                .body("properties.allowBlobPublicAccess", equalTo(true));
        given().get("/" + ACCOUNT + "/unset-pub/a.txt").then().statusCode(200).body(equalTo("hello"));
        createContainer("unset-new", "blob");
        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Blob\"}}")
                .put(ARM_CONTAINERS + "unset-arm" + ARM_API).then().statusCode(201);

        given().delete(ARM_ACCOUNT + ARM_API).then().statusCode(200);
    }

    /**
     * Deleting the ARM account deletes its containers and their blobs, as Azure deletes all of a deleted account's
     * data, whether the account allowed public access or not. No container is left to serve its stored public level
     * to anonymous callers once public access is allowed again.
     */
    @Test
    void deletingAnArmAccountDeletesItsContainers() {
        createContainer("del-pub", "blob");
        putBlob("del-pub", "a.txt", "hello");
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);
        given().get("/" + ACCOUNT + "/del-pub/a.txt").then().statusCode(401)
                .header("x-ms-error-code", "NoAuthenticationInformation");

        given().delete(ARM_ACCOUNT + ARM_API).then().statusCode(200);

        signed("GET", "/del-pub", Map.of("restype", "container"), null, DEV_KEY)
                .get("/" + ACCOUNT + "/del-pub?restype=container").then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
    }

    /** An account that allowed public access loses its public containers on delete too. */
    @Test
    void deletingAnArmAccountThatAllowedPublicAccessDeletesItsContainers() {
        createContainer("del-open", "blob");
        putBlob("del-open", "a.txt", "hello");
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"allowBlobPublicAccess\":true}}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);
        given().get("/" + ACCOUNT + "/del-open/a.txt").then().statusCode(200).body(equalTo("hello"));

        given().delete(ARM_ACCOUNT + ARM_API).then().statusCode(200);

        signed("GET", "/del-open", Map.of("restype", "container"), null, DEV_KEY)
                .get("/" + ACCOUNT + "/del-open?restype=container").then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);
        createContainer("del-open", null);
        signed("GET", "/del-open/a.txt", Map.of(), null, DEV_KEY)
                .get("/" + ACCOUNT + "/del-open/a.txt").then().statusCode(404);
    }

    /** Learn's Blob Batch page: a service or user delegation SAS on a container batch needs Write. */
    @Test
    void aContainerBatchWithAServiceSasNeedsWrite() {
        createContainer("bw-c", null);
        putBlob("bw-c", "a.txt", "a");
        String boundary = "batch_bw";
        String containerBatch = "/" + ACCOUNT + "/bw-c?restype=container&comp=batch";

        batch(containerSas("bw-c", "d"), boundary, deletePart(boundary, 1, "bw-c", "a.txt", null))
                .post(containerBatch)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
        signed("GET", "/bw-c/a.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/bw-c/a.txt")
                .then().statusCode(200);

        String response = batch(containerSas("bw-c", "dw"), boundary,
                deletePart(boundary, 1, "bw-c", "a.txt", null)).post(containerBatch)
                .then().statusCode(202).extract().asString();
        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
    }

    /** Learn's Blob Batch page: an account SAS on a batch needs Write. */
    @Test
    void aBatchWithAnAccountSasNeedsWrite() {
        createContainer("bwa-c", null);
        putBlob("bwa-c", "a.txt", "a");
        String boundary = "batch_bwa";
        String serviceBatch = "/" + ACCOUNT + "?restype=service&comp=batch";

        batch(accountSas("o", "d"), boundary, deletePart(boundary, 1, "bwa-c", "a.txt", null)).post(serviceBatch)
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
        signed("GET", "/bwa-c/a.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/bwa-c/a.txt")
                .then().statusCode(200);

        String response = batch(accountSas("o", "dw"), boundary,
                deletePart(boundary, 1, "bwa-c", "a.txt", null)).post(serviceBatch)
                .then().statusCode(202).extract().asString();
        assertThat(response, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
    }

    /** Learn's Blob Batch page: an account SAS on a batch must grant the object resource type ({@code srt=o}). */
    @Test
    void aBatchWithAnAccountSasNeedsTheObjectResourceType() {
        createContainer("bwo-c", null);
        putBlob("bwo-c", "a.txt", "a");
        String boundary = "batch_bwo";

        batch(accountSas("sc", "dw"), boundary, deletePart(boundary, 1, "bwo-c", "a.txt", null))
                .post("/" + ACCOUNT + "?restype=service&comp=batch")
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationResourceTypeMismatch");
    }

    /**
     * A sub-request arrives over the batch's transport, so a SAS it runs with is checked against the batch's scheme,
     * the batch's own {@code X-Forwarded-Proto} included.
     */
    @Test
    void aBatchSubRequestTakesTheBatchsForwardedScheme() {
        createContainer("bs-c", null);
        putBlob("bs-c", "a.txt", "a");
        String boundary = "batch_bs";
        Map<String, String> httpsOnly = StorageSigning.accountSas("b", "o", "dw").protocol("https").query();

        String forwarded = batch(httpsOnly, boundary, deletePart(boundary, 1, "bs-c", "a.txt", null))
                .header("X-Forwarded-Proto", "https").post("/" + ACCOUNT + "?restype=service&comp=batch")
                .then().statusCode(202).extract().asString();
        assertThat(forwarded, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 202"));
    }

    /** An {@code X-Forwarded-Proto} inside a sub-request is not read: only the batch's own request may carry one. */
    @Test
    void aSubRequestsOwnForwardedProtoIsNotRead() {
        createContainer("bsp-c", null);
        putBlob("bsp-c", "b.txt", "b");
        String boundary = "batch_bsp";
        Map<String, String> httpsOnly = StorageSigning.accountSas("b", "o", "dw").protocol("https").query();

        String body = sasDeletePart(boundary, 1, "bsp-c", "b.txt", httpsOnly) + "--" + boundary + "--\r\n";
        String spoofed = signedWith(new TreeMap<>(), "POST", "/bsp-c",
                Map.of("restype", "container", "comp", "batch"), body.getBytes(StandardCharsets.UTF_8),
                "multipart/mixed; boundary=" + boundary, DEV_KEY)
                .post("/" + ACCOUNT + "/bsp-c?restype=container&comp=batch")
                .then().statusCode(202).extract().asString();
        assertThat(spoofed, containsString("Content-ID: 1\r\n\r\nHTTP/1.1 403"));
        assertThat(spoofed, containsString("AuthorizationProtocolMismatch"));
        signed("GET", "/bsp-c/b.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/bsp-c/b.txt")
                .then().statusCode(200);
    }

    /** A rename source's own SAS came with the rename request, so it is checked against that request's scheme. */
    @Test
    void aRenameSourceSasForHttpsOnlyIsRefusedOverHttp() {
        createContainer("proto-ren", null);
        putBlob("proto-ren", "old.txt", "moved");
        String host = ACCOUNT + ".dfs.core.windows.net";
        String source = "/proto-ren/old.txt?"
                + queryString(StorageSigning.accountSas("b", "o", "cwd").protocol("https").query());

        given().queryParams(accountSas("o", "cwd")).header("Host", host).header("x-ms-rename-source", source)
                .put("/proto-ren/new.txt")
                .then().statusCode(403).header("x-ms-error-code", "AuthorizationProtocolMismatch");
        given().queryParams(accountSas("o", "cwd")).header("Host", host).header("x-ms-rename-source", source)
                .header("X-Forwarded-Proto", "https").put("/proto-ren/new.txt").then().statusCode(201);
    }

    /** A rename source whose query does not percent-decode is the handler's 400, not a server error. */
    @Test
    void aRenameSourceWithAMalformedQueryIsABadRequest() {
        createContainer("bad-ren", null);
        putBlob("bad-ren", "old.txt", "kept");

        given().queryParams(accountSas("o", "cwd")).header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-rename-source", "/bad-ren/old.txt?sig=%zz").put("/bad-ren/new.txt")
                .then().statusCode(400).body(containsString("InvalidSourceUri"));
        signed("GET", "/bad-ren/old.txt", Map.of(), null, DEV_KEY).get("/" + ACCOUNT + "/bad-ren/old.txt")
                .then().statusCode(200).body(equalTo("kept"));
    }

    /** A batch of the one {@code part}, with {@code sas} on the parent request. */
    private static RequestSpecification batch(Map<String, String> sas, String boundary, String part) {
        return given().config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .queryParams(sas).contentType("multipart/mixed; boundary=" + boundary)
                .body((part + "--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * One Blob Delete part that carries {@code sas} in its own URL and claims HTTPS with its own
     * {@code X-Forwarded-Proto}.
     */
    private static String sasDeletePart(String boundary, int contentId, String container, String blob,
                                        Map<String, String> sas) {
        return "--" + boundary + "\r\n"
                + "Content-Type: application/http\r\n"
                + "Content-Transfer-Encoding: binary\r\n"
                + "Content-ID: " + contentId + "\r\n\r\n"
                + "DELETE /" + ACCOUNT + "/" + container + "/" + blob + "?" + queryString(sas) + " HTTP/1.1\r\n"
                + "x-ms-date: " + now() + "\r\n"
                + "x-ms-version: " + VERSION + "\r\n"
                + "X-Forwarded-Proto: https\r\n\r\n";
    }

    /** A Blob account SAS for {@code resourceTypes} with {@code permissions}, valid for an hour. */
    private static Map<String, String> accountSas(String resourceTypes, String permissions) {
        return accountSas(resourceTypes, permissions, "",
                Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString());
    }

    /** A Blob account SAS; an empty {@code start} leaves it out. */
    private static Map<String, String> accountSas(String resourceTypes, String permissions, String start,
                                                  String expiry) {
        String version = "2022-11-02";
        String fields = String.join("\n", ACCOUNT, permissions, "b", resourceTypes, start, expiry, "",
                "https,http", version, "") + "\n";
        Map<String, String> query = new HashMap<>(Map.of("sv", version, "ss", "b", "srt", resourceTypes,
                "sp", permissions, "st", start, "se", expiry, "spr", "https,http"));
        query.values().removeIf(String::isEmpty);
        query.put("sig", hmac(DEV_KEY, fields));
        return query;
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
        return signedWith(msHeaders, method, resource, query, body, "application/octet-stream", key);
    }

    private static RequestSpecification signedWith(TreeMap<String, String> msHeaders, String method, String resource,
                                                   Map<String, String> query, byte[] body, String bodyType,
                                                   String key) {
        msHeaders.put("x-ms-date", now());
        msHeaders.put("x-ms-version", VERSION);
        String contentType = body == null ? "" : bodyType;
        String contentLength = body == null || body.length == 0 ? "" : Integer.toString(body.length);
        String authorization = sharedKey(method, msHeaders, resource, query, contentLength, contentType, key);

        RequestSpecification spec = given().config(RestAssured.config().encoderConfig(
                EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)));
        msHeaders.forEach(spec::header);
        spec.header("Authorization", authorization);
        if (body != null) {
            spec.contentType(contentType).body(body);
        }
        return spec;
    }

    /**
     * A bodiless request carrying {@code x-ms-blob-public-access} exactly as {@code value}, signed with the dev key over
     * its trimmed value, the form the service canonicalizes it to, so a blank value still authenticates.
     */
    private static RequestSpecification signedWithPublicAccess(String value, String method, String resource,
                                                               Map<String, String> query) {
        TreeMap<String, String> msHeaders = new TreeMap<>(Map.of("x-ms-blob-public-access", value.trim()));
        msHeaders.put("x-ms-date", now());
        msHeaders.put("x-ms-version", VERSION);
        String authorization = sharedKey(method, msHeaders, resource, query, "", "", DEV_KEY);
        return given().config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .header("x-ms-blob-public-access", value)
                .header("x-ms-date", msHeaders.get("x-ms-date"))
                .header("x-ms-version", VERSION)
                .header("Authorization", authorization);
    }

    /** The {@code Authorization} value for a request with these x-ms- headers, signed with {@code key}. */
    private static String sharedKey(String method, TreeMap<String, String> msHeaders, String resource,
                                    Map<String, String> query, String contentLength, String contentType, String key) {
        StringBuilder toSign = new StringBuilder(method).append('\n')
                .append("\n\n").append(contentLength).append("\n\n").append(contentType)
                .append("\n\n\n\n\n\n\n");
        msHeaders.forEach((n, v) -> toSign.append(n).append(':').append(v).append('\n'));
        toSign.append('/').append(ACCOUNT).append('/').append(ACCOUNT).append(resource);
        new TreeMap<>(query).forEach((n, v) -> toSign.append('\n').append(n).append(':').append(v));
        return "SharedKey " + ACCOUNT + ":" + hmac(key, toSign.toString());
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
     * A user delegation SAS (2020-12-06 layout) with {@code permissions}, for one blob or, when {@code blob} is null,
     * the whole container, signed with {@code key}.
     */
    private static Map<String, String> userDelegationSas(String container, String blob, String permissions,
                                                         String key) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).withNano(0);
        String st = now.minusMinutes(5).toString();
        String se = now.plusHours(1).toString();
        String version = "2020-12-06";
        String resource = blob == null ? "c" : "b";
        String canonical = "/blob/" + ACCOUNT + "/" + container + (blob == null ? "" : "/" + blob);
        String stringToSign = String.join("\n", permissions, st, se, canonical,
                UserDelegationKeyMaterial.SIGNED_OBJECT_ID, UserDelegationKeyMaterial.SIGNED_TENANT_ID, st, se, "b",
                version, "", "", "", "", "", version, resource, "", "", "", "", "", "", "");
        return Map.ofEntries(Map.entry("sv", version), Map.entry("st", st), Map.entry("se", se),
                Map.entry("skoid", UserDelegationKeyMaterial.SIGNED_OBJECT_ID),
                Map.entry("sktid", UserDelegationKeyMaterial.SIGNED_TENANT_ID), Map.entry("skt", st),
                Map.entry("ske", se), Map.entry("sks", "b"), Map.entry("skv", version), Map.entry("sr", resource),
                Map.entry("sp", permissions), Map.entry("sig", hmac(key, stringToSign)));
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

    /**
     * One Blob Delete part of a batch, signed with {@code key} over its own headers and path as the SDKs sign it, or
     * with no {@code Authorization} header when {@code key} is null.
     */
    private static String deletePart(String boundary, int contentId, String container, String blob, String key) {
        TreeMap<String, String> msHeaders = new TreeMap<>(Map.of("x-ms-date", now(), "x-ms-version", VERSION));
        StringBuilder part = new StringBuilder("--").append(boundary).append("\r\n")
                .append("Content-Type: application/http\r\n")
                .append("Content-Transfer-Encoding: binary\r\n")
                .append("Content-ID: ").append(contentId).append("\r\n\r\n")
                .append("DELETE /").append(ACCOUNT).append('/').append(container).append('/').append(blob)
                .append(" HTTP/1.1\r\n");
        msHeaders.forEach((n, v) -> part.append(n).append(": ").append(v).append("\r\n"));
        if (key != null) {
            part.append("Authorization: ")
                    .append(sharedKey("DELETE", msHeaders, "/" + container + "/" + blob, Map.of(), "", "", key))
                    .append("\r\n");
        }
        return part.append("\r\n").toString();
    }

    /** A container service SAS (2020-12-06 layout) with {@code permissions}, valid for an hour. */
    private static Map<String, String> containerSas(String container, String permissions) {
        String version = "2020-12-06";
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", permissions, "", expiry, "/blob/" + ACCOUNT + "/" + container, "",
                "", "", version, "c", "", "", "", "", "", "", "");
        return Map.of("sv", version, "sr", "c", "sp", permissions, "se", expiry, "sig", hmac(DEV_KEY, stringToSign));
    }

    /** A container service SAS (2020-12-06 layout) with {@code permissions}; an empty {@code start} leaves it out. */
    private static Map<String, String> containerSas(String container, String permissions, String start,
                                                    String expiry) {
        String version = "2020-12-06";
        String stringToSign = String.join("\n", permissions, start, expiry, "/blob/" + ACCOUNT + "/" + container,
                "", "", "", version, "c", "", "", "", "", "", "", "");
        Map<String, String> query = new HashMap<>(Map.of("sv", version, "sr", "c", "sp", permissions, "st", start,
                "se", expiry, "sig", hmac(DEV_KEY, stringToSign)));
        query.values().removeIf(String::isEmpty);
        return query;
    }

    /**
     * A container service SAS at a version before 2020-12-06, whose string to sign has no encryption scope field,
     * valid for an hour.
     */
    private static Map<String, String> legacyContainerSas(String container, String permissions, String version) {
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", permissions, "", expiry, "/blob/" + ACCOUNT + "/" + container, "",
                "", "", version, "c", "", "", "", "", "", "");
        return Map.of("sv", version, "sr", "c", "sp", permissions, "se", expiry, "sig", hmac(DEV_KEY, stringToSign));
    }

    /** A container service SAS naming stored policy {@code id} that also sets its own expiry. */
    private static Map<String, String> storedPolicySasWithExpiry(String container, String id, String expiry) {
        String version = "2020-12-06";
        String stringToSign = String.join("\n", "", "", expiry, "/blob/" + ACCOUNT + "/" + container, id, "", "",
                version, "c", "", "", "", "", "", "", "");
        return Map.of("sv", version, "sr", "c", "si", id, "se", expiry, "sig", hmac(DEV_KEY, stringToSign));
    }

    /** Set Container ACL with one policy {@code id}; an empty {@code start} leaves the Start element out. */
    private static void setContainerPolicy(String container, String id, String start, String expiry,
                                           String permission) {
        String startElement = start.isEmpty() ? "" : "<Start>" + start + "</Start>";
        byte[] acl = ("<SignedIdentifiers><SignedIdentifier><Id>" + id + "</Id><AccessPolicy>" + startElement
                + "<Expiry>" + expiry + "</Expiry><Permission>" + permission
                + "</Permission></AccessPolicy></SignedIdentifier></SignedIdentifiers>").getBytes(StandardCharsets.UTF_8);
        signed("PUT", "/" + container, Map.of("restype", "container", "comp", "acl"), acl, DEV_KEY)
                .put("/" + ACCOUNT + "/" + container + "?restype=container&comp=acl").then().statusCode(200);
    }

    /** A directory service SAS ({@code sr=d}, depth 1, 2020-12-06 layout) with {@code permissions}, valid an hour. */
    private static Map<String, String> directorySas(String container, String directory, String permissions) {
        String version = "2020-12-06";
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", permissions, "", expiry,
                "/blob/" + ACCOUNT + "/" + container + "/" + directory, "", "", "", version, "d", "", "", "", "", "",
                "", "");
        return Map.of("sv", version, "sr", "d", "sdd", "1", "sp", permissions, "se", expiry,
                "sig", hmac(DEV_KEY, stringToSign));
    }

    /** A blob service SAS (2020-12-06 layout) with {@code permissions}, valid for an hour. */
    private static Map<String, String> blobSas(String container, String blob, String permissions) {
        String version = "2020-12-06";
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", permissions, "", expiry,
                "/blob/" + ACCOUNT + "/" + container + "/" + blob, "", "", "", version, "b", "", "", "", "", "", "",
                "");
        return Map.of("sv", version, "sr", "b", "sp", permissions, "se", expiry, "sig", hmac(DEV_KEY, stringToSign));
    }

    /**
     * A service SAS that says {@code sr=b} but is signed over the container's name, so its signature holds for a
     * container request and only the resource check can refuse it.
     */
    private static Map<String, String> blobScopedSasOverContainer(String container, String permissions) {
        String version = "2020-12-06";
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", permissions, "", expiry, "/blob/" + ACCOUNT + "/" + container, "",
                "", "", version, "b", "", "", "", "", "", "", "");
        return Map.of("sv", version, "sr", "b", "sp", permissions, "se", expiry, "sig", hmac(DEV_KEY, stringToSign));
    }

    /** {@code query} as a percent-encoded query string, the way a SAS rides on a URL. */
    private static String queryString(Map<String, String> query) {
        StringBuilder result = new StringBuilder();
        query.forEach((name, value) -> result.append(result.isEmpty() ? "" : "&").append(name).append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return result.toString();
    }
}
