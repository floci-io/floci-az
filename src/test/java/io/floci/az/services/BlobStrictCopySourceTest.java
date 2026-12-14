package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.DEV_KEY;
import static io.floci.az.testing.StorageSigning.OTHER_KEY;
import static io.floci.az.testing.StorageSigning.accountSas;
import static io.floci.az.testing.StorageSigning.hmac;
import static io.floci.az.testing.StorageSigning.inSeconds;
import static io.floci.az.testing.StorageSigning.now;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * {@code parity-overrides.strict-storage-access}: the From URL operations read a private copy source with the Bearer
 * token in {@code x-ms-copy-source-authorization}, whatever credential the destination request carries: the
 * destination's own Shared Key or Bearer token never reaches the source. Asynchronous Copy Blob takes no such header
 * and reads a same-account source with the destination's credential.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class BlobStrictCopySourceTest {

    private static final String SOURCE = "http://localhost/" + ACCOUNT + "/cs-src/a.txt";
    private static final String VERSION = "2025-01-05";
    private static final String BLOCK_ID = "YmxvY2stMDAx";
    private static final String ARM_ACCOUNT = "/subscriptions/sub-strict/resourceGroups/rg-strict"
            + "/providers/Microsoft.Storage/storageAccounts/" + ACCOUNT;
    private static final String ARM_API = "?api-version=2023-01-01";
    private static final String UNVERIFIABLE_MESSAGE = "Server failed to authenticate the request. Make sure the "
            + "value of Authorization header is formed correctly including the signature.";
    private static final String PERMISSION_MESSAGE =
            "This request is not authorized to perform this operation using this permission.";
    private static final String PROTOCOL_MESSAGE =
            "This request is not authorized to perform this operation using this protocol.";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).put("/" + ACCOUNT + "/cs-src?restype=container").then().statusCode(201);
        given().auth().oauth2(token).put("/" + ACCOUNT + "/cs-dst?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").body("source".getBytes())
                .put("/" + ACCOUNT + "/cs-src/a.txt").then().statusCode(201);
    }

    @Test
    void putBlobFromUrlReadsAPrivateSourceWithTheCopySourceBearerToken() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();

        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", "Bearer " + tokenFor("https://storage.azure.com"))
                .put("/" + ACCOUNT + "/cs-dst/by-token.txt").then().statusCode(201);
        // A refused token is 401 InvalidAuthenticationInfo, as the Java SDK's live recording
        // OAuthCopySourceTests.blockBlobUploadFromURLSourceOauthFail shows for "Bearer garbage".
        assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", "Bearer junk")
                .put("/" + ACCOUNT + "/cs-dst/by-junk.txt").then(), 401, "InvalidAuthenticationInfo");
        // No live recording covers a well-formed token for another account's audience; it is refused like any
        // other token the source does not accept.
        assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization",
                        "Bearer " + tokenFor("https://othersacct.blob.core.windows.net"))
                .put("/" + ACCOUNT + "/cs-dst/other-account.txt").then(), 401, "InvalidAuthenticationInfo");
    }

    /**
     * A {@code Bearer} copy-source authorization that is not {@code Bearer <token>} is answered with 400, as the
     * .NET SDK's live recording {@code SyncCopyFromUri_SourceBearerTokenFail} shows for {@code Bearer auth token}.
     */
    @Test
    void aMalformedCopySourceAuthorizationIsABadRequest() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();

        ValidatableResponse response = given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", "Bearer auth token")
                .put("/" + ACCOUNT + "/cs-dst/malformed.txt").then();

        assertSourceRefused(response, 400, "InvalidAuthenticationInfo");
        response.body(containsString("Authentication information is not given in the correct format."));
    }

    /**
     * A scheme other than {@code Bearer} or {@code SharedKey} is 403 with no source error code and the Shared Key
     * signature message, as a live probe on 2026-12-13 showed for {@code Basic abc} on Put Blob From URL, Put Block
     * From URL and Copy Blob From URL alike. {@code SharedKey} adds a source error code
     * ({@link #aSharedKeyCopySourceAuthorizationIsForbiddenWithAuthenticationFailed}).
     */
    @Test
    void aNonBearerCopySourceAuthorizationIsForbiddenWithoutASourceErrorCode() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String message = "Server failed to authenticate the request. Make sure the value of Authorization header is "
                + "formed correctly including the signature.";

        List<ValidatableResponse> responses = List.of(
                given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                        .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", "Basic abc")
                        .put("/" + ACCOUNT + "/cs-dst/put-blob.txt").then(),
                given().queryParams(destination).queryParam("comp", "block").queryParam("blockid", BLOCK_ID)
                        .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", "Basic abc")
                        .put("/" + ACCOUNT + "/cs-dst/put-block.txt").then(),
                given().queryParams(destination).header("x-ms-requires-sync", "true")
                        .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", "Basic abc")
                        .put("/" + ACCOUNT + "/cs-dst/sync.txt").then());

        for (ValidatableResponse response : responses) {
            assertSourceRefused(response, 403, null);
            response.body(containsString("<Message>" + message + "</Message>"))
                    .body(containsString("<CopySourceErrorMessage>" + message + "</CopySourceErrorMessage>"));
        }
    }

    /**
     * {@code Bearer} with no token is the same 400 with no source error code, in neither the header nor the body,
     * as a live probe on 2026-12-13 showed for Put Blob From URL, Put Block From URL and Copy Blob From URL.
     */
    @Test
    void aBearerSchemeWithNoTokenIsABadRequestWithoutASourceErrorCode() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();

        ValidatableResponse response = given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", "Bearer")
                .put("/" + ACCOUNT + "/cs-dst/malformed.txt").then();

        assertSourceRefused(response, 400, null);
        response.body(containsString("<Message>Authentication information is not given in the correct format."))
                .body(containsString("<CopySourceErrorMessage>Authentication information is not given in the "
                        + "correct format. Check the value of Authorization header.</CopySourceErrorMessage>"));
    }

    /**
     * An empty or blank copy-source authorization counts as absent: a live probe against Azure on 2026-12-13 got the
     * same 401 NoAuthenticationInformation and body as with no header.
     */
    @Test
    void anEmptyOrBlankCopySourceAuthorizationIsTreatedAsAbsent() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();

        for (String value : new String[] {"", "   "}) {
            assertAnonymousSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                    .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", value)
                    .put("/" + ACCOUNT + "/cs-dst/blank.txt").then());
        }
    }

    /**
     * {@code SharedKey} is 403 with the source error code {@code AuthenticationFailed} and the same message as
     * {@code Basic}, while {@code Negotiate} and {@code Digest} are 403 with no source error code, as a live probe
     * against Azure on 2026-12-13 showed. The scheme matches case-insensitively.
     */
    @Test
    void aSharedKeyCopySourceAuthorizationIsForbiddenWithAuthenticationFailed() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String message = "Server failed to authenticate the request. Make sure the value of Authorization header is "
                + "formed correctly including the signature.";

        for (String value : new String[] {"SharedKey " + ACCOUNT + ":abc", "sharedkey " + ACCOUNT + ":abc"}) {
            ValidatableResponse response = given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                    .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", value)
                    .put("/" + ACCOUNT + "/cs-dst/shared-key.txt").then();
            assertSourceRefused(response, 403, "AuthenticationFailed");
            response.body(containsString("<Message>" + message + "</Message>"));
        }
        for (String value : new String[] {"Negotiate abc", "Digest abc"}) {
            assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                    .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", value)
                    .put("/" + ACCOUNT + "/cs-dst/other-scheme.txt").then(), 403, null);
        }
    }

    /**
     * A source URL with a valid SAS and any non-blank {@code x-ms-copy-source-authorization} beside it: Azure refuses
     * every Bearer value, a valid token included, with 400 and source error code {@code InvalidAuthenticationInfo},
     * while the SAS alone copies (live probe 2026-12-13). Asynchronous Copy Blob takes no copy-source authorization,
     * so the header does not refuse it.
     */
    @Test
    void aCopySourceBearerTokenBesideASourceSasIsABadRequestEvenWhenValid() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String sasSource = SOURCE + "?" + queryString(accountSas("b", "o", "r").query());

        ValidatableResponse response = given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", sasSource).header("x-ms-copy-source-authorization", "Bearer garbage")
                .put("/" + ACCOUNT + "/cs-dst/sas-and-garbage.txt").then();
        assertSourceRefused(response, 400, "InvalidAuthenticationInfo");
        response.body(containsString("<Message>Authentication information is not given in the correct format. "
                + "Check the value of Authorization header.</Message>"));
        assertSourceRefused(given().queryParams(destination).header("x-ms-requires-sync", "true")
                .header("x-ms-copy-source", sasSource).header("x-ms-copy-source-authorization", "Bearer garbage")
                .put("/" + ACCOUNT + "/cs-dst/sync-sas-and-garbage.txt").then(), 400, "InvalidAuthenticationInfo");

        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", sasSource)
                .put("/" + ACCOUNT + "/cs-dst/sas-only.txt").then().statusCode(201);
        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", sasSource)
                .header("x-ms-copy-source-authorization", "")
                .put("/" + ACCOUNT + "/cs-dst/sas-and-empty.txt").then().statusCode(201);
        assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", sasSource)
                .header("x-ms-copy-source-authorization", "Bearer " + tokenFor("https://storage.azure.com"))
                .put("/" + ACCOUNT + "/cs-dst/sas-and-token.txt").then(), 400, "InvalidAuthenticationInfo");
        assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", sasSource).header("x-ms-copy-source-authorization", "Bearer a b")
                .put("/" + ACCOUNT + "/cs-dst/sas-and-malformed.txt").then(), 400, "InvalidAuthenticationInfo");
        given().queryParams(destination).header("x-ms-copy-source", sasSource)
                .header("x-ms-copy-source-authorization", "Bearer garbage")
                .put("/" + ACCOUNT + "/cs-dst/async-sas-and-garbage.txt").then().statusCode(202);
    }

    /**
     * Beside a source SAS, {@code Bearer} with no token and {@code SharedKey} get 400 with no source error code, and
     * any other scheme 403 with none, for every From URL operation (live probe 2026-12-13).
     */
    @Test
    void anotherCopySourceAuthorizationBesideASourceSasIsRefusedWithoutASourceCode() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String sasSource = SOURCE + "?" + queryString(accountSas("b", "o", "r").query());

        assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", sasSource).header("x-ms-copy-source-authorization", "Bearer")
                .put("/" + ACCOUNT + "/cs-dst/sas-bearer.txt").then(), 400, null);
        assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", sasSource)
                .header("x-ms-copy-source-authorization", "SharedKey " + ACCOUNT + ":abc")
                .put("/" + ACCOUNT + "/cs-dst/sas-sharedkey.txt").then(), 400, null);
        assertSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", sasSource).header("x-ms-copy-source-authorization", "Basic YWJj")
                .put("/" + ACCOUNT + "/cs-dst/sas-basic.txt").then(), 403, null);
        assertSourceRefused(given().queryParams(destination).header("x-ms-requires-sync", "true")
                .header("x-ms-copy-source", sasSource).header("x-ms-copy-source-authorization", "Digest abc")
                .put("/" + ACCOUNT + "/cs-dst/sync-sas-digest.txt").then(), 403, null);
    }

    /**
     * Learn dates the copy-source status and error code, in the headers and the body, from version 2024-02-04, and a
     * live probe against Azure on 2026-12-13 left them out of the same refusal at 2023-11-03, with the same status. A
     * request without {@code x-ms-version} is read as the current version and gets them.
     */
    @Test
    void theCopySourceStatusAndErrorCodeAreReportedFromVersion20240204() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();

        given().queryParams(destination).header("x-ms-version", "2023-11-03").header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE).put("/" + ACCOUNT + "/cs-dst/old.txt").then().statusCode(401)
                .header("x-ms-error-code", "CannotVerifyCopySource")
                .header("x-ms-copy-source-status-code", nullValue())
                .header("x-ms-copy-source-error-code", nullValue())
                .body(containsString("<Code>CannotVerifyCopySource</Code>"))
                .body(containsString("<Message>Server failed to authenticate the request."))
                .body(not(containsString("<CopySourceStatusCode>")))
                .body(not(containsString("<CopySourceErrorCode>")))
                .body(not(containsString("<CopySourceErrorMessage>")));
        assertAnonymousSourceRefused(given().queryParams(destination).header("x-ms-version", "2024-02-04")
                .header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", SOURCE)
                .put("/" + ACCOUNT + "/cs-dst/new.txt").then());
        assertAnonymousSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE).put("/" + ACCOUNT + "/cs-dst/latest.txt").then());
    }

    @Test
    void copyBlobFromUrlTakesTheCopySourceBearerTokenButAsynchronousCopyBlobDoesNot() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String token = "Bearer " + tokenFor("https://" + ACCOUNT + ".blob.core.windows.net");

        given().queryParams(destination).header("x-ms-requires-sync", "true").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", token)
                .put("/" + ACCOUNT + "/cs-dst/sync.txt").then().statusCode(202);
        given().queryParams(destination).header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", token)
                .put("/" + ACCOUNT + "/cs-dst/async.txt").then().statusCode(403)
                .body(containsString("CannotVerifyCopySource"));
    }

    /**
     * A live probe on 2026-12-14 with a source SAS signed for HTTPS only on an {@code http://} source URL refused Put
     * Block From URL with 403 and source error code {@code AuthorizationProtocolMismatch}, and the source's protocol
     * message at every version. An {@code https://} source URL stages the block.
     */
    @Test
    void putBlockFromUrlRefusesAnHttpsOnlySourceSasOnAnHttpSourceUrl() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String httpsOnly = queryString(accountSas("b", "o", "r").protocol("https").query());
        String path = "/" + ACCOUNT + "/cs-src/a.txt";

        ValidatableResponse refused = putBlockFromUrl(destination, "http://localhost" + path + "?" + httpsOnly,
                "2025-11-05");
        assertSourceRefused(refused, 403, "AuthorizationProtocolMismatch");
        assertSourceMessage(refused, PROTOCOL_MESSAGE);
        assertLegacySourceRefusal(putBlockFromUrl(destination, "http://localhost" + path + "?" + httpsOnly,
                "2023-11-03"), PROTOCOL_MESSAGE);
        putBlockFromUrl(destination, "https://localhost" + path + "?" + httpsOnly, "2025-11-05").statusCode(201);
    }

    /**
     * The same live probe copied with an HTTPS-only source SAS on an {@code http://} source URL for Put Blob From URL
     * (201) and Copy Blob From URL (202), at 2023-11-03 and 2025-11-05 alike: only Put Block From URL checks it.
     */
    @Test
    void putBlobFromUrlAndCopyBlobFromUrlCopyWithAnHttpsOnlySourceSasOnAnHttpSourceUrl() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String source = "http://localhost/" + ACCOUNT + "/cs-src/a.txt?"
                + queryString(accountSas("b", "o", "r").protocol("https").query());

        for (String version : List.of("2023-11-03", "2025-11-05")) {
            given().queryParams(destination).header("x-ms-version", version).header("x-ms-blob-type", "BlockBlob")
                    .header("x-ms-copy-source", source)
                    .put("/" + ACCOUNT + "/cs-dst/put-blob-" + version + ".txt").then().statusCode(201);
            given().queryParams(destination).header("x-ms-version", version).header("x-ms-requires-sync", "true")
                    .header("x-ms-copy-source", source)
                    .put("/" + ACCOUNT + "/cs-dst/sync-" + version + ".txt").then().statusCode(202);
        }
    }

    /**
     * An {@code spr} Learn does not permit, such as {@code http}, makes a direct read {@code 403 AuthenticationFailed}
     * (live probe of the Queue service, 2026-12-13). The copy case was not probed; every From URL operation refuses it
     * as it refuses the other source SAS that cannot be verified.
     */
    @Test
    void aSourceSasWithAnUnpermittedProtocolReportsAuthenticationFailedFromTheSource() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String source = sasSource(accountSas("b", "o", "r").protocol("http").query());

        for (ValidatableResponse response : fromUrlOperations(destination, source, "2025-11-05")) {
            assertSourceRefused(response, 403, "AuthenticationFailed");
            assertSourceMessage(response, UNVERIFIABLE_MESSAGE);
        }
    }

    /** A copy source given as a path is read over the copy request's own scheme. */
    @Test
    void aPathCopySourceSasForHttpsOnlyTakesTheCopyRequestsScheme() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String source = "/" + ACCOUNT + "/cs-src/a.txt?"
                + queryString(accountSas("b", "o", "r").protocol("https").query());

        assertSourceRefused(putBlockFromUrl(destination, source, "2025-11-05"), 403, "AuthorizationProtocolMismatch");
        given().queryParams(destination).queryParam("comp", "block").queryParam("blockid", BLOCK_ID)
                .header("X-Forwarded-Proto", "https").header("x-ms-copy-source", source)
                .put("/" + ACCOUNT + "/cs-dst/relative-https.txt").then().statusCode(201);
    }

    /**
     * A live probe on 2026-12-14 answered a source SAS that is expired, not yet valid or signed by no account key
     * with 403 {@code CannotVerifyCopySource}, the Shared Key signature message, and from 2024-02-04 source status 403
     * and source error code {@code AuthenticationFailed}, on Put Blob From URL, Put Block From URL and Copy Blob From
     * URL alike.
     */
    @Test
    void aSourceSasThatCannotBeVerifiedReportsAuthenticationFailedFromTheSource() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        List<String> sources = List.of(
                sasSource(accountSas("b", "o", "r").start(inSeconds(-7200)).expiry(inSeconds(-3600)).query()),
                sasSource(accountSas("b", "o", "r").start(inSeconds(3600)).expiry(inSeconds(7200)).query()),
                sasSource(accountSas("b", "o", "r").query(OTHER_KEY)));

        for (String source : sources) {
            for (ValidatableResponse response : fromUrlOperations(destination, source, "2025-11-05")) {
                assertSourceRefused(response, 403, "AuthenticationFailed");
                assertSourceMessage(response, UNVERIFIABLE_MESSAGE);
            }
            for (ValidatableResponse response : fromUrlOperations(destination, source, "2023-11-03")) {
                assertLegacySourceRefusal(response, UNVERIFIABLE_MESSAGE);
            }
        }
    }

    /**
     * A live probe on 2026-12-14 answered a source SAS without Read ({@code r}) with 403 {@code CannotVerifyCopySource}
     * and the source's permission message at both 2023-11-03 and 2025-11-05, not the Shared Key signature message,
     * and at 2025-11-05 with source status 403 and source error code {@code AuthorizationPermissionMismatch}.
     */
    @Test
    void aSourceSasWithoutReadReportsThePermissionMismatchFromTheSource() {
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String source = sasSource(accountSas("b", "o", "w").query());

        for (ValidatableResponse response : fromUrlOperations(destination, source, "2025-11-05")) {
            assertSourceRefused(response, 403, "AuthorizationPermissionMismatch");
            assertSourceMessage(response, PERMISSION_MESSAGE);
        }
        for (ValidatableResponse response : fromUrlOperations(destination, source, "2023-11-03")) {
            assertLegacySourceRefusal(response, PERMISSION_MESSAGE);
        }
    }

    private static String sasSource(Map<String, String> sas) {
        return SOURCE + "?" + queryString(sas);
    }

    /** Put Blob From URL, Put Block From URL and Copy Blob From URL of {@code source} at {@code version}. */
    private static List<ValidatableResponse> fromUrlOperations(Map<String, String> destination, String source,
                                                               String version) {
        return List.of(
                given().queryParams(destination).header("x-ms-version", version).header("x-ms-blob-type", "BlockBlob")
                        .header("x-ms-copy-source", source).put("/" + ACCOUNT + "/cs-dst/put-blob.txt").then(),
                putBlockFromUrl(destination, source, version),
                given().queryParams(destination).header("x-ms-version", version).header("x-ms-requires-sync", "true")
                        .header("x-ms-copy-source", source).put("/" + ACCOUNT + "/cs-dst/sync.txt").then());
    }

    private static ValidatableResponse putBlockFromUrl(Map<String, String> destination, String source,
                                                       String version) {
        return given().queryParams(destination).queryParam("comp", "block").queryParam("blockid", BLOCK_ID)
                .header("x-ms-version", version).header("x-ms-copy-source", source)
                .put("/" + ACCOUNT + "/cs-dst/put-block.txt").then();
    }

    /** The source's message, as both the error's {@code Message} and its {@code CopySourceErrorMessage}. */
    private static void assertSourceMessage(ValidatableResponse response, String message) {
        response.body(containsString("<Message>" + message))
                .body(containsString("<CopySourceErrorMessage>" + message + "</CopySourceErrorMessage>"));
    }

    /** A refused source SAS before 2024-02-04: 403, the source's message, and no copy-source details. */
    private static void assertLegacySourceRefusal(ValidatableResponse response, String message) {
        response.statusCode(403)
                .header("x-ms-error-code", "CannotVerifyCopySource")
                .header("x-ms-copy-source-status-code", nullValue())
                .header("x-ms-copy-source-error-code", nullValue())
                .body(containsString("<Code>CannotVerifyCopySource</Code>"))
                .body(containsString("<Message>" + message))
                .body(not(containsString("<CopySourceStatusCode>")))
                .body(not(containsString("<CopySourceErrorCode>")))
                .body(not(containsString("<CopySourceErrorMessage>")));
    }

    @Test
    void putBlobFromUrlDoesNotReadAPrivateSourceWithTheDestinationsSharedKey() {
        TreeMap<String, String> headers = new TreeMap<>(Map.of("x-ms-blob-type", "BlockBlob",
                "x-ms-copy-source", SOURCE));

        assertAnonymousSourceRefused(signed(headers, "/cs-dst/by-key.txt", Map.of())
                .put("/" + ACCOUNT + "/cs-dst/by-key.txt").then());
    }

    @Test
    void putBlockFromUrlDoesNotReadAPrivateSourceWithTheDestinationsSharedKey() {
        Map<String, String> query = Map.of("comp", "block", "blockid", BLOCK_ID);

        assertAnonymousSourceRefused(signed(new TreeMap<>(Map.of("x-ms-copy-source", SOURCE)), "/cs-dst/block.txt",
                query).queryParams(query).put("/" + ACCOUNT + "/cs-dst/block.txt").then());
    }

    @Test
    void copyBlobFromUrlDoesNotReadAPrivateSourceWithTheDestinationsSharedKey() {
        TreeMap<String, String> headers = new TreeMap<>(Map.of("x-ms-requires-sync", "true",
                "x-ms-copy-source", SOURCE));

        assertAnonymousSourceRefused(signed(headers, "/cs-dst/sync-by-key.txt", Map.of())
                .put("/" + ACCOUNT + "/cs-dst/sync-by-key.txt").then());
    }

    @Test
    void theFromUrlOperationsDoNotReadAPrivateSourceWithTheDestinationsBearerToken() {
        String token = tokenFor("https://storage.azure.com");

        assertAnonymousSourceRefused(given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE).put("/" + ACCOUNT + "/cs-dst/put-blob.txt").then());
        assertAnonymousSourceRefused(given().auth().oauth2(token).queryParam("comp", "block")
                .queryParam("blockid", BLOCK_ID).header("x-ms-copy-source", SOURCE)
                .put("/" + ACCOUNT + "/cs-dst/put-block.txt").then());
        assertAnonymousSourceRefused(given().auth().oauth2(token).header("x-ms-requires-sync", "true")
                .header("x-ms-copy-source", SOURCE).put("/" + ACCOUNT + "/cs-dst/sync.txt").then());
    }

    @Test
    void aBearerDestinationReadsAPrivateSourceWithTheCopySourceBearerToken() {
        String token = tokenFor("https://storage.azure.com");
        String sourceToken = "Bearer " + token;

        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", sourceToken)
                .put("/" + ACCOUNT + "/cs-dst/put-blob.txt").then().statusCode(201);
        given().auth().oauth2(token).queryParam("comp", "block").queryParam("blockid", BLOCK_ID)
                .header("x-ms-copy-source", SOURCE).header("x-ms-copy-source-authorization", sourceToken)
                .put("/" + ACCOUNT + "/cs-dst/put-block.txt").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-requires-sync", "true").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", sourceToken)
                .put("/" + ACCOUNT + "/cs-dst/sync.txt").then().statusCode(202);
    }

    /**
     * On a source account whose {@code allowBlobPublicAccess} is false the anonymous read of the source is
     * {@code 401 NoAuthenticationInformation}, as a live probe against Azure on 2026-12-13 showed, both for a private
     * container and for one that kept a stored public access level. A copy-source Bearer token still reads it.
     */
    @Test
    void theFromUrlOperationsGetNoAuthenticationInformationWhenTheSourceAccountDisallowsPublicAccess() {
        String token = tokenFor("https://storage.azure.com");
        given().auth().oauth2(token).header("x-ms-blob-public-access", "container")
                .put("/" + ACCOUNT + "/cs-pub?restype=container").then().statusCode(201);
        given().auth().oauth2(token).header("x-ms-blob-type", "BlockBlob").body("public".getBytes())
                .put("/" + ACCOUNT + "/cs-pub/p.txt").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"location\":\"eastus\",\"properties\":{\"allowBlobPublicAccess\":false}}")
                .put(ARM_ACCOUNT + ARM_API).then().statusCode(200);
        Map<String, String> destination = accountSas("b", "o", "cw").query();
        String publicSource = "http://localhost/" + ACCOUNT + "/cs-pub/p.txt";

        assertAnonymousSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", SOURCE).put("/" + ACCOUNT + "/cs-dst/put-blob.txt").then());
        assertAnonymousSourceRefused(given().queryParams(destination).header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-copy-source", publicSource).put("/" + ACCOUNT + "/cs-dst/put-blob-pub.txt").then());
        assertAnonymousSourceRefused(given().queryParams(destination).queryParam("comp", "block")
                .queryParam("blockid", BLOCK_ID).header("x-ms-copy-source", publicSource)
                .put("/" + ACCOUNT + "/cs-dst/put-block.txt").then());
        assertAnonymousSourceRefused(given().queryParams(destination).header("x-ms-requires-sync", "true")
                .header("x-ms-copy-source", SOURCE).put("/" + ACCOUNT + "/cs-dst/sync-private.txt").then());
        assertAnonymousSourceRefused(given().queryParams(destination).header("x-ms-requires-sync", "true")
                .header("x-ms-copy-source", publicSource).put("/" + ACCOUNT + "/cs-dst/sync.txt").then());
        given().queryParams(destination).header("x-ms-blob-type", "BlockBlob").header("x-ms-copy-source", SOURCE)
                .header("x-ms-copy-source-authorization", "Bearer " + token)
                .put("/" + ACCOUNT + "/cs-dst/by-token.txt").then().statusCode(201);
    }

    @Test
    void asynchronousCopyBlobStillReadsASameAccountSourceWithTheDestinationsCredential() {
        given().auth().oauth2(tokenFor("https://storage.azure.com")).header("x-ms-copy-source", SOURCE)
                .put("/" + ACCOUNT + "/cs-dst/async-by-token.txt").then().statusCode(202);
        signed(new TreeMap<>(Map.of("x-ms-copy-source", SOURCE)), "/cs-dst/async-by-key.txt", Map.of())
                .put("/" + ACCOUNT + "/cs-dst/async-by-key.txt").then().statusCode(202);
    }

    /**
     * Azure reads the source of a From URL operation anonymously when the request names no source credential, and
     * the SDKs' live-recorded tests expect that read's answer in the copy-source headers.
     */
    private static void assertAnonymousSourceRefused(ValidatableResponse response) {
        assertSourceRefused(response, 401, "NoAuthenticationInformation");
        response.body(containsString("<Message>Server failed to authenticate the request."));
    }

    /**
     * A From URL copy refused because the source refused its read with {@code status} and {@code sourceCode}. A null
     * {@code sourceCode} asserts that the response carries no source error code, in the header or the body.
     */
    private static void assertSourceRefused(ValidatableResponse response, int status, String sourceCode) {
        response.statusCode(status)
                .header("x-ms-error-code", "CannotVerifyCopySource")
                .header("x-ms-copy-source-status-code", String.valueOf(status))
                .body(containsString("<CopySourceStatusCode>" + status + "</CopySourceStatusCode>"));
        if (sourceCode == null) {
            response.header("x-ms-copy-source-error-code", nullValue())
                    .body(not(containsString("<CopySourceErrorCode>")));
            return;
        }
        response.header("x-ms-copy-source-error-code", sourceCode)
                .body(containsString("<CopySourceErrorCode>" + sourceCode + "</CopySourceErrorCode>"));
    }

    /** A request with these x-ms- headers, signed with the development account key over {@code resource}. */
    private static RequestSpecification signed(TreeMap<String, String> msHeaders, String resource,
                                               Map<String, String> query) {
        msHeaders.put("x-ms-date", now());
        msHeaders.put("x-ms-version", VERSION);
        StringBuilder toSign = new StringBuilder("PUT\n\n\n\n\n\n\n\n\n\n\n\n");
        msHeaders.forEach((name, value) -> toSign.append(name).append(':').append(value).append('\n'));
        toSign.append('/').append(ACCOUNT).append('/').append(ACCOUNT).append(resource);
        new TreeMap<>(query).forEach((name, value) -> toSign.append('\n').append(name).append(':').append(value));

        RequestSpecification spec = given().config(RestAssured.config().encoderConfig(
                EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)));
        msHeaders.forEach(spec::header);
        return spec.header("Authorization", "SharedKey " + ACCOUNT + ":" + hmac(DEV_KEY, toSign.toString()));
    }

    private static String queryString(Map<String, String> query) {
        StringBuilder result = new StringBuilder();
        query.forEach((name, value) -> result.append(result.isEmpty() ? "" : "&").append(name).append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return result.toString();
    }
}
