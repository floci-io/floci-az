package io.floci.az.services;

import io.floci.az.testing.StorageSigning;
import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.DEV_KEY;
import static io.floci.az.testing.StorageSigning.OTHER_KEY;
import static io.floci.az.testing.StorageSigning.hmac;
import static io.floci.az.testing.StorageSigning.now;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;

/**
 * {@code parity-overrides.strict-storage-access} on its own: every Queue request needs a credential the account's
 * keys or the emulator's Entra signed. Queues have no public access.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class QueueStrictAuthTest {

    private static final Matcher<String> CHALLENGE = matchesPattern(
            "Bearer authorization_uri=http://[^ ]+/00000000-0000-0000-0000-000000000002/oauth2/authorize "
                    + "resource_id=https://storage\\.azure\\.com");

    /** The path-style queue endpoint the SDKs use against the emulator. */
    private static final String ENDPOINT = ACCOUNT + "-queue";
    private static final String VERSION = "2025-01-05";
    private static final String MESSAGE = "<QueueMessage><MessageText>hello</MessageText></QueueMessage>";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    /** Live probe 2026-12-13: Azure answers an anonymous queue request 401 with its Bearer challenge. */
    @Test
    void anonymousRequestsAreRefused() {
        given().put("/" + ENDPOINT + "/anon-q").then().statusCode(401)
                .header("WWW-Authenticate", startsWith("Bearer authorization_uri="))
                .body(containsString("NoAuthenticationInformation"));
        createQueue("anon-q");
        given().contentType("application/xml").body(MESSAGE).post("/" + ENDPOINT + "/anon-q/messages")
                .then().statusCode(401).body(containsString("NoAuthenticationInformation"));
        given().get("/" + ENDPOINT + "/anon-q/messages").then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
        given().get("/" + ENDPOINT + "?comp=list").then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
    }

    @Test
    void sharedKeyCanCreatePutAndGet() {
        createQueue("key-q");
        putMessage("key-q", DEV_KEY).then().statusCode(201);
        signed("GET", "/key-q/messages", Map.of(), null, DEV_KEY).get("/" + ENDPOINT + "/key-q/messages")
                .then().statusCode(200).body(containsString("hello"));
    }

    @Test
    void sharedKeyWithTheWrongKeyIsRefused() {
        signed("PUT", "/wrong-q", Map.of(), null, OTHER_KEY).put("/" + ENDPOINT + "/wrong-q")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        createQueue("wrong-q");
        putMessage("wrong-q", OTHER_KEY).then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aServiceSasGrantsOnlyItsPermissions() {
        createQueue("sas-q");
        given().queryParams(queueSas("sas-q", "a")).contentType("application/xml").body(MESSAGE)
                .post("/" + ENDPOINT + "/sas-q/messages").then().statusCode(201);
        given().queryParams(queueSas("sas-q", "a")).get("/" + ENDPOINT + "/sas-q/messages")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(queueSas("sas-q", "p")).get("/" + ENDPOINT + "/sas-q/messages")
                .then().statusCode(200).body(containsString("hello"));
    }

    /**
     * Learn's "Create a service SAS": before 2015-04-05 the string to sign has no signed IP or protocol, and before
     * 2015-02-21 the canonicalized resource has no {@code /queue} service name.
     */
    @Test
    void aServiceSasIsCheckedAgainstTheStringToSignOfItsVersion() {
        createQueue("old-q");
        String messages = "/" + ENDPOINT + "/old-q/messages";
        String unprefixed = "/" + ACCOUNT + "/old-q";
        String prefixed = "/queue/" + ACCOUNT + "/old-q";

        given().queryParams(versionedQueueSas("2012-02-12", unprefixed, false, DEV_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages).then().statusCode(201);
        given().queryParams(versionedQueueSas("2013-08-15", unprefixed, false, DEV_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages).then().statusCode(201);
        given().queryParams(versionedQueueSas("2015-02-21", prefixed, false, DEV_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages).then().statusCode(201);
        given().queryParams(versionedQueueSas(VERSION, prefixed, true, DEV_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages).then().statusCode(201);
    }

    @Test
    void anOldVersionServiceSasWithTheWrongSignatureIsRefused() {
        createQueue("old-bad-q");
        String messages = "/" + ENDPOINT + "/old-bad-q/messages";
        given().queryParams(versionedQueueSas("2013-08-15", "/" + ACCOUNT + "/old-bad-q", false, OTHER_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(versionedQueueSas("2013-08-15", "/queue/" + ACCOUNT + "/old-bad-q", true, DEV_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aServiceSasWithAVersionQueueSasNeverHadIsRefused() {
        createQueue("no-version-q");
        String messages = "/" + ENDPOINT + "/no-version-q/messages";
        given().queryParams(versionedQueueSas("2011-08-18", "/" + ACCOUNT + "/no-version-q", false, DEV_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(versionedQueueSas("latest", "/queue/" + ACCOUNT + "/no-version-q", true, DEV_KEY))
                .contentType("application/xml").body(MESSAGE).post(messages)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aServiceSasNeedsReadUpdateAndProcessForTheirMessageOperations() {
        createQueue("ops-q");
        putMessage("ops-q", DEV_KEY).then().statusCode(201);
        String messages = "/" + ENDPOINT + "/ops-q/messages";

        given().queryParams(queueSas("ops-q", "aup")).get(messages + "?peekonly=true")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(queueSas("ops-q", "r")).get(messages + "?peekonly=true")
                .then().statusCode(200).body(containsString("hello"));

        io.restassured.response.Response received = given().queryParams(queueSas("ops-q", "p")).get(messages);
        received.then().statusCode(200);
        String message = messages + "/" + received.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = received.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given().queryParams(queueSas("ops-q", "rap")).queryParam("popreceipt", popReceipt)
                .queryParam("visibilitytimeout", "0").put(message)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        String updated = given().queryParams(queueSas("ops-q", "u")).queryParam("popreceipt", popReceipt)
                .queryParam("visibilitytimeout", "0").put(message)
                .then().statusCode(204).extract().header("x-ms-popreceipt");

        given().queryParams(queueSas("ops-q", "rau")).queryParam("popreceipt", updated).delete(message)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(queueSas("ops-q", "p")).queryParam("popreceipt", updated).delete(message)
                .then().statusCode(204);
    }

    @Test
    void anAccountSasNeedsUpdateAndProcessForMessagesAndNeverReachesTheAcl() {
        createQueue("acct-ops-q");
        putMessage("acct-ops-q", DEV_KEY).then().statusCode(201);
        String queue = "/" + ENDPOINT + "/acct-ops-q";

        io.restassured.response.Response received = given().queryParams(accountSas("q", "o", "p"))
                .get(queue + "/messages");
        received.then().statusCode(200);
        String message = queue + "/messages/"
                + received.xmlPath().getString("QueueMessagesList.QueueMessage.MessageId");
        String popReceipt = received.xmlPath().getString("QueueMessagesList.QueueMessage.PopReceipt");

        given().queryParams(accountSas("q", "o", "rwdap")).queryParam("popreceipt", popReceipt)
                .queryParam("visibilitytimeout", "0").put(message)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        String updated = given().queryParams(accountSas("q", "o", "u")).queryParam("popreceipt", popReceipt)
                .queryParam("visibilitytimeout", "0").put(message)
                .then().statusCode(204).extract().header("x-ms-popreceipt");

        given().queryParams(accountSas("q", "o", "rwdau")).queryParam("popreceipt", updated).delete(message)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "o", "p")).queryParam("popreceipt", updated).delete(message)
                .then().statusCode(204);

        String acl = "<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers><SignedIdentifier><Id>p1</Id>"
                + "<AccessPolicy><Expiry>" + Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS)
                + "</Expiry><Permission>rp</Permission></AccessPolicy></SignedIdentifier></SignedIdentifiers>";
        given().queryParams(accountSas("q", "c", "rwdlacup")).contentType("application/xml").body(acl)
                .put(queue + "?comp=acl")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "c", "rwdlacup")).get(queue + "?comp=acl")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "s", "rwdlacup")).get(queue + "?comp=acl")
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
    }

    @Test
    void aServiceSasDoesNotReachTheAccountOrQueueAdministration() {
        createQueue("admin-q");
        // Live probe 2026-12-13: at the service a queue SAS cannot have been signed for the resource.
        given().queryParams(queueSas("admin-q", "raup")).get("/" + ENDPOINT + "?comp=list")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("admin-q", "raup")).get("/" + ENDPOINT + "?restype=service&comp=properties")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("admin-q", "raup")).delete("/" + ENDPOINT + "/admin-q")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(queueSas("admin-q", "raup")).delete("/" + ENDPOINT + "/admin-q/messages")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(queueSas("admin-q", "raup")).get("/" + ENDPOINT + "/admin-q?comp=metadata")
                .then().statusCode(200);
    }

    @Test
    void accessIsCheckedBeforeTheQueueIsLookedUp() {
        given().get("/" + ENDPOINT + "/ghost-q/messages").then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
        given().queryParams(queueSas("queue-a", "rp")).get("/" + ENDPOINT + "/ghost-q/messages")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("ghost-q", "a")).get("/" + ENDPOINT + "/ghost-q/messages")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        signed("GET", "/ghost-q/messages", Map.of(), null, DEV_KEY).get("/" + ENDPOINT + "/ghost-q/messages")
                .then().statusCode(404).body(containsString("QueueNotFound"));
    }

    @Test
    void aServiceSasForOneQueueDoesNotOpenAnother() {
        createQueue("queue-a");
        createQueue("queue-b");
        putMessage("queue-b", DEV_KEY).then().statusCode(201);
        given().queryParams(queueSas("queue-a", "rp")).get("/" + ENDPOINT + "/queue-b/messages")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aStoredPolicyGrantsUntilItIsRemoved() {
        createQueue("policy-q");
        putMessage("policy-q", DEV_KEY).then().statusCode(201);
        setAcl("policy-q", "p1");
        Map<String, String> sas = storedPolicySas("policy-q", "p1");

        given().queryParams(sas).get("/" + ENDPOINT + "/policy-q/messages")
                .then().statusCode(200).body(containsString("hello"));
        given().queryParams(sas).contentType("application/xml").body(MESSAGE)
                .post("/" + ENDPOINT + "/policy-q/messages")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));

        setAcl("policy-q", "p2");
        given().queryParams(sas).get("/" + ENDPOINT + "/policy-q/messages")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void onlyABearerTokenTheEmulatorIssuedForStorageIsAccepted() {
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).put("/" + ENDPOINT + "/bearer-q").then().statusCode(201);
        given().auth().oauth2(token).contentType("application/xml").body(MESSAGE)
                .post("/" + ENDPOINT + "/bearer-q/messages").then().statusCode(201);
        given().header("Authorization", "Bearer anything").get("/" + ENDPOINT + "/bearer-q/messages")
                .then().statusCode(401).header("WWW-Authenticate", CHALLENGE)
                .body(containsString("InvalidAuthenticationInfo"));
        given().auth().oauth2(tokenFor("https://vault.azure.net")).get("/" + ENDPOINT + "/bearer-q/messages")
                .then().statusCode(401).header("WWW-Authenticate", CHALLENGE);
    }

    @Test
    void anAccountSasMustGrantTheQueueServiceAndTheResourceType() {
        createQueue("acct-q");
        given().queryParams(accountSas("b", "sco")).get("/" + ENDPOINT + "?comp=list")
                .then().statusCode(403).body(containsString("AuthorizationServiceMismatch"));
        given().queryParams(accountSas("q", "c")).get("/" + ENDPOINT + "/acct-q/messages")
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
        given().queryParams(accountSas("q", "s")).get("/" + ENDPOINT + "?comp=list")
                .then().statusCode(200).body(containsString("acct-q"));
        given().queryParams(accountSas("q", "o")).get("/" + ENDPOINT + "/acct-q/messages")
                .then().statusCode(200);
    }

    @Test
    void anAccountSasMustGrantTheOperationsPermission() {
        createQueue("perm-q");
        String queue = "/" + ENDPOINT + "/perm-q";

        given().queryParams(accountSas("q", "o", "rdpu")).contentType("application/xml").body(MESSAGE)
                .post(queue + "/messages").then().statusCode(403)
                .body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "o", "a")).contentType("application/xml").body(MESSAGE)
                .post(queue + "/messages").then().statusCode(201);
        given().queryParams(accountSas("q", "o", "p")).get(queue + "/messages?peekonly=true")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "o", "r")).get(queue + "/messages?peekonly=true")
                .then().statusCode(200).body(containsString("hello"));
        given().queryParams(accountSas("q", "o", "r")).get(queue + "/messages")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "o", "rapu")).delete(queue + "/messages")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "o", "d")).delete(queue + "/messages").then().statusCode(204);
    }

    @Test
    void anAccountSasMustGrantTheQueueAndServicePermissions() {
        String base = "/" + ENDPOINT;

        given().queryParams(accountSas("q", "c", "rld")).put(base + "/denied-q")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "c", "c")).put(base + "/create-q").then().statusCode(201);
        given().queryParams(accountSas("q", "c", "w")).put(base + "/write-q").then().statusCode(201);
        given().queryParams(accountSas("q", "c", "r")).put(base + "/create-q?comp=metadata")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "c", "r")).get(base + "/create-q?comp=acl")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "c", "rwc")).delete(base + "/create-q")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "c", "d")).delete(base + "/create-q").then().statusCode(204);
        given().queryParams(accountSas("q", "s", "r")).get(base + "?comp=list")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "s", "l")).get(base + "?comp=list")
                .then().statusCode(200).body(containsString("write-q"));
        given().queryParams(accountSas("q", "s", "l")).get(base + "?restype=service&comp=properties")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("q", "s", "r")).get(base + "?restype=service&comp=properties")
                .then().statusCode(200);
    }

    /**
     * A shape the service does not route, and that matches no Queue operation Azure was probed on, has no account SAS
     * permission mapped, so no account SAS reaches it.
     */
    @Test
    void anAccountSasWithEveryPermissionDoesNotReachAnUnroutedOperation() {
        String base = "/" + ENDPOINT;
        createQueue("unrouted-q");

        given().queryParams(accountSas("q", "s")).delete(base + "?restype=service&comp=properties")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(accountSas("q", "o")).put(base + "/unrouted-q/messages")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
    }

    /**
     * A request that matches no Queue operation gets the same answer for an account SAS as for a key (live probe
     * 2026-12-15, an account SAS granting {@code ss=q}, {@code srt=sco} and {@code sp=rwdlacup}).
     */
    @Test
    void aRequestThatMatchesNoOperationGetsAzuresAnswerForAnAccountSas() {
        String base = "/" + ENDPOINT;
        Map<String, String> sas = accountSas("q", "sco", "rwdlacup");
        createQueue("shape-q");

        given().queryParams(sas).put(base).then().statusCode(400)
                .header("x-ms-error-code", "InvalidQueryParameterValue")
                .body(containsString("<QueryParameterValue></QueryParameterValue>"));
        given().queryParams(sas).get(base + "?comp=properties").then().statusCode(400)
                .body(containsString("<QueryParameterValue>properties</QueryParameterValue>"));
        given().queryParams(sas).get(base + "/shape-q").then().statusCode(405)
                .header("x-ms-error-code", "UnsupportedHttpVerb").header("Allow", "GET,HEAD,PUT,DELETE");
        given().queryParams(sas).post(base + "/shape-q").then().statusCode(405)
                .header("Allow", "GET,HEAD,PUT,DELETE");
        given().queryParams(sas).patch(base + "/shape-q/messages").then().statusCode(405)
                .header("x-ms-error-code", "UnsupportedHttpVerb");
        given().queryParams(sas).get(base + "/shape-q/messages/abc").then().statusCode(405)
                .header("Allow", "DELETE");
        given().queryParams(sas).get(base + "/shape-q/foo").then().statusCode(400)
                .header("x-ms-error-code", "InvalidUri")
                .body(containsString("<UriPath>/shape-q/foo</UriPath>"));
    }

    /**
     * Not probed: an account SAS narrower than {@code srt=sco} with every permission, and a service SAS. floci-az
     * treats a request that matches no operation like an unknown {@code comp}: an account SAS needs only the Queue
     * service, and a queue's own service SAS goes on to the handler's answer.
     */
    @Test
    void aRequestThatMatchesNoOperationNeedsOnlyTheServiceOrTheQueuesOwnServiceSas() {
        String base = "/" + ENDPOINT;
        createQueue("narrow-q");

        given().queryParams(accountSas("q", "s", "l")).get(base + "/narrow-q").then().statusCode(405);
        given().queryParams(accountSas("q", "c", "l")).get(base + "/narrow-q/messages/abc").then().statusCode(405);
        given().queryParams(accountSas("q", "o", "r")).post(base + "/narrow-q/elsewhere").then().statusCode(400)
                .header("x-ms-error-code", "InvalidUri");
        given().queryParams(accountSas("q", "c", "r")).delete(base).then().statusCode(400)
                .header("x-ms-error-code", "InvalidQueryParameterValue");
        given().queryParams(queueSas("narrow-q", "a")).get(base + "/narrow-q").then().statusCode(405);
        given().queryParams(queueSas("narrow-q", "a")).head(base + "/narrow-q?comp=metadata").then().statusCode(403);
        given().queryParams(queueSas("narrow-q", "r")).head(base + "/narrow-q?comp=metadata").then().statusCode(200);
        given().queryParams(queueSas("narrow-q", "r")).get(base + "/narrow-q/foo").then().statusCode(400);
        given().queryParams(queueSas("narrow-q", "raup")).get(base + "/other-q").then().statusCode(403)
                .body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("b", "sco", "rwdlacup")).get(base + "/narrow-q").then().statusCode(403)
                .body(containsString("AuthorizationServiceMismatch"));
    }

    /**
     * Get Queue Service Stats exists only on the secondary endpoint. floci-az acts as the primary, which Azure answers
     * with {@code 400 InvalidQueryParameterValue} naming {@code comp} for any credential (live probe, 2026-12-13).
     */
    @Test
    void getQueueServiceStatsIsAnInvalidQueryParameterOnThePrimaryForAnyCredential() {
        String stats = "/" + ENDPOINT + "?restype=service&comp=stats";

        expectStatsOnPrimary(signed("GET", "", Map.of("restype", "service", "comp", "stats"), null, DEV_KEY)
                .get(stats));
        expectStatsOnPrimary(given().queryParams(accountSas("q", "s", "r")).get(stats));
        expectStatsOnPrimary(given().auth().oauth2(tokenFor("https://storage.azure.com")).get(stats));
    }

    /**
     * A {@code comp} the Queue service does not know is a malformed request for any credential: {@code 400
     * InvalidQueryParameterValue} at the service and {@code 400 InvalidUri} on a queue, which must not be created
     * (live probe 2026-12-13).
     */
    @Test
    void anUnknownCompIsABadRequestForAnyCredentialAndCreatesNothing() {
        given().queryParams(accountSas("q", "sco", "rwdlacup")).get("/" + ENDPOINT + "?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidQueryParameterValue")
                .body(containsString("<QueryParameterName>comp</QueryParameterName>"))
                .body(containsString("<QueryParameterValue>foo</QueryParameterValue>"));
        signed("GET", "", Map.of("comp", "foo"), null, DEV_KEY).get("/" + ENDPOINT + "?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidQueryParameterValue");

        given().queryParams(accountSas("q", "sco", "rwdlacup")).put("/" + ENDPOINT + "/never-q?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidUri");
        signed("PUT", "/never-q", Map.of("comp", "foo"), null, DEV_KEY).put("/" + ENDPOINT + "/never-q?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidUri");
        signed("GET", "/never-q", Map.of("comp", "metadata"), null, DEV_KEY)
                .get("/" + ENDPOINT + "/never-q?comp=metadata").then().statusCode(404);

        given().queryParams(accountSas("b", "sco", "rwdlacup")).get("/" + ENDPOINT + "?comp=foo")
                .then().statusCode(403).body(containsString("AuthorizationServiceMismatch"));
    }

    /**
     * On an unknown {@code comp} an account SAS needs only the Queue service, not the level's resource type or any
     * permission, and a queue service SAS for that queue goes on to the 400 whatever it grants; for another queue its
     * signature fails (live probe 2026-12-13).
     */
    @Test
    void anUnknownCompNeedsOnlyTheServiceOrTheQueuesOwnServiceSas() {
        createQueue("comp-q");
        given().queryParams(accountSas("q", "s", "l")).get("/" + ENDPOINT + "/comp-q?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidUri");
        given().queryParams(accountSas("q", "c", "w")).get("/" + ENDPOINT + "?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidQueryParameterValue");
        given().queryParams(queueSas("comp-q", "r")).put("/" + ENDPOINT + "/comp-q?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidUri");
        given().queryParams(queueSas("comp-q", "raup")).delete("/" + ENDPOINT + "/comp-q?comp=foo")
                .then().statusCode(400).header("x-ms-error-code", "InvalidUri");
        given().queryParams(queueSas("comp-q", "raup")).get("/" + ENDPOINT + "/other-q?comp=foo")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("comp-q", "raup")).get("/" + ENDPOINT + "?comp=foo")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        signed("GET", "/comp-q", Map.of("comp", "metadata"), null, DEV_KEY)
                .get("/" + ENDPOINT + "/comp-q?comp=metadata").then().statusCode(200);
    }

    /**
     * A queue service SAS takes only {@code r}, {@code a}, {@code u} and {@code p}; any other letter, and an
     * {@code spr} other than {@code https} or {@code https,http}, fail authentication (live probe 2026-12-13).
     */
    @Test
    void aQueueSasWithALetterItDoesNotTakeOrAnUnpermittedProtocolFailsAuthentication() {
        createQueue("letters-q");
        String metadata = "/" + ENDPOINT + "/letters-q?comp=metadata";
        given().queryParams(queueSas("letters-q", "rd")).get(metadata)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("letters-q", "rx")).get(metadata)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("letters-q", "raupd")).delete("/" + ENDPOINT + "/letters-q/messages")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("letters-q", "r")).get(metadata).then().statusCode(200);

        given().queryParams(StorageSigning.accountSas("q", "c", "r").protocol("http").query()).get(metadata)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(StorageSigning.accountSas("q", "c", "r").protocol("https").query()).get(metadata)
                .then().statusCode(403).body(containsString("AuthorizationProtocolMismatch"));
    }

    /**
     * Azure answers Get Queue Service Stats on the primary {@code 400} for an account SAS whatever resource types and
     * permissions it grants, once it grants the Queue service; a queue service SAS fails authentication there
     * (live probe 2026-12-13).
     */
    @Test
    void getQueueServiceStatsNeedsOnlyTheQueueServiceFromAnAccountSas() {
        String stats = "/" + ENDPOINT + "?restype=service&comp=stats";

        expectStatsOnPrimary(given().queryParams(accountSas("q", "s", "l")).get(stats));
        expectStatsOnPrimary(given().queryParams(accountSas("q", "c", "r")).get(stats));
        expectStatsOnPrimary(given().queryParams(accountSas("q", "o", "a")).get(stats));
        given().queryParams(accountSas("b", "s", "r")).get(stats)
                .then().statusCode(403).body(containsString("AuthorizationServiceMismatch"));
        createQueue("stats-q");
        given().queryParams(queueSas("stats-q", "raup")).get(stats)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    private static void expectStatsOnPrimary(io.restassured.response.Response response) {
        response.then().statusCode(400)
                .header("x-ms-error-code", "InvalidQueryParameterValue")
                .body(containsString("<Code>InvalidQueryParameterValue</Code>"))
                .body(containsString("<QueryParameterName>comp</QueryParameterName>"))
                .body(containsString("<QueryParameterValue>stats</QueryParameterValue>"));
    }

    @Test
    void aServiceSasOutsideItsTimeWindowIsRefused() {
        createQueue("svc-window-q");
        putMessage("svc-window-q", DEV_KEY).then().statusCode(201);
        String queue = "/" + ENDPOINT + "/svc-window-q/messages";
        String soon = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS).toString();
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String past = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(queueSas("svc-window-q", "p", "", past)).get(queue)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("svc-window-q", "p", soon, later)).get(queue)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(queueSas("svc-window-q", "p", past, later)).get(queue)
                .then().statusCode(200).body(containsString("hello"));
    }

    @Test
    void aStoredPolicyThatHasNotStartedIsRefused() {
        createQueue("start-q");
        putMessage("start-q", DEV_KEY).then().statusCode(201);
        String queue = "/" + ENDPOINT + "/start-q/messages";
        String soon = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS).toString();
        String past = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString();

        setAcl("start-q", "p1", soon);
        given().queryParams(storedPolicySas("start-q", "p1")).get(queue)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        setAcl("start-q", "p1", past);
        given().queryParams(storedPolicySas("start-q", "p1")).get(queue).then().statusCode(200);
    }

    @Test
    void aSasCannotRepeatAFieldItsStoredPolicySets() {
        createQueue("both-q");
        putMessage("both-q", DEV_KEY).then().statusCode(201);
        setAcl("both-q", "p1");
        String queue = "/" + ENDPOINT + "/both-q/messages";
        String later = Instant.now().plusSeconds(1800).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(storedPolicySas("both-q", "p1", "", later)).get(queue)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(storedPolicySas("both-q", "p1")).get(queue).then().statusCode(200);
    }

    @Test
    void anAccountSasOutsideItsTimeWindowIsRefused() {
        createQueue("window-q");
        String queue = "/" + ENDPOINT + "/window-q/messages";
        String soon = Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.SECONDS).toString();
        String later = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String past = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(accountSas("q", "o", "rp", soon, later)).get(queue)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("q", "o", "rp", "", past)).get(queue)
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("q", "o", "rp", past, later)).get(queue).then().statusCode(200);
    }

    private static void createQueue(String name) {
        signed("PUT", "/" + name, Map.of(), null, DEV_KEY).put("/" + ENDPOINT + "/" + name).then().statusCode(201);
    }

    private static io.restassured.response.Response putMessage(String queue, String key) {
        byte[] body = MESSAGE.getBytes(StandardCharsets.UTF_8);
        return signed("POST", "/" + queue + "/messages", Map.of(), body, key)
                .post("/" + ENDPOINT + "/" + queue + "/messages");
    }

    /** Sets the queue's ACL to one policy {@code id}: read and process, valid for an hour. */
    private static void setAcl(String queue, String id) {
        setAcl(queue, id, "");
    }

    /** Sets the queue's ACL to one policy {@code id}: read and process, starting at {@code start} unless empty. */
    private static void setAcl(String queue, String id, String start) {
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String startElement = start.isEmpty() ? "" : "<Start>" + start + "</Start>";
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers><SignedIdentifier><Id>" + id
                + "</Id><AccessPolicy>" + startElement + "<Expiry>" + expiry
                + "</Expiry><Permission>rp</Permission></AccessPolicy></SignedIdentifier></SignedIdentifiers>";
        signed("PUT", "/" + queue, Map.of("comp", "acl"), xml.getBytes(StandardCharsets.UTF_8), DEV_KEY)
                .put("/" + ENDPOINT + "/" + queue + "?comp=acl").then().statusCode(204);
    }

    /**
     * Signs like the Azure SDKs do for the path-style emulator URL: the canonicalized resource is the account and
     * then the path ({@code /devstoreaccount1/devstoreaccount1-queue/queue}).
     */
    private static RequestSpecification signed(String method, String resource, Map<String, String> query,
                                               byte[] body, String key) {
        TreeMap<String, String> msHeaders = new TreeMap<>();
        msHeaders.put("x-ms-date", now());
        msHeaders.put("x-ms-version", VERSION);
        String contentType = body == null ? "" : "application/xml";
        String contentLength = body == null || body.length == 0 ? "" : Integer.toString(body.length);
        StringBuilder toSign = new StringBuilder(method).append('\n')
                .append("\n\n").append(contentLength).append("\n\n").append(contentType)
                .append("\n\n\n\n\n\n\n");
        msHeaders.forEach((n, v) -> toSign.append(n).append(':').append(v).append('\n'));
        toSign.append('/').append(ACCOUNT).append('/').append(ENDPOINT).append(resource);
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

    /** A queue service SAS with {@code permissions}, valid for an hour. */
    private static Map<String, String> queueSas(String queue, String permissions) {
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", permissions, "", expiry, "/queue/" + ACCOUNT + "/" + queue, "", "",
                "", VERSION);
        return Map.of("sv", VERSION, "sp", permissions, "se", expiry, "sig", hmac(DEV_KEY, stringToSign));
    }

    /**
     * An add-only queue service SAS at signed version {@code version}, valid for an hour, signed with {@code key}
     * over {@code resource} and, when {@code ipAndProtocol}, the (empty) signed IP and protocol fields.
     */
    private static Map<String, String> versionedQueueSas(String version, String resource, boolean ipAndProtocol,
                                                         String key) {
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", "a", "", expiry, resource, "", version);
        if (ipAndProtocol) {
            stringToSign = String.join("\n", "a", "", expiry, resource, "", "", "", version);
        }
        return Map.of("sv", version, "sp", "a", "se", expiry, "sig", hmac(key, stringToSign));
    }

    /** A queue service SAS that takes its permissions and expiry from stored policy {@code id}. */
    private static Map<String, String> storedPolicySas(String queue, String id) {
        return storedPolicySas(queue, id, "", "");
    }

    /** A queue service SAS naming stored policy {@code id} that also sets a start or expiry unless empty. */
    private static Map<String, String> storedPolicySas(String queue, String id, String start, String expiry) {
        String stringToSign = String.join("\n", "", start, expiry, "/queue/" + ACCOUNT + "/" + queue, id, "", "",
                VERSION);
        Map<String, String> query = new HashMap<>(Map.of("sv", VERSION, "si", id, "st", start, "se", expiry,
                "sig", hmac(DEV_KEY, stringToSign)));
        query.values().removeIf(String::isEmpty);
        return query;
    }

    /** A queue service SAS with {@code permissions}; an empty {@code start} leaves it out. */
    private static Map<String, String> queueSas(String queue, String permissions, String start, String expiry) {
        String stringToSign = String.join("\n", permissions, start, expiry, "/queue/" + ACCOUNT + "/" + queue, "",
                "", "", VERSION);
        Map<String, String> query = new HashMap<>(Map.of("sv", VERSION, "sp", permissions, "st", start,
                "se", expiry, "sig", hmac(DEV_KEY, stringToSign)));
        query.values().removeIf(String::isEmpty);
        return query;
    }

    @Test
    void anAccountSasWithoutPermissionsOrExpiryIsRefused() {
        createQueue("acct-bare");
        String expiry = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString();
        given().queryParams(accountSas("q", "o", "", expiry)).get("/" + ENDPOINT + "/acct-bare/messages")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("q", "o", "rwdlacup", "")).get("/" + ENDPOINT + "/acct-bare/messages")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    /** An account SAS for services {@code ss} and resource types {@code srt}, every permission, valid an hour. */
    private static Map<String, String> accountSas(String services, String resourceTypes) {
        return accountSas(services, resourceTypes, "rwdlacup");
    }

    /** A signed account SAS with {@code permissions}, valid for an hour. */
    private static Map<String, String> accountSas(String services, String resourceTypes, String permissions) {
        return accountSas(services, resourceTypes, permissions,
                Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS).toString());
    }

    private static Map<String, String> accountSas(
            String services, String resourceTypes, String permissions, String expiry) {
        return accountSas(services, resourceTypes, permissions, "", expiry);
    }

    /**
     * A signed account SAS; an empty {@code permissions}, {@code start} or {@code expiry} leaves that field out of
     * the query.
     */
    private static Map<String, String> accountSas(
            String services, String resourceTypes, String permissions, String start, String expiry) {
        String stringToSign = String.join("\n", ACCOUNT, permissions, services, resourceTypes, start, expiry, "",
                "", VERSION, "") + "\n";
        Map<String, String> query = new HashMap<>();
        query.put("sv", VERSION);
        query.put("ss", services);
        query.put("srt", resourceTypes);
        query.put("sp", permissions);
        query.put("st", start);
        query.put("se", expiry);
        query.values().removeIf(String::isEmpty);
        query.put("sig", hmac(DEV_KEY, stringToSign));
        return query;
    }
}
