package io.floci.az.services;

import io.floci.az.core.StoredObject;
import io.floci.az.core.auth.UserDelegationKeyMaterial;
import io.floci.az.services.blob.BlobServiceHandler;
import io.floci.core.storage.StorageFactory;
import io.floci.core.xml.XmlParser;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
public class BlobServiceTest {

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String CONTAINER = "test-container";
    private static final String BLOB = "test-blob.txt";
    private static final String BLOB_CONTENT = "Hello, Blob!";
    private static final String CUSTOMER_PROVIDED_KEY =
            "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=";
    private static final String CUSTOMER_PROVIDED_KEY_SHA256 =
            "hhAJ7E1Zn6sfQKvHbm+JiAz/WDPHnFSMmfkEXxkc2Qs=";
    private static final String DATALAKE_ID_FOR_TESTS = "00000000-0000-0000-0000-000000000000";
    private static final Pattern ISO_UTC_SECONDS = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z");

    @Inject
    UserDelegationKeyMaterial keyMaterial;

    @Inject
    StorageFactory storageFactory;

    @Inject
    BlobServiceHandler blobs;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void getBlobServicePropertiesReturnsXml() {
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .contentType("application/xml")
            .body(startsWith("<StorageServiceProperties>"))
            .body("StorageServiceProperties.Logging.Version", equalTo("1.0"))
            .body(containsString("<StaticWebsite>"))
            .body(not(containsString("XmlBuilder@")));
    }

    @Test
    void setBlobServicePropertiesReturns202() {
        given()
            .contentType("application/xml")
            .body("<StorageServiceProperties><Logging><Version>1.0</Version></Logging></StorageServiceProperties>")
            .when().put("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(202);
    }

    private static final String ONE_RULE = "<Cors><CorsRule><AllowedOrigins>http://app.test</AllowedOrigins>"
            + "<AllowedMethods>GET,PUT</AllowedMethods><AllowedHeaders>x-ms-*</AllowedHeaders>"
            + "<ExposedHeaders>x-ms-meta-*</ExposedHeaders><MaxAgeInSeconds>500</MaxAgeInSeconds></CorsRule></Cors>";

    private void setCors(String account, String corsXml) {
        given()
            .contentType("application/xml")
            .body("<StorageServiceProperties>" + corsXml + "</StorageServiceProperties>")
            .when().put("/{account}?restype=service&comp=properties", account)
            .then()
            .statusCode(202);
    }

    private void setCors(String corsXml) {
        setCors(ACCOUNT, corsXml);
    }

    @Test
    void getBlobServicePropertiesHasEmptyCorsByDefault() {
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body(containsString("<Cors/>"))
            .body(matchesPattern("(?s).*</MinuteMetrics><Cors/><StaticWebsite>.*"));
    }

    @Test
    void setCorsRulesAreReturned() {
        setCors(ONE_RULE);
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body("StorageServiceProperties.Cors.CorsRule.AllowedOrigins", equalTo("http://app.test"))
            .body("StorageServiceProperties.Cors.CorsRule.AllowedMethods", equalTo("GET,PUT"))
            .body("StorageServiceProperties.Cors.CorsRule.AllowedHeaders", equalTo("x-ms-*"))
            .body("StorageServiceProperties.Cors.CorsRule.ExposedHeaders", equalTo("x-ms-meta-*"))
            .body("StorageServiceProperties.Cors.CorsRule.MaxAgeInSeconds", equalTo("500"))
            .body(matchesPattern("(?s).*</MinuteMetrics><Cors>.*</Cors><StaticWebsite>.*"));
    }

    @Test
    void twoCorsRulesKeepTheirOrder() {
        setCors("<Cors>"
            + "<CorsRule><AllowedOrigins>http://first.test</AllowedOrigins><AllowedMethods>GET</AllowedMethods>"
            + "<AllowedHeaders>*</AllowedHeaders><ExposedHeaders>*</ExposedHeaders>"
            + "<MaxAgeInSeconds>1</MaxAgeInSeconds></CorsRule>"
            + "<CorsRule><AllowedOrigins>http://second.test</AllowedOrigins><AllowedMethods>PUT</AllowedMethods>"
            + "<AllowedHeaders>*</AllowedHeaders><ExposedHeaders>*</ExposedHeaders>"
            + "<MaxAgeInSeconds>2</MaxAgeInSeconds></CorsRule></Cors>");
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body("StorageServiceProperties.Cors.CorsRule.size()", equalTo(2))
            .body("StorageServiceProperties.Cors.CorsRule[0].AllowedOrigins", equalTo("http://first.test"))
            .body("StorageServiceProperties.Cors.CorsRule[1].AllowedOrigins", equalTo("http://second.test"));
    }

    @Test
    void setWithoutCorsKeepsRules() {
        setCors(ONE_RULE);
        given()
            .contentType("application/xml")
            .body("<StorageServiceProperties><Logging><Version>1.0</Version></Logging></StorageServiceProperties>")
            .when().put("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(202);
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body("StorageServiceProperties.Cors.CorsRule.AllowedOrigins", equalTo("http://app.test"));
    }

    @Test
    void emptyCorsClearsRules() {
        setCors(ONE_RULE);
        setCors("<Cors/>");
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body(containsString("<Cors/>"))
            .body(not(containsString("CorsRule")));
    }

    @Test
    void aCorsRuleInAnUnrelatedElementIsRejectedAndKeepsRules() {
        setCors(ONE_RULE);
        assertSetRejectedAndRulesKept("<Cors/><Other>" + ONE_RULE + "</Other>", "InvalidXmlDocument");
    }

    @Test
    void aRepeatedCorsFieldIsRejectedAndKeepsRules() {
        setCors(ONE_RULE);
        assertSetRejectedAndRulesKept(ONE_RULE.replace("<AllowedMethods>",
            "<AllowedOrigins>http://other.test</AllowedOrigins><AllowedMethods>"), "InvalidXmlDocument");
    }

    /** Azure answers a bad rule with a 400 and leaves the stored rules as they were. */
    private void assertSetRejectedAndRulesKept(String groups, String errorCode) {
        given()
            .contentType("application/xml")
            .body("<StorageServiceProperties>" + groups + "</StorageServiceProperties>")
            .when().put("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", errorCode);
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body("StorageServiceProperties.Cors.CorsRule.AllowedOrigins", equalTo("http://app.test"));
    }

    @Test
    void malformedSetKeepsRules() {
        setCors(ONE_RULE);
        given()
            .contentType("application/xml")
            .body("<StorageServiceProperties><Cors>")
            .when().put("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument");
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body("StorageServiceProperties.Cors.CorsRule.AllowedOrigins", equalTo("http://app.test"));
    }

    @Test
    void corsRulesBelongToOneAccount() {
        setCors(ONE_RULE);
        given()
            .when().get("/{account}?restype=service&comp=properties", "flataccount")
            .then()
            .statusCode(200)
            .body(containsString("<Cors/>"));
    }

    @Test
    void corsRulesDoNotShowAsContainers() {
        given().when().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        setCors(ONE_RULE);
        given()
            .when().get("/{account}?comp=list", ACCOUNT)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Containers.Container.size()", equalTo(1))
            .body(not(containsString("svcprops")));
    }

    @Test
    void aSetWithABadMaxAgeIsRejectedAndKeepsRules() {
        setCors(ONE_RULE);
        assertSetRejectedAndRulesKept(ONE_RULE.replace(">500<", ">abc<"), "InvalidXmlNodeValue");
    }

    @Test
    void resetClearsCorsRules() {
        setCors(ONE_RULE);
        given().post("/_floci/state/reset").then().statusCode(200);
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body(containsString("<Cors/>"))
            .body(not(containsString("CorsRule")));
    }

    @Test
    void blankSetBodyIsAcceptedAndKeepsRules() {
        setCors(ONE_RULE);
        given()
            .contentType("application/xml")
            .body("")
            .when().put("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(202);
        given()
            .when().get("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(200)
            .body("StorageServiceProperties.Cors.CorsRule.AllowedOrigins", equalTo("http://app.test"));
    }

    @Test
    void postBlobServicePropertiesIsNotImplemented() {
        given()
            .when().post("/{account}?restype=service&comp=properties", ACCOUNT)
            .then()
            .statusCode(501);
    }

    @Test
    void createAndDeleteContainer() {
        given()
            .when().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given()
            .when().delete("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then().statusCode(202);
    }

    @Test
    void createContainerTwiceReturnsConflict() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then().statusCode(409);
    }

    @Test
    void putAndGetBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-owner", "compat")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("x-ms-meta-owner", "compat")
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void pathStyleSharedKeyUploadsUseTheUrlAccountForContainerAndBlobOperations() {
        String account = "issue191account";
        String container = "issue191-container";
        String blob = "small-upload.txt";
        String authorization = "SharedKey " + account + ":signature";

        given()
            .header("Authorization", authorization)
            .queryParam("restype", "container")
            .when().put("/{account}/{container}", account, container)
            .then().statusCode(201);

        given()
            .header("Authorization", authorization)
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("application/octet-stream")
            .body(BLOB_CONTENT.getBytes(StandardCharsets.UTF_8))
            .when().put("/{account}/{container}/{blob}", account, container, blob)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", account, container, blob)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));

        String pathStyleContainer = "issue191-path-style";
        given()
            .header("Authorization", authorization)
            .queryParam("restype", "container")
            .when().put("/{account}/{container}", account, pathStyleContainer)
            .then().statusCode(201);

        given()
            .header("Authorization", authorization)
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("application/octet-stream")
            .body(BLOB_CONTENT.getBytes(StandardCharsets.UTF_8))
            .when().put("/{account}/{container}/{blob}", account, pathStyleContainer, blob)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", account, pathStyleContainer, blob)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void pathStyleBlockUploadUsesBlobRoutingWhenBlobNameContainsMessages() {
        String account = "issue191blockaccount";
        String container = "issue191-blocks";
        String blob = "messages.txt";
        String authorization = "SharedKey " + account + ":signature";
        String blockId = Base64.getEncoder().encodeToString("block-1".getBytes(StandardCharsets.UTF_8));
        String blockList = "<BlockList><Latest>" + blockId + "</Latest></BlockList>";

        given()
            .header("Authorization", authorization)
            .queryParam("restype", "container")
            .when().put("/{account}/{container}", account, container)
            .then().statusCode(201);

        given()
            .header("Authorization", authorization)
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                account, container, blob, blockId)
            .then().statusCode(201);

        given()
            .header("Authorization", authorization)
            .body(blockList)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", account, container, blob)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", account, container, blob)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void requestUrlSelectsBlobAccountWhenSharedKeyNamesAnotherAccount() {
        String accountA = "issue191keyaccount";
        String accountB = "issue191urlaccount";
        String container = "url-selected-container";
        String blob = "url-selected.txt";

        given()
            .queryParam("restype", "container")
            .when().put("/{account}/{container}", accountB, container)
            .then().statusCode(201);

        given()
            .header("Authorization", "SharedKey " + accountA + ":signature")
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", accountB, container, blob)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", accountB, container, blob)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));

        given()
            .when().get("/{account}/{container}/{blob}", accountA, container, blob)
            .then().statusCode(404);
    }

    @Test
    void blobContainerNamedMessagesSupportsContainerBlobUploadAndDownload() {
        String account = "messageroutingaccount";
        String blob = "file.txt";

        given()
            .queryParam("restype", "container")
            .when().put("/{account}/messages", account)
            .then().statusCode(201);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .when().put("/{account}/messages/{blob}", account, blob)
            .then().statusCode(201);

        given()
            .when().get("/{account}/messages/{blob}", account, blob)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void putBlobPersistsBlobHttpHeaders() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-blob-content-type", "image/png")
            .header("x-ms-blob-cache-control", "public, max-age=31536000")
            .header("x-ms-blob-content-disposition", "inline; filename=image.png")
            .header("x-ms-blob-content-encoding", "gzip")
            .header("x-ms-blob-content-language", "en-GB")
            .header("x-ms-blob-content-md5", "bLRINaECD0Zc/ikzY3bBuQ==")
            .header("Content-Type", "application/octet-stream")
            .body(BLOB_CONTENT.getBytes(StandardCharsets.UTF_8))
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("image/png"))
            .header("Cache-Control", equalTo("public, max-age=31536000"))
            .header("Content-Disposition", equalTo("inline; filename=image.png"))
            .header("Content-Encoding", equalTo("gzip"))
            .header("Content-Language", equalTo("en-GB"))
            .header("Content-MD5", equalTo("bLRINaECD0Zc/ikzY3bBuQ=="));
    }

    @Test
    void createDfsFile() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-version", "2023-11-03")
            .when().put("/{container}/dir/file.txt?resource=file", CONTAINER)
            .then()
            .statusCode(201)
            .header("x-ms-request-server-encrypted", "true");

        given()
            .when().get("/{account}/{container}/dir/file.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo(""));
    }

    @Test
    void getUserDelegationKeyReturnsAzureXmlForBearerAuth() {
        String xml = """
                <KeyInfo>
                  <Start>2026-07-15T10:00:00Z</Start>
                  <Expiry>2026-07-15T11:00:00Z</Expiry>
                </KeyInfo>
                """;

        String response = given()
            .header("Authorization", "Bearer fake-token")
            .header("x-ms-version", "2024-11-04")
            .contentType("application/xml")
            .body(xml)
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .extract().asString();

        assertThat(XmlParser.extractFirst(response, "SignedOid", null),
                equalTo("00000000-0000-0000-0000-000000000000"));
        assertThat(XmlParser.extractFirst(response, "SignedTid", null),
                equalTo("00000000-0000-0000-0000-000000000000"));
        assertThat(XmlParser.extractFirst(response, "SignedStart", null), equalTo("2026-07-15T10:00:00Z"));
        assertThat(XmlParser.extractFirst(response, "SignedExpiry", null), equalTo("2026-07-15T11:00:00Z"));
        assertThat(XmlParser.extractFirst(response, "SignedService", null), equalTo("b"));
        assertThat(XmlParser.extractFirst(response, "SignedVersion", null), equalTo("2024-11-04"));
        assertThat(XmlParser.extractFirst(response, "Value", null), not(isEmptyOrNullString()));
    }

    @Test
    void getUserDelegationKeyDefaultsMissingStart() {
        String expiry = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).withNano(0).toString();
        String xml = """
                <KeyInfo>
                  <Expiry>%s</Expiry>
                </KeyInfo>
                """.formatted(expiry);

        String response = given()
            .header("Authorization", "Bearer fake-token")
            .contentType("application/xml")
            .body(xml)
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(200)
            .extract().asString();

        assertThat(XmlParser.extractFirst(response, "SignedStart", null),
                matchesPattern(ISO_UTC_SECONDS));
        // Compare instants, not strings: OffsetDateTime.toString() omits the seconds field
        // when it is :00, so a string comparison fails whenever the test runs at a
        // zero-second wall-clock instant (1-in-60 flake).
        assertThat(OffsetDateTime.parse(XmlParser.extractFirst(response, "SignedExpiry", null)).toInstant(),
                equalTo(OffsetDateTime.parse(expiry).toInstant()));
    }

    @Test
    void getUserDelegationKeyRejectsMissingExpiry() {
        given()
            .header("Authorization", "Bearer fake-token")
            .contentType("application/xml")
            .body("<KeyInfo><Start>2026-07-15T10:00:00Z</Start></KeyInfo>")
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument");
    }

    @Test
    void getUserDelegationKeyRejectsMalformedTimestamp() {
        given()
            .header("Authorization", "Bearer fake-token")
            .contentType("application/xml")
            .body("<KeyInfo><Start>not-a-date</Start><Expiry>2026-07-15T11:00:00Z</Expiry></KeyInfo>")
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidXmlDocument");
    }

    @Test
    void getUserDelegationKeyRejectsExpiryBeforeStart() {
        given()
            .header("Authorization", "Bearer fake-token")
            .contentType("application/xml")
            .body("<KeyInfo><Start>2026-07-15T11:00:00Z</Start><Expiry>2026-07-15T10:00:00Z</Expiry></KeyInfo>")
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "OutOfRangeInput");
    }

    @Test
    void getUserDelegationKeyRejectsDurationsOverSevenDays() {
        given()
            .header("Authorization", "Bearer fake-token")
            .contentType("application/xml")
            .body("<KeyInfo><Start>2026-07-15T10:00:00Z</Start><Expiry>2026-07-23T10:00:00Z</Expiry></KeyInfo>")
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "OutOfRangeInput");
    }

    @Test
    void getUserDelegationKeyRequiresBearerAuth() {
        String xml = """
                <KeyInfo>
                  <Start>2026-07-15T10:00:00Z</Start>
                  <Expiry>2026-07-15T11:00:00Z</Expiry>
                </KeyInfo>
                """;

        given()
            .contentType("application/xml")
            .body(xml)
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");

        given()
            .header("Authorization", "SharedKey " + ACCOUNT + ":ignored")
            .contentType("application/xml")
            .body(xml)
            .when().post("/{account}?restype=service&comp=userdelegationkey", ACCOUNT)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void expiredSasReturnsAuthenticationFailed() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}/{blob}?se=2000-01-01T00%3A00Z&sp=r&sv=2026-04-06&sr=b&sig=ignored",
                    ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed")
            .body(containsString("AuthenticationFailed"));
    }

    @Test
    void validReadSasCanReadBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB,
                    sas("r", "b", CONTAINER, BLOB))
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void legacySasCanReadBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB,
                    legacySas(CONTAINER, BLOB))
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void sasWithSignedRepeatedQueryValuesCanReadBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .queryParam("operation", "read", "metadata")
            .when().get("/{account}/{container}/{blob}?{sas}",
                    ACCOUNT, CONTAINER, BLOB, sasWithSignedRepeatedQueryValues(CONTAINER, BLOB))
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void arbitraryNonExpiredSasReturnsAuthenticationFailed() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        String se = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).withNano(0).toString();
        given()
            .when().get("/{account}/{container}/{blob}?se={se}&sp=r&sv=2024-11-04&sr=b&sig=ignored",
                    ACCOUNT, CONTAINER, BLOB, se)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void accountNameCannotBeUsedToForgeUserDelegationSas() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        String forgedSas = sasSignedWith(
                legacyPublicSigningKey(ACCOUNT), "r", "b", CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB, forgedSas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void sasWithExpiredUserDelegationKeyReturnsAuthenticationFailed() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        OffsetDateTime keyStart = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2).withNano(0);
        OffsetDateTime keyExpiry = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1).withNano(0);

        given()
            .when().get("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB,
                    sas("r", "b", CONTAINER, BLOB, keyStart, keyExpiry))
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void readOnlySasCannotWrite() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB,
                    sas("r", "b", CONTAINER, BLOB))
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");
    }

    @Test
    void appendOnlySasCannotCreateOrOverwriteBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String appendOnlySas = sas("a", "b", CONTAINER, BLOB);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("new")
            .when().put("/{account}/{container}/{blob}?{sas}",
                    ACCOUNT, CONTAINER, BLOB, appendOnlySas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("original")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("overwritten")
            .when().put("/{account}/{container}/{blob}?{sas}",
                    ACCOUNT, CONTAINER, BLOB, appendOnlySas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo("original"));
    }

    @Test
    void setBlobPropertiesReplacesHttpHeaders() {
        putTestBlob(BLOB_CONTENT);

        given()
            .header("x-ms-blob-content-type", "text/html")
            .header("x-ms-blob-cache-control", "no-store")
            .when().put("/{account}/{container}/{blob}?comp=properties", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("text/html"))
            .header("Cache-Control", "no-store");

        given()
            .header("x-ms-blob-content-type", "text/plain")
            .when().put("/{account}/{container}/{blob}?comp=properties", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Cache-Control", nullValue());
    }

    @Test
    void appendOnlySasCannotMutateMetadataOrBlockList() {
        putTestBlob(BLOB_CONTENT);
        String appendOnlySas = sas("a", "b", CONTAINER, BLOB);
        String blockId = Base64.getEncoder().encodeToString("block-1".getBytes(StandardCharsets.UTF_8));

        given()
            .header("x-ms-meta-owner", "attacker")
            .when().put("/{account}/{container}/{blob}?comp=metadata&{sas}",
                    ACCOUNT, CONTAINER, BLOB, appendOnlySas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .body("chunk")
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}&{sas}",
                    ACCOUNT, CONTAINER, BLOB, blockId, appendOnlySas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .body("<BlockList><Latest>" + blockId + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist&{sas}",
                    ACCOUNT, CONTAINER, BLOB, appendOnlySas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");
    }

    @Test
    void appendOnlySasCanAppendToAppendBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "AppendBlob")
            .body("")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .body("first")
            .when().put("/{account}/{container}/{blob}?comp=appendblock&{sas}",
                    ACCOUNT, CONTAINER, BLOB, sas("a", "b", CONTAINER, BLOB))
            .then()
            .statusCode(201)
            .header("x-ms-blob-append-offset", "0")
            .header("x-ms-blob-committed-block-count", "1");

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo("first"));
    }

    @Test
    void writeOnlySasCanAppendToAppendBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "AppendBlob")
            .body("")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .body("first")
            .when().put("/{account}/{container}/{blob}?comp=appendblock&{sas}",
                    ACCOUNT, CONTAINER, BLOB, sas("w", "b", CONTAINER, BLOB))
            .then()
            .statusCode(201)
            .header("x-ms-blob-append-offset", "0")
            .header("x-ms-blob-committed-block-count", "1");

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo("first"));
    }

    @Test
    void appendBlockHonorsConditionsAndLeaseGuards() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "AppendBlob")
            .body("")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .header("If-Match", "wrong-etag")
            .body("blocked")
            .put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        given()
            .header("x-ms-blob-condition-appendpos", "1")
            .body("blocked")
            .put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "AppendPositionConditionNotMet");

        given()
            .header("x-ms-blob-condition-maxsize", "0")
            .body("blocked")
            .put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "MaxBlobSizeConditionNotMet");

        String leaseId = given()
            .header("x-ms-lease-action", "acquire")
            .header("x-ms-lease-duration", "-1")
            .put("/{account}/{container}/{blob}?comp=lease", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract().header("x-ms-lease-id");

        given()
            .body("blocked")
            .put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "LeaseIdMissing");

        given()
            .header("x-ms-lease-id", leaseId)
            .body("appended")
            .put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo("appended"));
    }

    @Test
    void appendBlockAnswersLastModifiedAndServerEncrypted() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "AppendBlob")
            .body("")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        Response appended = given()
            .body("first")
            .put("/{account}/{container}/{blob}?comp=appendblock", ACCOUNT, CONTAINER, BLOB);
        appended.then()
            .statusCode(201)
            .header("Last-Modified", notNullValue())
            .header("x-ms-request-server-encrypted", "true");

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(appended.header("ETag")))
            .header("Last-Modified", equalTo(appended.header("Last-Modified")));
    }

    @Test
    void putBlobAnswersAQuotedHexEtag() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .put("/{account}/{container}/etag-format.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201)
            .header("ETag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"));
    }

    @Test
    void listBlobsReportsTheEtagWithoutQuotes() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String etag = given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .put("/{account}/{container}/etag-listed.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201)
            .extract().header("ETag");

        given()
            .when().get("/{account}/{container}?restype=container&comp=list&prefix=etag-listed", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Blobs.Blob.Properties.Etag", equalTo(etag.substring(1, etag.length() - 1)));
    }

    @Test
    void ifMatchWithTheQuotedEtagFromPutBlobMatches() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String etag = given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .put("/{account}/{container}/etag-match.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201)
            .extract().header("ETag");

        given()
            .header("If-Match", etag)
            .when().get("/{account}/{container}/etag-match.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(etag));
    }

    @Test
    void copyBlobAnswersAQuotedHexEtag() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .put("/{account}/{container}/etag-copy-source.txt", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/etag-copy-source.txt")
            .when()
            .put("/{account}/{container}/etag-copy.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202)
            .header("ETag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"));
    }

    @Test
    void getContainerPropertiesKeepsTheEtagAndLastModifiedFromCreateContainer() {
        Response created = given()
            .put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        created.then().statusCode(201);
        String etag = created.header("ETag");
        String lastModified = created.header("Last-Modified");

        for (int i = 0; i < 2; i++) {
            given()
                .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
                .then()
                .statusCode(200)
                .header("ETag", equalTo(etag))
                .header("Last-Modified", equalTo(lastModified));
        }
        given()
            .when().head("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(etag));
    }

    @Test
    void listContainersKeepsTheEtagFromCreateContainer() {
        String etag = given()
            .put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201)
            .extract().header("ETag");

        for (int i = 0; i < 2; i++) {
            given()
                .when().get("/{account}?comp=list&prefix={prefix}", ACCOUNT, CONTAINER)
                .then()
                .statusCode(200)
                .body("EnumerationResults.Containers.Container.Properties.Etag", equalTo(etag));
        }
    }

    @Test
    void recreatingAContainerGivesItANewEtag() {
        String first = given()
            .put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201)
            .extract().header("ETag");
        given().delete("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(202);
        String second = given()
            .put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201)
            .extract().header("ETag");

        assertThat(second, not(equalTo(first)));
        given()
            .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(second));
    }

    @Test
    void aContainerStoredWithoutAnEtagGetsOneOnItsFirstReadAndKeepsIt() {
        String key = storeLegacyContainer();

        String etag = given()
            .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"))
            .extract().header("ETag");
        String lastModified = given()
            .when().head("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(etag))
            .extract().header("Last-Modified");
        given()
            .when().get("/{account}?comp=list&prefix={prefix}", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Containers.Container.Properties.Etag", equalTo(etag))
            .body("EnumerationResults.Containers.Container.Properties.Last-Modified", equalTo(lastModified));

        StoredObject stored = storageFactory.<StoredObject>create("blob").get(key).orElseThrow();
        assertThat(stored.etag(), equalTo(etag));
        assertThat(stored.lastModified(), not(equalTo(Instant.EPOCH)));
        assertThat(stored.metadata(), hasEntry("DataLakeFilesystemProperties", "a2V5PXZhbHVl"));
    }

    @Test
    void listContainersStoresTheEtagItGivesAContainerStoredWithoutOne() {
        String key = storeLegacyContainer();

        String etag = given()
            .when().get("/{account}?comp=list&prefix={prefix}", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .extract().path("EnumerationResults.Containers.Container.Properties.Etag");

        assertThat(etag, matchesPattern("^\"0x[A-F0-9]{15,}\"$"));
        assertThat(storageFactory.<StoredObject>create("blob").get(key).orElseThrow().etag(), equalTo(etag));
        given()
            .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(etag));
    }

    @Test
    void aDataLakeFilesystemDeleteRemovesItsSnapshots() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("original")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB).then().statusCode(201);
        String snapshot = given().put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201).extract().header("x-ms-snapshot");
        given().get("/{account}/{container}/{blob}?snapshot=" + snapshot, ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body(equalTo("original"));

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().delete("/{container}?resource=filesystem", CONTAINER)
            .then().statusCode(202);
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("new")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB).then().statusCode(201);

        given().get("/{account}/{container}/{blob}?snapshot=" + snapshot, ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(404);
        given().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB).then().statusCode(202);
    }

    @Test
    void dataLakeFilesystemPropertiesKeepTheEtagGivenToAFilesystemStoredWithoutOne() {
        storeLegacyContainer();

        String etag = given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().head("/{container}?resource=filesystem", CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"))
            .header("x-ms-properties", equalTo("a2V5PXZhbHVl"))
            .extract().header("ETag");
        given()
            .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(etag));
    }

    @Test
    void aBlobReadOfTheHierarchicalRootGivesAContainerStoredWithoutAnEtagOne() {
        storeLegacyContainer();

        String etag = given()
            .urlEncodingEnabled(false)
            .when().head("/" + ACCOUNT + "/" + CONTAINER + "/%2F")
            .then()
            .statusCode(200)
            .header("ETag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"))
            .header("Last-Modified", not(equalTo("Thu, 01 Jan 1970 00:00:00 GMT")))
            .extract().header("ETag");
        given()
            .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(etag));
    }

    /** Stores a container the way versions before stored container ETags did: no ETag, Last-Modified at the epoch. */
    private String storeLegacyContainer() {
        String key = "__ns__:" + ACCOUNT + "/" + CONTAINER;
        storageFactory.create("blob").put(key, new StoredObject("", new byte[0],
                Map.of("DataLakeFilesystemProperties", "a2V5PXZhbHVl"), Instant.EPOCH, ""));
        return key;
    }

    @Test
    void putBlobWithIfNoneMatchStarOverAnExistingBlobIsBlobAlreadyExists() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("If-None-Match", "*")
            .body("first")
            .put("/{account}/{container}/create-only.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("If-None-Match", "*")
            .body("second")
            .put("/{account}/{container}/create-only.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobAlreadyExists");

        given()
            .when().get("/{account}/{container}/create-only.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo("first"));
    }

    @Test
    void putBlobWithIfNoneMatchStarReportsAnActiveLeaseBeforeTheBlobExists() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("leased")
            .put("/{account}/{container}/create-only-leased.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201);
        given()
            .header("x-ms-lease-action", "acquire")
            .header("x-ms-lease-duration", "-1")
            .put("/{account}/{container}/create-only-leased.txt?comp=lease", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("If-None-Match", "*")
            .body("second")
            .put("/{account}/{container}/create-only-leased.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "LeaseIdMissing");
    }

    @Test
    void putBlobWithIfNoneMatchOfTheCurrentEtagIsConditionNotMet() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String etag = given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("first")
            .put("/{account}/{container}/etag-guarded.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(201)
            .extract().header("ETag");

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("If-None-Match", etag)
            .body("second")
            .put("/{account}/{container}/etag-guarded.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");
    }

    @Test
    void snapshotScopedSasCanReadOnlyItsSnapshot() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("original")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        String snapshot = given()
            .when().put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract()
            .header("x-ms-snapshot");

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("changed")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        String snapshotSas = snapshotSas("r", CONTAINER, BLOB, snapshot);
        given()
            .when().get("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB, snapshotSas)
            .then()
            .statusCode(200)
            .body(equalTo("original"));

        given()
            .when().get("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB,
                    snapshotSas.replace("snapshot=" + snapshot + "&", ""))
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void snapshotHonorsConditionsAndSuppliedLeaseId() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String etag = given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("original")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract()
            .header("ETag");

        given()
            .header("If-Match", "not-the-blob-etag")
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        String leaseId = given()
            .header("x-ms-lease-action", "acquire")
            .header("x-ms-lease-duration", "-1")
            .put("/{account}/{container}/{blob}?comp=lease", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract()
            .header("x-ms-lease-id");

        given()
            .header("If-Match", etag)
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201);

        given()
            .header("x-ms-lease-id", "00000000-0000-0000-0000-000000000000")
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "LeaseIdMismatchWithBlobOperation");

        given()
            .header("x-ms-lease-id", leaseId)
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201);
    }

    @Test
    void deletingBaseBlobRequiresSnapshotDisposition() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("original")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        String firstSnapshot = given()
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract()
            .header("x-ms-snapshot");

        given()
            .delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "SnapshotsPresent");

        given()
            .header("x-ms-delete-snapshots", "only")
            .delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(202);

        given()
            .get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo("original"));

        given()
            .get("/{account}/{container}/{blob}?snapshot={snapshot}", ACCOUNT, CONTAINER, BLOB, firstSnapshot)
            .then()
            .statusCode(404);

        String secondSnapshot = given()
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract()
            .header("x-ms-snapshot");

        given()
            .header("x-ms-delete-snapshots", "include")
            .delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(202);

        given()
            .get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(404);

        given()
            .get("/{account}/{container}/{blob}?snapshot={snapshot}", ACCOUNT, CONTAINER, BLOB, secondSnapshot)
            .then()
            .statusCode(404);
    }

    @Test
    void snapshotDeletionDoesNotMatchColonNamedSiblingBlobs() {
        String siblingBlob = BLOB + ":sibling";
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("base")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("sibling")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, siblingBlob);

        String siblingSnapshot = given()
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, siblingBlob)
            .then()
            .statusCode(201)
            .extract()
            .header("x-ms-snapshot");

        given()
            .delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(202);

        given()
            .get("/{account}/{container}/{blob}?snapshot={snapshot}",
                    ACCOUNT, CONTAINER, siblingBlob, siblingSnapshot)
            .then()
            .statusCode(200)
            .body(equalTo("sibling"));

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("base")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201);

        given()
            .header("x-ms-delete-snapshots", "only")
            .delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(202);

        given()
            .get("/{account}/{container}/{blob}?snapshot={snapshot}",
                    ACCOUNT, CONTAINER, siblingBlob, siblingSnapshot)
            .then()
            .statusCode(200)
            .body(equalTo("sibling"));
    }

    @Test
    void deletingContainerRemovesSnapshots() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("original")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        String snapshot = given()
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract()
            .header("x-ms-snapshot");

        given()
            .delete("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202);

        given()
            .get("/{account}/{container}/{blob}?snapshot={snapshot}", ACCOUNT, CONTAINER, BLOB, snapshot)
            .then()
            .statusCode(404);
    }

    @Test
    void snapshotMutationsReturnSnapshotsPresent() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("original")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        String snapshot = given()
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract()
            .header("x-ms-snapshot");

        given()
            .put("/{account}/{container}/{blob}?comp=snapshot&snapshot={snapshot}",
                    ACCOUNT, CONTAINER, BLOB, snapshot)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "SnapshotsPresent");

        given()
            .header("x-ms-lease-action", "acquire")
            .header("x-ms-lease-duration", "-1")
            .put("/{account}/{container}/{blob}?comp=lease&snapshot={snapshot}",
                    ACCOUNT, CONTAINER, BLOB, snapshot)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "SnapshotsPresent");
    }

    @Test
    void createOnlySasCanCreateButCannotOverwriteBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String createOnlySas = sas("c", "b", CONTAINER, BLOB);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("created")
            .when().put("/{account}/{container}/{blob}?{sas}",
                    ACCOUNT, CONTAINER, BLOB, createOnlySas)
            .then()
            .statusCode(201);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("overwritten")
            .when().put("/{account}/{container}/{blob}?{sas}",
                    ACCOUNT, CONTAINER, BLOB, createOnlySas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo("created"));
    }

    @Test
    void writeSasCanCreateAndOverwriteBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String writeSas = sas("w", "b", CONTAINER, BLOB);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("created")
            .when().put("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB, writeSas)
            .then()
            .statusCode(201);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("overwritten")
            .when().put("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB, writeSas)
            .then()
            .statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo("overwritten"));
    }

    @Test
    void pathScopedSasCannotAccessSiblingBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("allowed")
            .put("/{account}/{container}/allowed.txt", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("denied")
            .put("/{account}/{container}/denied.txt", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}/denied.txt?{sas}", ACCOUNT, CONTAINER,
                    sas("r", "b", CONTAINER, "allowed.txt"))
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void filesystemScopedSasCanAccessMultipleBlobsInContainer() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        for (String name : new String[] {"one.txt", "two.txt"}) {
            given()
                .header("x-ms-blob-type", "BlockBlob")
                .body(name)
                .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, name);
        }
        String sas = sas("rl", "c", CONTAINER, null);

        given()
            .when().get("/{account}/{container}/one.txt?{sas}", ACCOUNT, CONTAINER, sas)
            .then()
            .statusCode(200)
            .body(equalTo("one.txt"));

        given()
            .when().get("/{account}/{container}/two.txt?{sas}", ACCOUNT, CONTAINER, sas)
            .then()
            .statusCode(200)
            .body(equalTo("two.txt"));
    }

    @Test
    void containerListRequiresListPermission() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}?restype=container&comp=list&{sas}", ACCOUNT, CONTAINER,
                    sas("r", "c", CONTAINER, null))
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .when().get("/{account}/{container}?restype=container&comp=list&{sas}", ACCOUNT, CONTAINER,
                    sas("l", "c", CONTAINER, null))
            .then()
            .statusCode(200);
    }

    @Test
    void deleteRequiresDeletePermission() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .when().delete("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB,
                    sas("r", "b", CONTAINER, BLOB))
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .when().delete("/{account}/{container}/{blob}?{sas}", ACCOUNT, CONTAINER, BLOB,
                    sas("d", "b", CONTAINER, BLOB))
            .then()
            .statusCode(202);
    }

    @Test
    void dataLakeDeleteMissingPathReturnsPathNotFound() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().delete("/{container}/missing?recursive=true", CONTAINER)
            .then()
            .statusCode(404)
            .contentType("application/json")
            .header("x-ms-error-code", "PathNotFound")
            .body("error.code", equalTo("PathNotFound"))
            .body("error.message", equalTo("The specified path does not exist."));
    }

    @Test
    void dataLakeReadMissingPathReturnsPathNotFound() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/missing.txt", CONTAINER)
            .then()
            .statusCode(404)
            .contentType("application/json")
            .header("x-ms-error-code", "PathNotFound")
            .body("error.code", equalTo("PathNotFound"))
            .body("error.message", equalTo("The specified path does not exist."));
    }

    @Test
    void dataLakeReadMissingFilesystemReturnsFilesystemNotFound() {
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/missing-filesystem/file.txt")
            .then()
            .statusCode(404)
            .contentType("application/json")
            .header("x-ms-error-code", "FilesystemNotFound")
            .body("error.code", equalTo("FilesystemNotFound"))
            .body("error.message", equalTo("The specified filesystem does not exist."));
    }

    @Test
    void blobDeleteMissingBlobStillReturnsBlobNotFound() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().delete("/{account}/{container}/missing", ACCOUNT, CONTAINER)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "BlobNotFound");
    }

    @Test
    void dataLakeRecursiveDeleteRemovesDirectoryAndDescendants() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/dir?resource=directory", CONTAINER)
            .then().statusCode(201);
        for (String path : new String[] {"dir/a.txt", "dir/sub/b.txt"}) {
            given()
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .when().put("/{container}/{path}?resource=file", CONTAINER, path)
                .then().statusCode(201);
        }

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().delete("/{container}/dir?recursive=true", CONTAINER)
            .then().statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths", hasSize(0));
    }

    @Test
    void dataLakeOperationsAnswerOnTheEmulatorDfsHost() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String dfsHost = ACCOUNT + ".dfs.localhost.floci.io:4577";

        given()
            .header("Host", dfsHost)
            .when().put("/{container}/dir/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", dfsHost)
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", hasItem("dir/file.txt"));

        given()
            .header("Host", dfsHost)
            .when().head("/{container}/dir/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "file");
    }

    @Test
    void blobHostIsNotTreatedAsDataLake() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".blob.localhost.floci.io")
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(501);
    }

    @Test
    void dataLakeNonRecursiveDeleteRejectsNonEmptyDirectory() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/dir?resource=directory", CONTAINER)
            .then().statusCode(201);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/dir/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().delete("/{container}/dir?recursive=false", CONTAINER)
            .then()
            .statusCode(409)
            .contentType("application/json")
            .header("x-ms-error-code", "DirectoryNotEmpty")
            .body("error.code", equalTo("DirectoryNotEmpty"));

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", hasItem("dir/file.txt"));
    }

    @Test
    void dataLakeNonRecursiveDeleteAllowsEmptyDirectory() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/empty?resource=directory", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().delete("/{container}/empty?recursive=false", CONTAINER)
            .then().statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&directory=empty", CONTAINER)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "PathNotFound");
    }

    @Test
    void dataLakeRecursiveDeleteSupportsImplicitDirectory() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/implicit/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().delete("/{container}/implicit?recursive=true", CONTAINER)
            .then().statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths", hasSize(0));
    }

    @Test
    void dataLakeGetStatusReturnsFileAndImplicitDirectoryProperties() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/implicit/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/implicit/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "file")
            .header("Content-Length", "0")
            .header("x-ms-owner", DATALAKE_ID_FOR_TESTS)
            .header("x-ms-group", DATALAKE_ID_FOR_TESTS);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/implicit", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "directory")
            .header("Content-Length", "0")
            .header("x-ms-permissions", "rwxr-x---")
            .header("x-ms-meta-hdi_isfolder", nullValue());

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/missing", CONTAINER)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "PathNotFound");
    }

    @Test
    void dataLakeCustomerProvidedKeyIsRequiredToGetEncryptedPathStatus() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .when().put("/{container}/encrypted.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/encrypted.txt", CONTAINER)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobUsesCustomerSpecifiedEncryption");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", Base64.getEncoder().encodeToString(new byte[32]))
            .header("x-ms-encryption-key-sha256", "Zmh6rfhivXdsj8GLjp+OIAiXFIVu4jOzkCpZHQ1fKSU=")
            .header("x-ms-encryption-algorithm", "AES256")
            .queryParam("action", "getStatus")
            .when().head("/{container}/encrypted.txt", CONTAINER)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobCustomerSpecifiedEncryptionMismatch");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", Base64.getEncoder().encodeToString(new byte[32]))
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .queryParam("action", "getStatus")
            .when().head("/{container}/encrypted.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .queryParam("action", "getStatus")
            .when().head("/{container}/encrypted.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256);
    }

    @Test
    void dataLakeCustomerProvidedKeyIsRequiredToUpdateEncryptedPath() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .when().put("/{container}/encrypted.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .body(BLOB_CONTENT)
            .when().patch("/{container}/encrypted.txt?action=append&position=0", CONTAINER)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobUsesCustomerSpecifiedEncryption");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", Base64.getEncoder().encodeToString(new byte[32]))
            .header("x-ms-encryption-key-sha256", "Zmh6rfhivXdsj8GLjp+OIAiXFIVu4jOzkCpZHQ1fKSU=")
            .header("x-ms-encryption-algorithm", "AES256")
            .body(BLOB_CONTENT)
            .when().patch("/{container}/encrypted.txt?action=append&position=0", CONTAINER)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobCustomerSpecifiedEncryptionMismatch");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body(BLOB_CONTENT)
            .when().patch("/{container}/encrypted.txt?action=append&position=0", CONTAINER)
            .then().statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().patch("/{container}/encrypted.txt?action=flush&position={position}",
                    CONTAINER, BLOB_CONTENT.length())
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobUsesCustomerSpecifiedEncryption");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", Base64.getEncoder().encodeToString(new byte[32]))
            .header("x-ms-encryption-key-sha256", "Zmh6rfhivXdsj8GLjp+OIAiXFIVu4jOzkCpZHQ1fKSU=")
            .header("x-ms-encryption-algorithm", "AES256")
            .when().patch("/{container}/encrypted.txt?action=flush&position={position}",
                    CONTAINER, BLOB_CONTENT.length())
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobCustomerSpecifiedEncryptionMismatch");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .when().patch("/{container}/encrypted.txt?action=flush&position={position}",
                    CONTAINER, BLOB_CONTENT.length())
            .then().statusCode(200);
    }

    @Test
    void dataLakeGetStatusRestoresLegacyDirectoryMetadata() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        storageFactory.create("blob").put(
                ACCOUNT + "/" + CONTAINER + "/legacy",
                new StoredObject(
                        "legacy",
                        new byte[0],
                        Map.of("Name", "legacy", "DataLakeResourceType", "directory"),
                        Instant.now(),
                        "legacy-etag"));

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().head("/{container}/legacy", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "directory")
            .header("x-ms-meta-hdi_isfolder", "true");
    }

    @Test
    void dataLakeAppendAndFlushCommitsOutOfOrderChunks() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        // Stage the second chunk first. ABFS may have multiple async writes in flight.
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .contentType("application/octet-stream")
            .body("def".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append")
            .queryParam("position", 3)
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .contentType("application/octet-stream")
            .body("abc".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append")
            .queryParam("position", 0)
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(202);

        // Appended data is uncommitted until flush, so status still reports the empty file.
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("Content-Length", "0");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush")
            .queryParam("position", 6)
            .queryParam("retainUncommittedData", false)
            .queryParam("close", true)
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(200);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "file")
            .header("Content-Length", "6");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo("abcdef"));
    }

    @Test
    void dataLakeFlushRejectsNonContiguousData() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .contentType("application/octet-stream")
            .body("def".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append")
            .queryParam("position", 3)
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush")
            .queryParam("position", 6)
            .when().put("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(400)
            .contentType("application/json")
            .header("x-ms-error-code", "InvalidFlushPosition")
            .body("error.code", equalTo("InvalidFlushPosition"));
    }

    @Test
    void dataLakeCreatePathRejectsNonZeroContentLength() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .contentType("application/octet-stream")
            .body("payload".getBytes(StandardCharsets.UTF_8))
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(400)
            .contentType("application/json")
            .header("x-ms-error-code", "ContentLengthMustBeZero")
            .body("error.code", equalTo("ContentLengthMustBeZero"));
    }

    @Test
    void dataLakeRenameMovesImplicitDirectoryTreeLikeHadoopFileOutputCommitter() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        String parent = "output/_temporary/0";
        String source = parent + "/_temporary/attempt_001";
        String destination = parent + "/task_001";
        String child = source + "/part-00000.parquet";
        String movedChild = destination + "/part-00000.parquet";

        // Spark creates the commit parent, but the attempt directory can be implicit:
        // only the part file itself exists below it.
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/{path}?resource=directory", CONTAINER, parent)
            .then().statusCode(201);

        createAndFlushDataLakeFile(child, "parquet-bytes");

        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/" + source, StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .header("If-None-Match", "*")
            .when().put("/{container}/{path}", CONTAINER, destination)
            .then()
            .statusCode(201)
            .header("Content-Length", "0");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/{path}", CONTAINER, source)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "PathNotFound");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/{path}", CONTAINER, destination)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "directory");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/{path}", CONTAINER, movedChild)
            .then()
            .statusCode(200)
            .body(equalTo("parquet-bytes"));
    }

    /** A rename source whose query (its SAS) does not percent-decode is a malformed source, not a server error. */
    @Test
    void dataLakeRenameWithAMalformedSourceQueryIsInvalidSourceUri() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        createAndFlushDataLakeFile("source.txt", "source-data");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", "/" + CONTAINER + "/source.txt?sig=%zz")
            .when().put("/{container}/destination.txt", CONTAINER)
            .then()
            .statusCode(400)
            .body(containsString("InvalidSourceUri"));

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/source.txt", CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo("source-data"));
    }

    @Test
    void dataLakeRenameMovesFileAndPreservesContent() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        createAndFlushDataLakeFile("source.txt", "source-data");

        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/source.txt", StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .header("If-None-Match", "*")
            .when().put("/{container}/destination.txt", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/source.txt", CONTAINER)
            .then().statusCode(404);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/destination.txt", CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo("source-data"));
    }

    @Test
    void dataLakeRenameHonorsHadoopIfNoneMatchDestinationCondition() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        for (String path : new String[] {"source.txt", "destination.txt"}) {
            createAndFlushDataLakeFile(path, path);
        }

        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/source.txt", StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .header("If-None-Match", "*")
            .when().put("/{container}/destination.txt", CONTAINER)
            .then()
            .statusCode(412)
            .contentType("application/json")
            .header("x-ms-error-code", "ConditionNotMet")
            .body("error.code", equalTo("ConditionNotMet"));

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/source.txt", CONTAINER)
            .then().statusCode(200).body(equalTo("source.txt"));
    }

    @Test
    void dataLakeRenameOverwritesDestinationWhenNoConditionIsSpecified() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        createAndFlushDataLakeFile("source.txt", "new-data");
        createAndFlushDataLakeFile("destination.txt", "old-data");

        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/source.txt", StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .when().put("/{container}/destination.txt", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/destination.txt", CONTAINER)
            .then().statusCode(200).body(equalTo("new-data"));
    }

    @Test
    void dataLakeRenameRejectsNonZeroContentLength() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/source.txt?resource=file", CONTAINER)
            .then().statusCode(201);
        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/source.txt", StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .body("unexpected-body")
            .when().put("/{container}/destination.txt", CONTAINER)
            .then()
            .statusCode(400)
            .contentType("application/json")
            .header("x-ms-error-code", "ContentLengthMustBeZero")
            .body("error.code", equalTo("ContentLengthMustBeZero"));
    }

    @Test
    void dataLakeRenameMissingSourceReturnsSourcePathNotFound() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/missing", StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .header("If-None-Match", "*")
            .when().put("/{container}/destination", CONTAINER)
            .then()
            .statusCode(404)
            .contentType("application/json")
            .header("x-ms-error-code", "SourcePathNotFound")
            .body("error.code", equalTo("SourcePathNotFound"));
    }

    @Test
    void dataLakeRenameRequiresExistingDestinationParent() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/source.txt?resource=file", CONTAINER)
            .then().statusCode(201);
        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/source.txt", StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .header("If-None-Match", "*")
            .when().put("/{container}/missing-parent/destination.txt", CONTAINER)
            .then()
            .statusCode(404)
            .contentType("application/json")
            .header("x-ms-error-code", "RenameDestinationParentPathNotFound")
            .body("error.code", equalTo("RenameDestinationParentPathNotFound"));
    }

    @Test
    void dataLakeRenameRejectsDestinationBelowSourceDirectory() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/source?resource=directory", CONTAINER)
            .then().statusCode(201);
        String encodedSource = URLEncoder.encode(
                "/" + CONTAINER + "/source", StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-rename-source", encodedSource)
            .when().put("/{container}/source/child", CONTAINER)
            .then()
            .statusCode(409)
            .contentType("application/json")
            .header("x-ms-error-code", "InvalidRenameSourcePath")
            .body("error.code", equalTo("InvalidRenameSourcePath"));
    }

    @Test
    void dataLakeRecursiveRootListingReturnsNestedFiles() {
        createContainerWithDataLakePaths();

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .contentType(containsString("json"))
            .body("paths.name", containsInAnyOrder("dir", "dir/file.txt", "dir/sub", "dir/sub/leaf.txt", "root.txt"))
            .body("paths.find { it.name == 'dir/file.txt' }.isDirectory", equalTo(false));
    }

    @Test
    void dataLakeNonRecursiveRootListingReturnsImmediateFilesAndDirectories() {
        createContainerWithDataLakePaths();

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=false", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", containsInAnyOrder("dir", "root.txt"))
            .body("paths.find { it.name == 'dir' }.isDirectory", equalTo(true))
            .body("paths.find { it.name == 'root.txt' }.isDirectory", equalTo(false));
    }

    @Test
    void dataLakeNonRecursiveDirectoryListingReturnsImmediateChildren() {
        createContainerWithDataLakePaths();

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=false&directory=dir", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", containsInAnyOrder("dir/file.txt", "dir/sub"))
            .body("paths.find { it.name == 'dir/sub' }.isDirectory", equalTo(true));
    }

    @Test
    void dataLakeRecursiveDirectoryListingReturnsDescendants() {
        createContainerWithDataLakePaths();

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&directory=dir", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", containsInAnyOrder("dir/file.txt", "dir/sub", "dir/sub/leaf.txt"));
    }

    @Test
    void creatingAPathOnAHierarchicalNamespaceAccountCreatesItsMissingParents() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String dfsHost = ACCOUNT + ".dfs.core.windows.net";
        given().header("Host", dfsHost)
            .when().put("/{container}/a/b/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        for (String parent : new String[] {"a", "a/b"}) {
            given().header("Host", dfsHost)
                .when().head("/{container}/" + parent, CONTAINER)
                .then()
                .statusCode(200)
                .header("x-ms-resource-type", "directory")
                .header("ETag", not(containsString("implicit-")));
        }

        given().header("Host", dfsHost)
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", contains("a", "a/b", "a/b/file.txt"))
            .body("paths.find { it.name == 'a/b' }.isDirectory", equalTo(true));

        given().header("Host", dfsHost)
            .when().delete("/{container}/a/b/file.txt", CONTAINER)
            .then().statusCode(202);

        given().header("Host", dfsHost)
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", contains("a", "a/b"));
    }

    @Test
    void creatingAPathKeepsAnExistingParentDirectory() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String dfsHost = ACCOUNT + ".dfs.core.windows.net";
        String etag = given().header("Host", dfsHost)
            .header("x-ms-permissions", "0700")
            .when().put("/{container}/dir?resource=directory", CONTAINER)
            .then().statusCode(201)
            .extract().header("ETag");

        given().header("Host", dfsHost)
            .when().put("/{container}/dir/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given().header("Host", dfsHost)
            .when().head("/{container}/dir", CONTAINER)
            .then()
            .statusCode(200)
            .header("ETag", etag)
            .header("x-ms-permissions", "rwx------");
    }

    @Test
    void creatingAPathOnAFlatNamespaceAccountCreatesNoParents() {
        String account = "flataccount";
        given().put("/{account}/{container}?restype=container", account, CONTAINER);
        String dfsHost = account + ".dfs.core.windows.net";
        given().header("Host", dfsHost)
            .when().put("/{container}/a/b/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        given().header("Host", dfsHost)
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", contains("a/b/file.txt"));
    }

    @Test
    void dataLakeDirectoryListingRequiresExistingDirectory() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&directory=missing", CONTAINER)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "PathNotFound");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/empty?resource=directory", CONTAINER)
            .then()
            .statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&directory=empty", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths", hasSize(0));
    }

    @Test
    void dataLakeDirectoryListingPreservesBoundarySpaces() {
        String directory = " path with spaces ";
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/{directory}?resource=directory", CONTAINER, directory)
            .then()
            .statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "filesystem")
            .queryParam("recursive", true)
            .queryParam("directory", directory)
            .when().get("/{container}", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths", hasSize(0));
    }

    @Test
    void dataLakeListPathsReturnsExactFileForHadoopListStatus() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().put("/{container}/file.csv?resource=file", CONTAINER)
            .then()
            .statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .contentType("application/octet-stream")
            .body("abcdef".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append")
            .queryParam("position", 0)
            .when().put("/{container}/file.csv", CONTAINER)
            .then()
            .statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush")
            .queryParam("position", 6)
            .queryParam("retainUncommittedData", false)
            .queryParam("close", true)
            .when().put("/{container}/file.csv", CONTAINER)
            .then()
            .statusCode(200);

        // Hadoop ABFS 3.3.4 implements FileSystem.listStatus(file) by sending
        // List Paths with directory=<file> and recursive=false. The service
        // response must represent the existing file as a singleton PathList;
        // returning PathNotFound breaks Hadoop/Spark file discovery.
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=false&directory=file.csv", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths", hasSize(1))
            .body("paths[0].name", equalTo("file.csv"))
            .body("paths[0].isDirectory", equalTo(false))
            .body("paths[0].contentLength", equalTo(6));

        // Keep recursive=true compatible as well; callers may issue the same
        // exact-path probe with recursive listing enabled.
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&directory=file.csv", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths", hasSize(1))
            .body("paths[0].name", equalTo("file.csv"))
            .body("paths[0].isDirectory", equalTo(false))
            .body("paths[0].contentLength", equalTo(6));
    }

    @Test
    void dataLakeListPathsReportsCreationTimeAsWindowsFileTime() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String dfsHost = ACCOUNT + ".dfs.core.windows.net";
        given().header("Host", dfsHost)
            .when().put("/{container}/dir?resource=directory", CONTAINER)
            .then().statusCode(201);
        given().header("Host", dfsHost)
            .when().put("/{container}/dir/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);

        Response listing = given().header("Host", dfsHost)
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.find { it.name == 'dir' }.creationTime", matchesPattern("\\d+"))
            .body("paths.find { it.name == 'dir/file.txt' }.creationTime", matchesPattern("\\d+"))
            .extract().response();

        for (String path : new String[] {"dir", "dir/file.txt"}) {
            String fileTime = listing.path("paths.find { it.name == '" + path + "' }.creationTime");
            Instant listed = fromWindowsFileTime(Long.parseLong(fileTime));
            String blobCreationTime = given()
                .when().head("/{account}/{container}/" + path, ACCOUNT, CONTAINER)
                .then().statusCode(200)
                .extract().header("x-ms-creation-time");
            assertThat(path, listed.getEpochSecond(),
                equalTo(OffsetDateTime.parse(blobCreationTime, RFC_1123_DATE_TIME).toEpochSecond()));
        }
    }

    @Test
    void dataLakeListPathsOmitsCreationTimeForImplicitDirectories() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        // A blob written through the Blob endpoint leaves its directory implicit
        given().header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .when().put("/{account}/{container}/implicit/file.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=false", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.find { it.name == 'implicit' }.isDirectory", equalTo(true))
            .body("paths.find { it.name == 'implicit' }", not(hasKey("creationTime")));
    }

    @Test
    void nonRecursiveListingDescribesAStoredDirectoryByItsOwnObject() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String dfsHost = ACCOUNT + ".dfs.core.windows.net";
        Map<String, String> etags = new HashMap<>();
        // Ten directories, so that the scan reaches some file before its directory
        for (int i = 0; i < 10; i++) {
            String directory = "dir" + i;
            etags.put(directory, given().header("Host", dfsHost)
                .header("x-ms-permissions", "0700")
                .when().put("/{container}/" + directory + "?resource=directory", CONTAINER)
                .then().statusCode(201)
                .extract().header("ETag"));
            given().header("Host", dfsHost)
                .when().put("/{container}/" + directory + "/file.txt?resource=file", CONTAINER)
                .then().statusCode(201);
        }

        Response listing = given().header("Host", dfsHost)
            .when().get("/{container}?resource=filesystem&recursive=false", CONTAINER)
            .then().statusCode(200)
            .extract().response();

        etags.forEach((directory, etag) -> {
            String entry = "paths.find { it.name == '" + directory + "' }";
            assertThat(directory, listing.path(entry + ".etag"), equalTo(etag));
            assertThat(directory, listing.path(entry + ".permissions"), equalTo("rwx------"));
            assertThat(directory, listing.path(entry + ".creationTime"), matchesPattern("\\d+"));
        });
    }

    @Test
    void nonRecursiveListingDoesNotDescribeAnImplicitDirectoryByAChildDirectory() {
        // A flat-namespace account, so that creating parent/child leaves parent implicit
        String account = "flataccount";
        given().put("/{account}/{container}?restype=container", account, CONTAINER);
        given().header("Host", account + ".dfs.core.windows.net")
            .header("x-ms-permissions", "0700")
            .when().put("/{container}/parent/child?resource=directory", CONTAINER)
            .then().statusCode(201);

        given().header("Host", account + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=false", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", contains("parent"))
            .body("paths[0].isDirectory", equalTo(true))
            .body("paths[0].etag", containsString("implicit-"))
            .body("paths[0].permissions", equalTo("rwxr-x---"))
            .body("paths[0]", not(hasKey("creationTime")));
    }

    private static Instant fromWindowsFileTime(long ticks) {
        return Instant.ofEpochSecond(ticks / 10_000_000L - 11_644_473_600L, ticks % 10_000_000L * 100);
    }

    @Test
    void dataLakeEmptyFilesystemListingReturnsEmptyPaths() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths", hasSize(0));
    }

    @Test
    void dataLakeListPathsPaginatesWithContinuation() {
        createContainerWithDataLakePaths();

        String continuation = given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&maxResults=2", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", contains("dir", "dir/file.txt"))
            .header("x-ms-continuation", not(isEmptyOrNullString()))
            .extract().header("x-ms-continuation");

        continuation = given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&maxResults=2&continuation={continuation}",
                    CONTAINER, continuation)
            .then()
            .statusCode(200)
            .body("paths.name", contains("dir/sub", "dir/sub/leaf.txt"))
            .header("x-ms-continuation", not(isEmptyOrNullString()))
            .extract().header("x-ms-continuation");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&maxResults=2&continuation={continuation}",
                    CONTAINER, continuation)
            .then()
            .statusCode(200)
            .body("paths.name", contains("root.txt"))
            .header("x-ms-continuation", nullValue());
    }

    @Test
    void dataLakeMalformedContinuationReturnsBadRequest() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&continuation=not-a-marker", CONTAINER)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidQueryParameterValue");
    }

    @Test
    void dataLakeFilesystemCrudAndProperties() {
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-properties", "environment=ZGV2")
            .queryParam("resource", "filesystem")
            .when().put("/{container}", CONTAINER)
            .then()
            .statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "filesystem")
            .when().head("/{container}", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-properties", "environment=ZGV2");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .header("x-ms-properties", "environment=cHJvZA==")
            .queryParam("resource", "filesystem")
            .when().put("/{container}", CONTAINER)
            .then()
            .statusCode(200);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "filesystem")
            .when().head("/{container}", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-properties", "environment=cHJvZA==");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "filesystem")
            .when().delete("/{container}", CONTAINER)
            .then()
            .statusCode(202);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "filesystem")
            .when().head("/{container}", CONTAINER)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "FilesystemNotFound");
    }

    @Test
    void dataLakePlainHeadOnFilesystemRootWithTrailingSlashIsInvalidUri() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().head("/{container}/", CONTAINER)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidUri");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "directory");
    }

    @Test
    void dataLakeRootAccessControlSupportsHnsDetectionAndRootStatus() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .queryParam("upn", false)
            .when().head("/{container}", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-owner", DATALAKE_ID_FOR_TESTS)
            .header("x-ms-group", DATALAKE_ID_FOR_TESTS)
            .header("x-ms-permissions", "rwxr-x---")
            .header("x-ms-acl", not(isEmptyOrNullString()))
            .header("ETag", not(isEmptyOrNullString()))
            .header("Last-Modified", not(isEmptyOrNullString()));

        // Plain HEAD is getPathStatus(includeProperties=true) and is also valid on root.
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().head("/{container}", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "directory")
            .header("Content-Length", "0")
            .header("x-ms-properties", notNullValue());
    }

    @Test
    void dataLakeAccessControlRejectsFlatNamespaceAccount() {
        String account = "flataccount";
        given().put("/{account}/{container}?restype=container", account, CONTAINER);

        given()
            .header("Host", account + ".dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .queryParam("upn", false)
            .when().head("/{container}", CONTAINER)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "HierarchicalNamespaceNotEnabled");
    }

    @Test
    void dataLakeSetAccessControlRejectsFlatNamespaceAccount() {
        String account = "flataccount";
        given().put("/{account}/{container}?restype=container", account, CONTAINER);

        given()
            .header("Host", account + ".dfs.core.windows.net")
            .header("x-ms-permissions", "0750")
            .queryParam("action", "setAccessControl")
            .when().patch("/{container}", CONTAINER)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "HierarchicalNamespaceNotEnabled");
    }

    @Test
    void dataLakeConditionalCreateSupportsHadoopDefaultOverwriteProtocol() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("If-None-Match", "*")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("If-None-Match", "*")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "PathAlreadyExists")
            .header("x-ms-existing-resource-type", "file")
            .body("error.code", equalTo("PathAlreadyExists"));

        String etag = given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/file.txt", CONTAINER)
            .then().statusCode(200)
            .extract().header("ETag");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("If-Match", etag)
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("If-Match", "\"wrong-etag\"")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "directory")
            .when().put("/{container}/dir", CONTAINER)
            .then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("If-None-Match", "*")
            .queryParam("resource", "directory")
            .when().put("/{container}/dir", CONTAINER)
            .then()
            .statusCode(409)
            .header("x-ms-existing-resource-type", "directory");
    }

    @Test
    void dataLakePathPropertiesPreserveFileBytesAndSupportXattrs() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(201);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .contentType("application/octet-stream")
            .body("abcdef".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 0)
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(202);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush").queryParam("position", 6)
            .queryParam("retainUncommittedData", false).queryParam("close", true)
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(200);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .header("x-ms-properties", "user.test=dmFsdWU=")
            .queryParam("action", "setProperties")
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(200);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().head("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-properties", "user.test=dmFsdWU=")
            .header("Content-Length", "6");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/file.txt", CONTAINER)
            .then().statusCode(200).body(equalTo("abcdef"));
    }

    @Test
    void dataLakeAccessControlPreservesFileBytes() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(201);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .contentType("application/octet-stream").body("payload".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 0)
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(202);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush").queryParam("position", 7)
            .queryParam("retainUncommittedData", false).queryParam("close", true)
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(200);

        String acl = "user::rw-,user:alice:r--,group::r--,mask::r--,other::---";
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .header("x-ms-owner", "alice")
            .header("x-ms-group", "analytics")
            .header("x-ms-acl", acl)
            .queryParam("action", "setAccessControl")
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(200);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .queryParam("upn", true)
            .when().head("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-owner", "alice")
            .header("x-ms-group", "analytics")
            .header("x-ms-acl", acl)
            .header("x-ms-permissions", "rw-r-----+");

        // Hadoop setPermission sends an octal mode using the same setAccessControl action.
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .header("x-ms-permissions", "0750")
            .queryParam("action", "setAccessControl")
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(200);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getAccessControl")
            .when().head("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-permissions", "rwxr-x---+")
            .header("x-ms-acl", allOf(
                    containsString("user:alice:r--"),
                    containsString("mask::r-x")));

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/file.txt", CONTAINER)
            .then().statusCode(200).body(equalTo("payload"));
    }

    @Test
    void dataLakeUnknownActionCannotFallThroughAndTruncateFile() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(201);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .body("abc".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 0)
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(202);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush").queryParam("position", 3)
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(200);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "futureHadoopAction")
            .when().put("/{container}/file.txt", CONTAINER)
            .then()
            .statusCode(501)
            .contentType("application/json")
            .header("x-ms-error-code", "NotImplemented");

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/file.txt", CONTAINER)
            .then().statusCode(200).body(equalTo("abc"));
    }

    @Test
    void dataLakeCheckAccessUsesHnsWireContract() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(201);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "checkAccess").queryParam("fsAction", "r--")
            .when().head("/{container}/file.txt", CONTAINER)
            .then().statusCode(200);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "checkAccess").queryParam("fsAction", "r--")
            .when().head("/{container}/missing", CONTAINER)
            .then().statusCode(404).header("x-ms-error-code", "PathNotFound");
    }

    @Test
    void dataLakeCheckAccessRejectsFlatNamespaceAccount() {
        String account = "flataccount";
        given().put("/{account}/{container}?restype=container", account, CONTAINER);

        given()
            .header("Host", account + ".dfs.core.windows.net")
            .queryParam("action", "checkAccess")
            .queryParam("fsAction", "r--")
            .when().head("/{container}", CONTAINER)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidQueryParameterValue");
    }

    @Test
    void dataLakePathLeaseSupportsHadoopPostApiAndWriteGuard() {
        String leaseId = "11111111-1111-1111-1111-111111111111";
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "file")
            .when().put("/{container}/file.txt", CONTAINER).then().statusCode(201);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-lease-action", "acquire")
            .header("x-ms-lease-duration", "-1")
            .header("x-ms-proposed-lease-id", leaseId)
            .when().post("/{container}/file.txt", CONTAINER)
            .then().statusCode(201).header("x-ms-lease-id", leaseId);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .body("abc".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 0)
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(412).header("x-ms-error-code", "LeaseIdMissing");

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .header("x-ms-lease-id", leaseId)
            .body("abc".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 0)
            .when().put("/{container}/file.txt", CONTAINER)
            .then().statusCode(202);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-lease-action", "renew").header("x-ms-lease-id", leaseId)
            .when().post("/{container}/file.txt", CONTAINER)
            .then().statusCode(200).header("x-ms-lease-id", leaseId);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-lease-action", "release").header("x-ms-lease-id", leaseId)
            .when().post("/{container}/file.txt", CONTAINER)
            .then().statusCode(200);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
            .header("x-ms-proposed-lease-id", leaseId)
            .when().post("/{container}/file.txt", CONTAINER)
            .then().statusCode(201);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-lease-action", "break").header("x-ms-lease-break-period", "0")
            .when().post("/{container}/file.txt", CONTAINER)
            .then().statusCode(202).header("x-ms-lease-time", "0");
    }

    @Test
    void dataLakeAppendBlobSupportsSequentialHadoopAppendMode() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "file").queryParam("blobType", "AppendBlob")
            .when().put("/{container}/append.log", CONTAINER).then().statusCode(201);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .body("abc".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 0)
            .when().put("/{container}/append.log", CONTAINER)
            .then().statusCode(202);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .body("def".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 3)
            .queryParam("flush", true).queryParam("close", true)
            .when().put("/{container}/append.log", CONTAINER)
            .then().statusCode(200);

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .body("again".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append").queryParam("position", 3)
            .when().put("/{container}/append.log", CONTAINER)
            .then().statusCode(400).header("x-ms-error-code", "InvalidQueryParameterValue");

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("action", "getStatus")
            .when().head("/{container}/append.log", CONTAINER)
            .then().statusCode(200).header("Content-Length", "6");

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}/append.log", CONTAINER)
            .then().statusCode(200).body(equalTo("abcdef"));
    }

    @Test
    void dataLakeListPathsAcceptsHadoopXnsStartFromContinuation() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "directory")
            .when().put("/{container}/folder", CONTAINER).then().statusCode(201);
        for (String file : new String[] {"afile", "bfile", "hfile", "ifile"}) {
            given().header("Host", ACCOUNT + ".dfs.core.windows.net")
                .queryParam("resource", "file")
                .when().put("/{container}/folder/{file}", CONTAINER, file)
                .then().statusCode(201);
        }

        // Hadoop ABFS 3.3.4 generateContinuationTokenForXns() uses
        // Base64("<crc64> 0 <startFrom>"). CRC validation is intentionally
        // unnecessary in the emulator; the service treats the token as opaque.
        String token = Base64.getEncoder().encodeToString("123456789 0 hfile".getBytes(StandardCharsets.UTF_8));

        given().header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "filesystem")
            .queryParam("recursive", false)
            .queryParam("directory", "folder")
            .queryParam("continuation", token)
            .when().get("/{container}", CONTAINER)
            .then()
            .statusCode(200)
            .body("paths.name", contains("folder/hfile", "folder/ifile"));
    }

    @Test
    void dataLakePathStatusReportsTheCreationTimeOfStoredPaths() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String dfsHost = ACCOUNT + ".dfs.core.windows.net";
        given().header("Host", dfsHost)
            .when().put("/{container}/dir?resource=directory", CONTAINER)
            .then().statusCode(201);
        given().header("Host", dfsHost)
            .when().put("/{container}/dir/file.txt?resource=file", CONTAINER)
            .then().statusCode(201);
        // A blob written through the Blob endpoint leaves its directory implicit
        given().header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .when().put("/{account}/{container}/implicit/file.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        for (String path : new String[] {"dir", "dir/file.txt"}) {
            String blobCreationTime = given()
                .when().head("/{account}/{container}/" + path, ACCOUNT, CONTAINER)
                .then().statusCode(200)
                .extract().header("x-ms-creation-time");
            given().header("Host", dfsHost)
                .when().head("/{container}/" + path, CONTAINER)
                .then()
                .statusCode(200)
                .header("x-ms-creation-time", equalTo(blobCreationTime));
        }

        given().header("Host", dfsHost)
            .when().head("/{container}/implicit", CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-resource-type", "directory")
            .header("x-ms-creation-time", nullValue());
    }

    @Test
    void dataLakeListMissingFilesystemReturnsNotFound() {
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true", CONTAINER)
            .then()
            .statusCode(404)
            .header("x-ms-error-code", "FilesystemNotFound");
    }

    @Test
    void dataLakeListPathsRequiresListPermissionForSas() {
        createContainerWithDataLakePaths();

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&{sas}",
                    CONTAINER, sas("r", "c", CONTAINER, null))
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&{sas}",
                    CONTAINER, sas("l", "c", CONTAINER, null))
            .then()
            .statusCode(200)
            .body("paths.name", containsInAnyOrder("dir", "dir/file.txt", "dir/sub", "dir/sub/leaf.txt", "root.txt"));
    }

    @Test
    void directoryScopedSasCanListDirectoryButNotSibling() {
        createContainerWithDataLakePaths();
        String directorySas = sas("l", "d", CONTAINER, "dir");

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&directory=dir&{sas}",
                    CONTAINER, directorySas)
            .then()
            .statusCode(200)
            .body("paths.name", containsInAnyOrder("dir/file.txt", "dir/sub", "dir/sub/leaf.txt"));

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .when().get("/{container}?resource=filesystem&recursive=true&{sas}",
                    CONTAINER, directorySas)
            .then()
            .statusCode(403)
            .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void setAndGetBlobMetadata() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-owner", "initial")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("x-ms-meta-owner", "updated")
            .header("x-ms-meta-purpose", "blob-parity")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);

        given()
            .when().get("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("x-ms-meta-owner", "updated")
            .header("x-ms-meta-purpose", "blob-parity")
            .header("x-ms-meta-missing", nullValue());
    }

    @Test
    void listBlobsIncludesMetadataWhenRequested() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-owner", "compat")
            .body("data")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}?restype=container&comp=list&include=metadata", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(containsString("<Metadata>"))
            .body(containsString("<owner>compat</owner>"));
    }

    @Test
    void blobConditionalGetHonorsIfMatch() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String etag = given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract().header("ETag");

        given()
            .header("If-Match", etag)
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);

        given()
            .header("If-Match", "wrong-etag")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");
    }

    @Test
    void blobConditionalDeleteHonorsIfNoneMatch() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String etag = given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(201)
            .extract().header("ETag");

        given()
            .header("If-None-Match", etag)
            .when().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(412)
            .header("x-ms-error-code", "ConditionNotMet");

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);
    }

    @Test
    void getMissingBlobReturns404() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}/missing.txt", ACCOUNT, CONTAINER)
            .then().statusCode(404);
    }

    @Test
    void deleteBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .when().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(202);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(404);
    }

    @Test
    void listBlobs() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .put("/{account}/{container}/blob1.txt", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .put("/{account}/{container}/blob2.txt", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}?restype=container&comp=list", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .body(containsString("blob1.txt"))
            .body(containsString("blob2.txt"));
    }

    @Test
    void listBlobsWithDelimiterReturnsBlobPrefixes() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("nested")
            .put("/{account}/{container}/level0/file.txt", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("top")
            .put("/{account}/{container}/other.txt", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}?restype=container&comp=list&delimiter=/", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .body(containsString("<Delimiter>/</Delimiter>"))
            .body(containsString("<BlobPrefix><Name>level0/</Name></BlobPrefix>"))
            .body(containsString("<Blob><Name>other.txt</Name>"))
            .body(not(containsString("<Blob><Name>level0/file.txt</Name>")));
    }

    @Test
    void listBlobsHonorsMaxResultsAndMarker() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        for (String name : new String[] {"a.txt", "b.txt", "c.txt"}) {
            given()
                .header("x-ms-blob-type", "BlockBlob")
                .body(name)
                .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, name);
        }

        String page1 = given()
            .when().get("/{account}/{container}?restype=container&comp=list&maxresults=2", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .extract().asString();

        assertThat(page1, containsString("<MaxResults>2</MaxResults>"));
        assertThat(page1, containsString("<Blob><Name>a.txt</Name>"));
        assertThat(page1, containsString("<Blob><Name>b.txt</Name>"));
        assertThat(page1, not(containsString("<Blob><Name>c.txt</Name>")));

        String marker = nextMarker(page1);
        assertThat(marker, not(emptyString()));

        String page2 = given()
            .queryParam("marker", marker)
            .when().get("/{account}/{container}?restype=container&comp=list&maxresults=2", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .contentType(containsString("xml"))
            .extract().asString();

        assertThat(page2, containsString("<Marker>" + marker + "</Marker>"));
        assertThat(page2, not(containsString("<Blob><Name>a.txt</Name>")));
        assertThat(page2, not(containsString("<Blob><Name>b.txt</Name>")));
        assertThat(page2, containsString("<Blob><Name>c.txt</Name>"));
        assertThat(nextMarker(page2), is(""));
    }

    @Test
    void listBlobsHonorsStartFrom() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        for (String name : new String[] {"a.txt", "b.txt", "c.txt"}) {
            given()
                .header("x-ms-blob-type", "BlockBlob")
                .body(name)
                .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, name);
        }

        given()
            .queryParam("startFrom", "b.txt")
            .when().get("/{account}/{container}?restype=container&comp=list", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(containsString("<Blob><Name>b.txt</Name>"))
            .body(containsString("<Blob><Name>c.txt</Name>"))
            .body(not(containsString("<Blob><Name>a.txt</Name>")));
    }

    @Test
    void listBlobsStartFromFiltersBlobPrefixes() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        for (String name : new String[] {"a/one", "b.txt", "c/one"}) {
            given()
                .header("x-ms-blob-type", "BlockBlob")
                .body(name)
                .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, name);
        }

        given()
            .queryParam("delimiter", "/")
            .queryParam("startFrom", "b")
            .when().get("/{account}/{container}?restype=container&comp=list", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(containsString("<Blob><Name>b.txt</Name>"))
            .body(containsString("<BlobPrefix><Name>c/</Name></BlobPrefix>"))
            .body(not(containsString("<BlobPrefix><Name>a/</Name></BlobPrefix>")));
    }

    @Test
    void rangeRequestReturnsPartialContent() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("0123456789")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("Range", "bytes=2-5")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(206)
            .body(equalTo("2345"));
    }

    @Test
    void rangeRequestOmitsStoredContentMd5() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-blob-content-md5", "eB5eJF1ptWaXm4bijSPyxw==")
            .body("0123456789")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-MD5", equalTo("eB5eJF1ptWaXm4bijSPyxw=="));

        given()
            .header("Range", "bytes=2-5")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(206)
            .header("Content-MD5", nullValue())
            .body(equalTo("2345"));
    }

    @Test
    void invalidRangeReturns416() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("short")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("Range", "bytes=9999-99999")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(416);
    }

    @Test
    void emptyBlobInvalidRangeIncludesContentRange() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("x-ms-range", "bytes=0-0")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(416)
            .header("Content-Range", "bytes */0")
            .header("x-ms-error-code", "InvalidRange");
    }

    @Test
    void emptyBlobSdkFallbackRangeReturnsEmptyBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("x-ms-range", "bytes=0--1")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Length", "0")
            .header("Content-Range", nullValue())
            .body(equalTo(""));
    }

    @Test
    void getBlobReturnsMandatoryHeaders() {
        putTestBlob(BLOB_CONTENT);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("x-ms-creation-time", not(emptyOrNullString()))
            .header("x-ms-lease-status", "unlocked")
            .header("x-ms-lease-state", "available")
            .header("x-ms-server-encrypted", "true");
    }

    @Test
    void headBlobReturnsMandatoryHeaders() {
        putTestBlob(BLOB_CONTENT);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("x-ms-creation-time", not(emptyOrNullString()))
            .header("x-ms-lease-status", "unlocked")
            .header("x-ms-lease-state", "available")
            .header("x-ms-server-encrypted", "true");
    }

    @Test
    void customerProvidedKeyIsRequiredToReadEncryptedBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobUsesCustomerSpecifiedEncryption");

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobUsesCustomerSpecifiedEncryption");

        given()
            .header("x-ms-encryption-key", Base64.getEncoder().encodeToString(new byte[32]))
            .header("x-ms-encryption-key-sha256", "Zmh6rfhivXdsj8GLjp+OIAiXFIVu4jOzkCpZHQ1fKSU=")
            .header("x-ms-encryption-algorithm", "AES256")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobCustomerSpecifiedEncryptionMismatch");

        given()
            .header("x-ms-encryption-key", Base64.getEncoder().encodeToString(new byte[32]))
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidHeaderValue");

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void customerProvidedKeyIsRequiredToCommitEncryptedBlocks() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blockId = Base64.getEncoder().encodeToString("block-1".getBytes(StandardCharsets.UTF_8));
        String blockList = "<BlockList><Latest>" + blockId + "</Latest></BlockList>";

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, BLOB, blockId)
            .then().statusCode(201);

        given()
            .body(blockList)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobUsesCustomerSpecifiedEncryption");

        given()
            .header("x-ms-encryption-key", Base64.getEncoder().encodeToString(new byte[32]))
            .header("x-ms-encryption-key-sha256", "Zmh6rfhivXdsj8GLjp+OIAiXFIVu4jOzkCpZHQ1fKSU=")
            .header("x-ms-encryption-algorithm", "AES256")
            .body(blockList)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobCustomerSpecifiedEncryptionMismatch");

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body(blockList)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void customerProvidedKeyMustMatchStagedBlocks() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String firstBlockId = Base64.getEncoder().encodeToString("block-1".getBytes(StandardCharsets.UTF_8));
        String secondBlockId = Base64.getEncoder().encodeToString("block-2".getBytes(StandardCharsets.UTF_8));
        String wrongKey = Base64.getEncoder().encodeToString(new byte[32]);
        String wrongKeySha256 = "Zmh6rfhivXdsj8GLjp+OIAiXFIVu4jOzkCpZHQ1fKSU=";

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body("block-one")
            .when().put("/{account}/{container}/keyed?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, firstBlockId)
            .then().statusCode(201);

        given()
            .header("x-ms-encryption-key", wrongKey)
            .header("x-ms-encryption-key-sha256", wrongKeySha256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body("block-two")
            .when().put("/{account}/{container}/keyed?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, secondBlockId)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobCustomerSpecifiedEncryptionMismatch");

        given()
            .body("block-two")
            .when().put("/{account}/{container}/keyed?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, secondBlockId)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobUsesCustomerSpecifiedEncryption");

        given()
            .body("block-one")
            .when().put("/{account}/{container}/keyless?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, firstBlockId)
            .then().statusCode(201);

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body("block-two")
            .when().put("/{account}/{container}/keyless?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, secondBlockId)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobDoesNotUseCustomerSpecifiedEncryption");

        given()
            .header("x-ms-encryption-key", wrongKey)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body("block-one")
            .when().put("/{account}/{container}/forged?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, firstBlockId)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidHeaderValue");
    }

    @Test
    void customerProvidedKeyCannotBeAddedToKeylessStagedBlocks() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blockId = Base64.getEncoder().encodeToString("block-1".getBytes(StandardCharsets.UTF_8));
        String blockList = "<BlockList><Latest>" + blockId + "</Latest></BlockList>";

        given()
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, BLOB, blockId)
            .then().statusCode(201);

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body(blockList)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobDoesNotUseCustomerSpecifiedEncryption");

        given()
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body(blockList)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));

        given()
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(409)
            .header("x-ms-error-code", "BlobDoesNotUseCustomerSpecifiedEncryption");
    }

    @Test
    void getContainerPropertiesReturnsLeaseHeaders() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-lease-state", "available")
            .header("x-ms-lease-status", "unlocked");

        given()
            .when().head("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-lease-state", "available")
            .header("x-ms-lease-status", "unlocked");
    }

    @Test
    void fullDownloadOmitsContentRange() {
        putTestBlob(BLOB_CONTENT);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Range", nullValue());
    }

    @Test
    void rangeRequestIncludesContentRange() {
        putTestBlob("0123456789");

        given()
            .header("Range", "bytes=2-5")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(206)
            .header("Content-Range", "bytes 2-5/10");
    }

    @Test
    void creationTimeSurvivesMetadataUpdateAndOverwrite() {
        putTestBlob(BLOB_CONTENT);
        String createdOn = given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200)
            .extract().header("x-ms-creation-time");
        assertThat(createdOn, not(emptyOrNullString()));

        given()
            .header("x-ms-meta-owner", "updated")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200)
            .header("x-ms-creation-time", equalTo(createdOn));

        putTestBlob("overwritten");

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200)
            .header("x-ms-creation-time", equalTo(createdOn));
    }

    @Test
    void committedBlockBlobReportsCreationTime() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blockId = Base64.getEncoder()
            .encodeToString("block-1".getBytes(StandardCharsets.UTF_8));

        given()
            .body("chunk")
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, BLOB, blockId)
            .then().statusCode(201);

        given()
            .body("<BlockList><Latest>" + blockId + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("x-ms-creation-time", not(emptyOrNullString()))
            .header("x-ms-server-encrypted", "true");
    }

    @Test
    void retriedPutBlockListResolvesLatestAgainstCommittedBlocks() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blob = "commit-retry.bin";
        String first = blockId("retry-1");
        String second = blockId("retry-2");
        stageBlock(blob, first, "one-");
        stageBlock(blob, second, "two");
        String body = "<BlockList><Latest>" + first + "</Latest><Latest>" + second + "</Latest></BlockList>";

        given()
            .body(body)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, blob)
            .then().statusCode(201);

        // The commit removed the staged blocks. A client that timed out and retries the same
        // commit must still succeed, because Latest falls back to the committed block list.
        given()
            .body(body)
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, blob)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, blob)
            .then().statusCode(200).body(equalTo("one-two"));
        given()
            .when().get("/{account}/{container}/{blob}?comp=blocklist&blocklisttype=uncommitted",
                    ACCOUNT, CONTAINER, blob)
            .then().statusCode(200).body(not(containsString("<Name>")));
    }

    @Test
    void putBlockListCommittedEntryReusesCommittedBlockAndLatestPrefersStaged() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blob = "commit-reuse.bin";
        String a = blockId("reuse-a");
        String b = blockId("reuse-b");
        stageBlock(blob, a, "AAA");
        stageBlock(blob, b, "BBB");
        given()
            .body("<BlockList><Latest>" + a + "</Latest><Latest>" + b + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, blob)
            .then().statusCode(201);

        // Re-stage b with new content: Committed keeps a from the committed list, Latest takes the staged b.
        stageBlock(blob, b, "bbb-new");
        given()
            .body("<BlockList><Committed>" + a + "</Committed><Latest>" + b + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, blob)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, blob)
            .then().statusCode(200).body(equalTo("AAAbbb-new"));
    }

    @Test
    void putBlockListRejectsEntriesMissingFromTheNamedList() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blob = "commit-strict.bin";
        String a = blockId("strict-a");
        stageBlock(blob, a, "x");
        given()
            .body("<BlockList><Latest>" + a + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, blob)
            .then().statusCode(201);

        // a is committed, not staged: Uncommitted does not fall back to the committed list.
        given()
            .body("<BlockList><Uncommitted>" + a + "</Uncommitted></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, blob)
            .then().statusCode(400).header("x-ms-error-code", "InvalidBlockList");

        // An ID that was never committed is not found in the committed list.
        given()
            .body("<BlockList><Committed>" + blockId("strict-z") + "</Committed></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, blob)
            .then().statusCode(400).header("x-ms-error-code", "InvalidBlockList");

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, blob)
            .then().statusCode(200).body(equalTo("x"));
    }

    @Test
    void committedBlockBlobPersistsBlobHttpHeaders() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blockId = Base64.getEncoder()
            .encodeToString("block-1".getBytes(StandardCharsets.UTF_8));

        given()
            .body("chunk")
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, BLOB, blockId)
            .then().statusCode(201);

        given()
            .header("x-ms-blob-content-type", "text/plain")
            .header("x-ms-blob-cache-control", "public, max-age=60")
            .header("x-ms-blob-content-md5", "XrY7u+Ae7tCTyyK7j1rNww==")
            .contentType("application/xml")
            .body("<BlockList><Latest>" + blockId + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("text/plain"))
            .header("Cache-Control", equalTo("public, max-age=60"))
            .header("Content-MD5", equalTo("XrY7u+Ae7tCTyyK7j1rNww=="));
    }

    @Test
    void committedBlockBlobWithoutContentTypeIsOctetStream() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blockId = Base64.getEncoder()
            .encodeToString("block-1".getBytes(StandardCharsets.UTF_8));

        given()
            .body("chunk")
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, BLOB, blockId)
            .then().statusCode(201);

        given()
            .contentType("application/xml")
            .body("<BlockList><Latest>" + blockId + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("application/octet-stream"));
    }

    // HEAD carries no body (RFC 9110 9.3.2), so an error response must not advertise a content type
    // either: the Azure SDK for C++ parses the body whenever content-type contains "xml", and an empty
    // buffer throws std::runtime_error out of the RequestFailedException constructor -> terminate().
    // Azurite gates both the content type and the body on the method for the same reason.
    @Test
    void headMissingBlobOmitsContentType() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "no-such-blob.txt")
            .then()
            .statusCode(404)
            .header("Content-Type", nullValue())
            .header("x-ms-error-code", "BlobNotFound");
    }

    @Test
    void headMissingContainerOmitsContentType() {
        given()
            .when().head("/{account}/{container}?restype=container", ACCOUNT, "no-such-container")
            .then()
            .statusCode(404)
            .header("Content-Type", nullValue())
            .header("x-ms-error-code", "ContainerNotFound");
    }

    // Counterpart guard: GET is allowed a body, so the <Error> document and its content type must stay.
    @Test
    void getMissingBlobStillReturnsErrorBody() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "no-such-blob.txt")
            .then()
            .statusCode(404)
            .contentType(containsString("xml"))
            .header("x-ms-error-code", "BlobNotFound")
            .body(containsString("<Code>BlobNotFound</Code>"));
    }

    // Get Blob Properties documents Content-Type among its 200 response headers, so a successful HEAD
    // must keep it. Guards against the fix being applied to every bodyless response.
    @Test
    void headExistingBlobKeepsContentType() {
        putTestBlob(BLOB_CONTENT);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", not(emptyOrNullString()));
    }

    @Test
    void putBlobWithEmptyContentTypeServesOctetStream() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-blob-content-type", "")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("application/octet-stream"));
    }

    @Test
    void putBlobWithUnparseableContentTypeServesOctetStream() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-blob-content-type", "not-a-media-type")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("application/octet-stream"));
    }

    @Test
    void getBlobWithEmptyContentTypeStillReturnsContent() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-blob-content-type", "")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("application/octet-stream"))
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void listBlobsWithEmptyContentTypeReportsOctetStream() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-blob-content-type", "")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}?restype=container&comp=list", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(containsString("<Content-Type>application/octet-stream</Content-Type>"));
    }

    @Test
    void committedBlockBlobWithEmptyContentTypeServesOctetStream() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blockId = Base64.getEncoder().encodeToString("block-1".getBytes(StandardCharsets.UTF_8));

        given()
            .body("chunk")
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}",
                    ACCOUNT, CONTAINER, BLOB, blockId)
            .then().statusCode(201);

        given()
            .header("x-ms-blob-content-type", "")
            .contentType("application/xml")
            .body("<BlockList><Latest>" + blockId + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("Content-Type", startsWith("application/octet-stream"));
    }

    private static void putTestBlob(String content) {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(content)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
    }

    @Test
    void malformedRangeReturns416() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("data")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("Range", "bytes=abc-def")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(416);
    }

    private static String nextMarker(String response) {
        Matcher matcher = Pattern.compile("<NextMarker>(.*?)</NextMarker>").matcher(response);
        assertThat(matcher.find(), is(true));
        return matcher.group(1);
    }

    private static void createContainerWithDataLakePaths() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        for (String path : new String[] {"root.txt", "dir/file.txt", "dir/sub/leaf.txt"}) {
            given()
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("x-ms-version", "2023-11-03")
                .when().put("/{container}/{path}?resource=file", CONTAINER, path)
                .then().statusCode(201);
        }
    }

    private String sas(String permissions, String resource, String container, String blobName) {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).withNano(0);
        OffsetDateTime expiry = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).withNano(0);
        return sas(permissions, resource, container, blobName, start, expiry);
    }

    private String sas(String permissions, String resource, String container, String blobName,
                       OffsetDateTime signedKeyStart, OffsetDateTime signedKeyExpiry) {
        return sasSignedWith(keyMaterial.signingKeyForAccount(ACCOUNT),
                permissions, resource, container, blobName, signedKeyStart, signedKeyExpiry);
    }

    private static String sasSignedWith(
            String base64Key,
            String permissions,
            String resource,
            String container,
            String blobName
    ) {
        OffsetDateTime keyStart = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).withNano(0);
        OffsetDateTime keyExpiry = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).withNano(0);
        return sasSignedWith(base64Key, permissions, resource, container, blobName, keyStart, keyExpiry);
    }

    private String snapshotSas(String permissions, String container, String blobName, String snapshot) {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).withNano(0);
        OffsetDateTime expiry = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).withNano(0);
        String version = "2024-11-04";
        String key = keyMaterial.signingKeyForAccount(ACCOUNT);
        String stringToSign = String.join("\n",
                permissions, start.toString(), expiry.toString(), canonicalName(container, blobName),
                UserDelegationKeyMaterial.SIGNED_OBJECT_ID, UserDelegationKeyMaterial.SIGNED_TENANT_ID,
                start.toString(), expiry.toString(), "b", version,
                "", "", "", "", "", version, "bs", snapshot, "", "", "", "", "", "");
        return "sv=" + version
                + "&st=" + start
                + "&se=" + expiry
                + "&skoid=" + UserDelegationKeyMaterial.SIGNED_OBJECT_ID
                + "&sktid=" + UserDelegationKeyMaterial.SIGNED_TENANT_ID
                + "&skt=" + start
                + "&ske=" + expiry
                + "&sks=b"
                + "&skv=" + version
                + "&sr=bs"
                + "&snapshot=" + snapshot
                + "&sp=" + permissions
                + "&sig=" + hmac(key, stringToSign);
    }

    private static String sasSignedWith(
            String base64Key,
            String permissions,
            String resource,
            String container,
            String blobName,
            OffsetDateTime signedKeyStart,
            OffsetDateTime signedKeyExpiry
    ) {
        // One clock read: a SAS that expires after its delegation key is refused, and a second boundary
        // between two reads would put the SAS expiry one second past a key expiry read earlier.
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).withNano(0);
        OffsetDateTime start = now.minusMinutes(5);
        OffsetDateTime expiry = now.plusHours(1).isAfter(signedKeyExpiry) ? signedKeyExpiry : now.plusHours(1);
        String st = start.toString();
        String se = expiry.toString();
        String skt = signedKeyStart.toString();
        String ske = signedKeyExpiry.toString();
        String version = "2024-11-04";
        String canonicalName = canonicalName(container, "c".equals(resource) ? null : blobName);
        String stringToSign = String.join("\n",
                permissions,
                st,
                se,
                canonicalName,
                UserDelegationKeyMaterial.SIGNED_OBJECT_ID,
                UserDelegationKeyMaterial.SIGNED_TENANT_ID,
                skt,
                ske,
                "b",
                version,
                "",
                "",
                "",
                "",
                "",
                version,
                resource,
                "",
                "",
                "",
                "",
                "",
                "",
                ""
        );
        String signature = hmac(base64Key, stringToSign);
        return "sv=" + version
                + "&st=" + st
                + "&se=" + se
                + "&skoid=" + UserDelegationKeyMaterial.SIGNED_OBJECT_ID
                + "&sktid=" + UserDelegationKeyMaterial.SIGNED_TENANT_ID
                + "&skt=" + skt
                + "&ske=" + ske
                + "&sks=b"
                + "&skv=" + version
                + "&sr=" + resource
                + "&sp=" + permissions
                + ("d".equals(resource) ? "&sdd=1" : "")
                + "&sig=" + signature;
    }

    private static String legacyPublicSigningKey(String accountName) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] key = digest.digest(
                    ("floci-az-user-delegation:" + accountName).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(key);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to derive legacy test key", e);
        }
    }

    private String legacySas(String container, String blobName) {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).withNano(0);
        OffsetDateTime expiry = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).withNano(0);
        String st = start.toString();
        String se = expiry.toString();
        String version = "2019-12-12";
        String stringToSign = String.join("\n",
                "r",
                st,
                se,
                canonicalName(container, blobName),
                UserDelegationKeyMaterial.SIGNED_OBJECT_ID,
                UserDelegationKeyMaterial.SIGNED_TENANT_ID,
                st,
                se,
                "b",
                version,
                "",
                "",
                version,
                "b",
                "",
                "",
                "",
                "",
                "",
                ""
        );
        String signature = hmac(keyMaterial.signingKeyForAccount(ACCOUNT), stringToSign);
        return "sv=" + version
                + "&st=" + st
                + "&se=" + se
                + "&skoid=" + UserDelegationKeyMaterial.SIGNED_OBJECT_ID
                + "&sktid=" + UserDelegationKeyMaterial.SIGNED_TENANT_ID
                + "&skt=" + st
                + "&ske=" + se
                + "&sks=b"
                + "&skv=" + version
                + "&sr=b"
                + "&sp=r"
                + "&sig=" + signature;
    }

    private String sasWithSignedRepeatedQueryValues(String container, String blobName) {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).withNano(0);
        OffsetDateTime expiry = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).withNano(0);
        String st = start.toString();
        String se = expiry.toString();
        String version = "2026-04-06";
        String stringToSign = String.join("\n",
                "r",
                st,
                se,
                canonicalName(container, blobName),
                UserDelegationKeyMaterial.SIGNED_OBJECT_ID,
                UserDelegationKeyMaterial.SIGNED_TENANT_ID,
                st,
                se,
                "b",
                version,
                "",
                "",
                "",
                "",
                "",
                "",
                "",
                version,
                "b",
                "",
                "",
                "",
                "\noperation=read,metadata",
                "",
                "",
                "",
                "",
                ""
        );
        String signature = hmac(keyMaterial.signingKeyForAccount(ACCOUNT), stringToSign);
        return "sv=" + version
                + "&st=" + st
                + "&se=" + se
                + "&skoid=" + UserDelegationKeyMaterial.SIGNED_OBJECT_ID
                + "&sktid=" + UserDelegationKeyMaterial.SIGNED_TENANT_ID
                + "&skt=" + st
                + "&ske=" + se
                + "&sks=b"
                + "&skv=" + version
                + "&sr=b"
                + "&sp=r"
                + "&srq=operation"
                + "&sig=" + signature;
    }

    private void createAndFlushDataLakeFile(String path, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .queryParam("resource", "file")
            .when().put("/{container}/{path}", CONTAINER, path)
            .then().statusCode(201);

        if (bytes.length > 0) {
            given()
                .header("Host", ACCOUNT + ".dfs.core.windows.net")
                .header("X-Http-Method-Override", "PATCH")
                .contentType("application/octet-stream")
                .body(bytes)
                .queryParam("action", "append")
                .queryParam("position", 0)
                .when().put("/{container}/{path}", CONTAINER, path)
                .then().statusCode(202);
        }

        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush")
            .queryParam("position", bytes.length)
            .queryParam("retainUncommittedData", false)
            .queryParam("close", true)
            .when().put("/{container}/{path}", CONTAINER, path)
            .then().statusCode(200);
    }

    // ── Copy Blob tests ──────────────────────────────────────────────────

    @Test
    void copyBlobWithinSameContainer() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        // Copy Blob (async style — no x-ms-requires-sync)
        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .when()
            .put("/{account}/{container}/copied-blob.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202)
            .header("x-ms-copy-status", "success")
            .header("x-ms-copy-id", notNullValue())
            .header("ETag", notNullValue());

        // Verify the copied blob is readable and has the same content
        given()
            .when().get("/{account}/{container}/copied-blob.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void copyBlobFromUrlSyncAnswers202() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        // Copy Blob From URL (sync — x-ms-requires-sync: true)
        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .header("x-ms-requires-sync", "true")
            .when()
            .put("/{account}/{container}/sync-copied.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202)
            .header("x-ms-copy-status", "success")
            .header("x-ms-copy-id", notNullValue());

        given()
            .when().get("/{account}/{container}/sync-copied.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void copyBlobAcrossContainers() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given().put("/{account}/dest-container?restype=container", ACCOUNT);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .when()
            .put("/{account}/dest-container/cross-copy.txt", ACCOUNT)
            .then()
            .statusCode(202)
            .header("x-ms-copy-status", "success");

        given()
            .when().get("/{account}/dest-container/cross-copy.txt", ACCOUNT)
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void copyBlobCopiesMetadata() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-author", "alice")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        // Copy without specifying metadata — should inherit from source
        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .when()
            .put("/{account}/{container}/meta-copy.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202);

        given()
            .when().get("/{account}/{container}/meta-copy.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-meta-author", "alice");
    }

    @Test
    void copyBlobReplacesMetadataWhenProvided() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-author", "alice")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        // Copy with new metadata — should NOT inherit source metadata
        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .header("x-ms-meta-reviewer", "bob")
            .when()
            .put("/{account}/{container}/replaced-meta.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202);

        given()
            .when().get("/{account}/{container}/replaced-meta.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .header("x-ms-meta-reviewer", "bob")
            .header("x-ms-meta-author", nullValue());
    }

    @Test
    void copyBlobSourceNotFoundReturns404() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/nonexistent.txt")
            .when()
            .put("/{account}/{container}/will-fail.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(404);
    }

    @Test
    void copyBlobDestContainerNotFoundReturns404() {
        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .when()
            .put("/{account}/no-such-container/will-fail.txt", ACCOUNT)
            .then()
            .statusCode(404);
    }

    @Test
    void copyBlobInvalidSourceReturns400() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-copy-source", "http://localhost:8081/" + ACCOUNT)
            .when()
            .put("/{account}/{container}/will-fail.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(400);
    }

    @Test
    void copyBlobOverwritesExistingBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body("original")
            .put("/{account}/{container}/target.txt", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body("new-source-data")
            .put("/{account}/{container}/source.txt", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-copy-source",
                    "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/source.txt")
            .when()
            .put("/{account}/{container}/target.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202);

        given()
            .when().get("/{account}/{container}/target.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo("new-source-data"));
    }

    @Test
    void copyBlobWithRelativeSourcePath() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        // Use a path-only source (no scheme/authority)
        given()
            .header("x-ms-copy-source",
                    "/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .when()
            .put("/{account}/{container}/path-copy.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(202)
            .header("x-ms-copy-status", "success");

        given()
            .when().get("/{account}/{container}/path-copy.txt", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(equalTo(BLOB_CONTENT));
    }

    @Test
    void copyBlobFromAHostStyleSourceUrl() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("x-ms-copy-source", "http://" + ACCOUNT + ".blob.localhost:4577/" + CONTAINER + "/" + BLOB)
            .when().put("/{account}/{container}/host-style-copy.txt", ACCOUNT, CONTAINER)
            .then().statusCode(202);

        given()
            .when().get("/{account}/{container}/host-style-copy.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void copyBlobFromASnapshotCopiesTheSnapshotNotTheLiveBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body("as snapshotted")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        String snapshot = given()
            .when().put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body("changed since")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);

        given()
            .header("x-ms-copy-source", "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB
                + "?snapshot=" + snapshot)
            .when().put("/{account}/{container}/from-snapshot.txt", ACCOUNT, CONTAINER)
            .then().statusCode(202);

        given()
            .when().get("/{account}/{container}/from-snapshot.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo("as snapshotted"));
    }

    @Test
    void copyBlobKeepsALiteralPlusInTheSourceName() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "report+2024.txt");

        given()
            .header("x-ms-copy-source", "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/report+2024.txt")
            .when().put("/{account}/{container}/plus-copy.txt", ACCOUNT, CONTAINER)
            .then().statusCode(202);

        given()
            .when().get("/{account}/{container}/plus-copy.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void copyBlobWithAMalformedSourceIsInvalidHeaderValue() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .header("x-ms-copy-source", "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/bad%ZZ.txt")
            .when().put("/{account}/{container}/never.txt", ACCOUNT, CONTAINER)
            .then().statusCode(400)
            .header("x-ms-error-code", "InvalidHeaderValue");
    }

    @Test
    void copyBlobOntoABlobOfAnotherTypeIsInvalidBlobType() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        given()
            .header("x-ms-blob-type", "AppendBlob")
            .put("/{account}/{container}/append.log", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given()
            .header("x-ms-copy-source", "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .when().put("/{account}/{container}/append.log", ACCOUNT, CONTAINER)
            .then().statusCode(409)
            .header("x-ms-error-code", "InvalidBlobType");

        given()
            .when().head("/{account}/{container}/append.log", ACCOUNT, CONTAINER)
            .then().statusCode(200).header("x-ms-blob-type", "AppendBlob");
    }

    @Test
    void copyBlobDropsAppendsStagedAgainstTheBlobItReplaces() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body("fresh copy")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("x-ms-version", "2023-11-03")
            .when().put("/{container}/staged.txt?resource=file", CONTAINER)
            .then().statusCode(201);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .contentType("application/octet-stream")
            .body("stale".getBytes(StandardCharsets.UTF_8))
            .queryParam("action", "append")
            .queryParam("position", 0)
            .when().put("/{container}/staged.txt", CONTAINER)
            .then().statusCode(202);

        given()
            .header("x-ms-copy-source", "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB)
            .when().put("/{account}/{container}/staged.txt", ACCOUNT, CONTAINER)
            .then().statusCode(202);
        given()
            .header("Host", ACCOUNT + ".dfs.core.windows.net")
            .header("X-Http-Method-Override", "PATCH")
            .queryParam("action", "flush")
            .queryParam("position", 10)
            .when().put("/{container}/staged.txt", CONTAINER);

        given()
            .when().get("/{account}/{container}/staged.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo("fresh copy"));
    }

    @Test
    void copyBlobChecksTheSasASourceCarries() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        String source = "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB + "?";
        String readSas = urlEncoded(sas("r", "b", CONTAINER, BLOB));

        given()
            .header("x-ms-copy-source", source + readSas)
            .when().put("/{account}/{container}/sas-copy.txt", ACCOUNT, CONTAINER)
            .then().statusCode(202);
        given()
            .header("x-ms-copy-source", source + urlEncoded(sas("w", "b", CONTAINER, BLOB)))
            .when().put("/{account}/{container}/no-read.txt", ACCOUNT, CONTAINER)
            .then().statusCode(403)
            .header("x-ms-error-code", "CannotVerifyCopySource");
        given()
            .header("x-ms-copy-source", source + readSas.replaceAll("sig=[^&]+", "sig=AAAA"))
            .when().put("/{account}/{container}/bad-sig.txt", ACCOUNT, CONTAINER)
            .then().statusCode(403)
            .header("x-ms-error-code", "CannotVerifyCopySource");
    }

    @Test
    void copyBlobToANewBlobNeedsOnlyCreatePermission() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        String source = "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB;

        given()
            .header("x-ms-copy-source", source)
            .when().put("/{account}/{container}/create-only.txt?{sas}", ACCOUNT, CONTAINER,
                sas("c", "b", CONTAINER, "create-only.txt"))
            .then().statusCode(202);
        given()
            .header("x-ms-copy-source", source)
            .when().put("/{account}/{container}/create-only.txt?{sas}", ACCOUNT, CONTAINER,
                sas("c", "b", CONTAINER, "create-only.txt"))
            .then().statusCode(403)
            .header("x-ms-error-code", "AuthorizationPermissionMismatch");
    }

    @Test
    void copyBlobTakesTheRequestsTagsNotTheSources() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-tags", "origin=source")
            .contentType("text/plain")
            .body(BLOB_CONTENT)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB);
        String source = "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/" + BLOB;

        given().header("x-ms-copy-source", source)
            .when().put("/{account}/{container}/untagged.txt", ACCOUNT, CONTAINER).then().statusCode(202);
        given().header("x-ms-copy-source", source).header("x-ms-tags", "origin=request")
            .when().put("/{account}/{container}/tagged.txt", ACCOUNT, CONTAINER).then().statusCode(202);
        given().header("x-ms-copy-source", source).header("x-ms-requires-sync", "true")
            .header("x-ms-copy-source-tag-option", "COPY")
            .when().put("/{account}/{container}/kept.txt", ACCOUNT, CONTAINER).then().statusCode(202);

        given().when().head("/{account}/{container}/untagged.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).header("x-ms-tag-count", nullValue());
        given().when().get("/{account}/{container}/tagged.txt?comp=tags", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(containsString("<Value>request</Value>"));
        given().when().get("/{account}/{container}/kept.txt?comp=tags", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(containsString("<Value>source</Value>"));
    }

    // ── Put Blob From URL and Put Block From URL ─────────────────────────────

    private static final String SOURCE_URL = "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/source.txt";

    /** Creates the container and {@code source.txt} holding {@code content}; returns the source's ETag. */
    private String createCopySource(String content) {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        return given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-blob-cache-control", "no-cache")
            .header("x-ms-meta-color", "red")
            .header("x-ms-tags", "origin=source")
            .contentType("text/plain")
            .body(content)
            .when().put("/{account}/{container}/source.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201)
            .extract().header("ETag");
    }

    private static String blockId(String name) {
        return Base64.getEncoder().encodeToString(name.getBytes(StandardCharsets.UTF_8));
    }

    private static void stageBlock(String blob, String id, String content) {
        given()
            .body(content)
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}", ACCOUNT, CONTAINER, blob, id)
            .then().statusCode(201);
    }

    private static String md5Of(String content) throws Exception {
        return Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("MD5").digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256Base64(byte[] bytes) throws Exception {
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void putBlockFromUrlStagesTheSourceRangeItNames() throws Exception {
        createCopySource("0123456789");

        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-range", "bytes=0-3")
            .when().put("/{account}/{container}/joined.txt?comp=block&blockid={id}", ACCOUNT, CONTAINER,
                blockId("head"))
            .then().statusCode(201)
            .header("Content-MD5", md5Of("0123"));
        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-range", "bytes=4-")
            .when().put("/{account}/{container}/joined.txt?comp=block&blockid={id}", ACCOUNT, CONTAINER,
                blockId("tail"))
            .then().statusCode(201);
        given()
            .body("<BlockList><Latest>" + blockId("tail") + "</Latest><Latest>" + blockId("head")
                + "</Latest></BlockList>")
            .when().put("/{account}/{container}/joined.txt?comp=blocklist", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given().when().get("/{account}/{container}/joined.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo("4567890123"));
    }

    @Test
    void putBlockFromUrlWithoutARangeStagesTheWholeSource() {
        createCopySource(BLOB_CONTENT);

        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .when().put("/{account}/{container}/whole.txt?comp=block&blockid={id}", ACCOUNT, CONTAINER,
                blockId("only"))
            .then().statusCode(201);
        given()
            .body("<BlockList><Latest>" + blockId("only") + "</Latest></BlockList>")
            .when().put("/{account}/{container}/whole.txt?comp=blocklist", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given().when().get("/{account}/{container}/whole.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void putBlockFromUrlRejectsARangeThatIsMalformedReversedOrPastTheEnd() {
        createCopySource("0123456789");
        String path = "/{account}/{container}/ranged.txt?comp=block&blockid={id}";

        for (String range : new String[] {"5-", "bytes=5-2", "bytes=-3"}) {
            given()
                .header("x-ms-copy-source", SOURCE_URL)
                .header("x-ms-source-range", range)
                .when().put(path, ACCOUNT, CONTAINER, blockId("r"))
                .then().statusCode(400)
                .header("x-ms-error-code", "InvalidHeaderValue");
        }
        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-range", "bytes=10-20")
            .when().put(path, ACCOUNT, CONTAINER, blockId("r"))
            .then().statusCode(416)
            .header("x-ms-error-code", "CannotVerifyCopySource");
    }

    @Test
    void putBlockFromUrlChecksTheSourceContentMd5() throws Exception {
        createCopySource(BLOB_CONTENT);
        String path = "/{account}/{container}/checked.txt?comp=block&blockid={id}";

        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-content-md5", md5Of("something else"))
            .when().put(path, ACCOUNT, CONTAINER, blockId("m"))
            .then().statusCode(400)
            .header("x-ms-error-code", "Md5Mismatch");
        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-content-md5", md5Of(BLOB_CONTENT))
            .when().put(path, ACCOUNT, CONTAINER, blockId("m"))
            .then().statusCode(201);
    }

    @Test
    void fromUrlOperationsTakeNoBodyOfTheirOwn() {
        createCopySource(BLOB_CONTENT);

        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .body("unexpected")
            .when().put("/{account}/{container}/bodied.txt?comp=block&blockid={id}", ACCOUNT, CONTAINER,
                blockId("b"))
            .then().statusCode(400)
            .header("x-ms-error-code", "InvalidHeaderValue");
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .body("unexpected")
            .when().put("/{account}/{container}/bodied.txt", ACCOUNT, CONTAINER)
            .then().statusCode(400)
            .header("x-ms-error-code", "InvalidHeaderValue");
    }

    @Test
    void aFromUrlSourceThatDoesNotExistCannotBeVerified() {
        createCopySource(BLOB_CONTENT);
        String missing = "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/missing.txt";

        given()
            .header("x-ms-copy-source", missing)
            .when().put("/{account}/{container}/target.txt?comp=block&blockid={id}", ACCOUNT, CONTAINER,
                blockId("x"))
            .then().statusCode(404)
            .header("x-ms-error-code", "CannotVerifyCopySource");
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", missing)
            .when().put("/{account}/{container}/target.txt", ACCOUNT, CONTAINER)
            .then().statusCode(404)
            .header("x-ms-error-code", "CannotVerifyCopySource");
    }

    @Test
    void aFailedSourceConditionStopsEveryCopy() {
        String sourceEtag = createCopySource(BLOB_CONTENT);

        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-if-match", "\"0x8D0000000000000\"")
            .when().put("/{account}/{container}/block-target.txt?comp=block&blockid={id}", ACCOUNT, CONTAINER,
                blockId("c"))
            .then().statusCode(412)
            .header("x-ms-error-code", "SourceConditionNotMet");
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-if-none-match", sourceEtag)
            .when().put("/{account}/{container}/blob-target.txt", ACCOUNT, CONTAINER)
            .then().statusCode(412)
            .header("x-ms-error-code", "SourceConditionNotMet");
        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-if-unmodified-since", "Mon, 01 Jan 2001 00:00:00 GMT")
            .when().put("/{account}/{container}/copy-target.txt", ACCOUNT, CONTAINER)
            .then().statusCode(412)
            .header("x-ms-error-code", "SourceConditionNotMet");
        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-if-match", sourceEtag)
            .header("x-ms-source-if-modified-since", "Mon, 01 Jan 2001 00:00:00 GMT")
            .when().put("/{account}/{container}/copy-target.txt", ACCOUNT, CONTAINER)
            .then().statusCode(202);

        given().when().get("/{account}/{container}/blob-target.txt", ACCOUNT, CONTAINER).then().statusCode(404);
        given().when().get("/{account}/{container}/copy-target.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void putBlobFromUrlCopiesTheSourceContentPropertiesMetadataAndNotItsTags() throws Exception {
        createCopySource(BLOB_CONTENT);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .when().put("/{account}/{container}/copied.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201)
            .header("ETag", notNullValue())
            .header("Last-Modified", notNullValue())
            .header("Content-MD5", md5Of(BLOB_CONTENT));

        given().when().get("/{account}/{container}/copied.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .body(equalTo(BLOB_CONTENT))
            .header("Content-Type", startsWith("text/plain"))
            .header("Cache-Control", "no-cache")
            .header("Content-MD5", md5Of(BLOB_CONTENT))
            .header("x-ms-meta-color", "red")
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-tag-count", nullValue());
    }

    @Test
    void putBlobFromUrlRequestPropertiesAndMetadataReplaceTheSources() {
        createCopySource(BLOB_CONTENT);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-copy-source-blob-properties", "false")
            .header("x-ms-blob-content-language", "fr")
            .header("x-ms-meta-size", "large")
            .when().put("/{account}/{container}/own.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-blob-content-type", "application/json")
            .when().put("/{account}/{container}/retyped.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given().when().get("/{account}/{container}/own.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .header("Cache-Control", nullValue())
            .header("Content-Language", "fr")
            .header("x-ms-meta-size", "large")
            .header("x-ms-meta-color", nullValue());
        given().when().get("/{account}/{container}/retyped.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .header("Content-Type", startsWith("application/json"))
            .header("Cache-Control", "no-cache");
    }

    @Test
    void putBlobFromUrlTakesTheSourceTagsOnlyWhenAskedAndNeverAlongsideItsOwn() {
        createCopySource(BLOB_CONTENT);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-copy-source-tag-option", "COPY")
            .when().put("/{account}/{container}/kept-tags.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-tags", "origin=request")
            .when().put("/{account}/{container}/own-tags.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-copy-source-tag-option", "COPY")
            .header("x-ms-tags", "origin=request")
            .when().put("/{account}/{container}/both-tags.txt", ACCOUNT, CONTAINER)
            .then().statusCode(400)
            .header("x-ms-error-code", "BothUserTagsAndSourceTagsCopyPresentException");

        given().when().get("/{account}/{container}/kept-tags.txt?comp=tags", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(containsString("<Value>source</Value>"));
        given().when().get("/{account}/{container}/own-tags.txt?comp=tags", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(containsString("<Value>request</Value>"));
    }

    @Test
    void aSourceWrittenWithACustomerProvidedKeyIsCopiedOnlyWithThatKey() throws Exception {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-encryption-algorithm", "AES256")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/source.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);
        String otherKey = Base64.getEncoder().encodeToString(new byte[32]);

        // Without the source's key, or with another one, neither copy reads the protected bytes.
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .when().put("/{account}/{container}/unkeyed.txt", ACCOUNT, CONTAINER)
            .then().statusCode(409)
            .header("x-ms-error-code", "CannotVerifyCopySource");
        given()
            .header("x-ms-copy-source", SOURCE_URL)
            .when().put("/{account}/{container}/unkeyed.txt?comp=block&blockid={id}", ACCOUNT, CONTAINER,
                blockId("k"))
            .then().statusCode(409)
            .header("x-ms-error-code", "CannotVerifyCopySource");
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-encryption-key", otherKey)
            .header("x-ms-source-encryption-key-sha256", sha256Base64(new byte[32]))
            .header("x-ms-source-encryption-algorithm", "AES256")
            .when().put("/{account}/{container}/unkeyed.txt", ACCOUNT, CONTAINER)
            .then().statusCode(409)
            .header("x-ms-error-code", "CannotVerifyCopySource");
        given().when().get("/{account}/{container}/unkeyed.txt", ACCOUNT, CONTAINER).then().statusCode(404);

        // With it, the copy reads the source; the destination is written as the request asks, here without a key.
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("x-ms-source-encryption-key", CUSTOMER_PROVIDED_KEY)
            .header("x-ms-source-encryption-key-sha256", CUSTOMER_PROVIDED_KEY_SHA256)
            .header("x-ms-source-encryption-algorithm", "AES256")
            .when().put("/{account}/{container}/keyed.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);
        given().when().get("/{account}/{container}/keyed.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
    }

    @Test
    void putBlobFromUrlKeepsPutBlobsDestinationRules() {
        createCopySource(BLOB_CONTENT);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("existing")
            .when().put("/{account}/{container}/taken.txt", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", SOURCE_URL)
            .header("If-None-Match", "*")
            .when().put("/{account}/{container}/taken.txt", ACCOUNT, CONTAINER)
            .then().statusCode(409)
            .header("x-ms-error-code", "BlobAlreadyExists");
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-copy-source", "http://localhost:8081/" + ACCOUNT + "/" + CONTAINER + "/source.txt?"
                + urlEncoded(sas("w", "b", CONTAINER, "source.txt")))
            .when().put("/{account}/{container}/taken.txt", ACCOUNT, CONTAINER)
            .then().statusCode(403)
            .header("x-ms-error-code", "CannotVerifyCopySource");

        given().when().get("/{account}/{container}/taken.txt", ACCOUNT, CONTAINER)
            .then().statusCode(200).body(equalTo("existing"));
    }

    /**
     * {@code sas} with each value percent-encoded, as a client builds a source URL: the signature is base64, and an
     * unencoded {@code +} in it would be read back as a space.
     */
    private static String urlEncoded(String sas) {
        return Arrays.stream(sas.split("&"))
            .map(pair -> {
                int eq = pair.indexOf('=');
                return pair.substring(0, eq + 1) + URLEncoder.encode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            })
            .collect(Collectors.joining("&"));
    }

    // ── Blob index tags ──────────────────────────────────────────────────────

    private static final String TAGS_BODY = "<?xml version=\"1.0\" encoding=\"utf-8\"?><Tags><TagSet>"
            + "<Tag><Key>env</Key><Value>prod</Value></Tag>"
            + "<Tag><Key>team</Key><Value>data eng</Value></Tag>"
            + "</TagSet></Tags>";

    private void createContainerAndBlob(String container, String blob) {
        given().put("/{account}/{container}?restype=container", ACCOUNT, container);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, container, blob)
            .then().statusCode(201);
    }

    private void putTaggedBlob(String container, String blob, String tagsHeader) {
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-tags", tagsHeader)
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, container, blob)
            .then().statusCode(201);
    }

    private static String tagSet(int count) {
        StringBuilder body = new StringBuilder("<Tags><TagSet>");
        for (int i = 0; i < count; i++) {
            body.append("<Tag><Key>k").append(i).append("</Key><Value>v</Value></Tag>");
        }
        return body.append("</TagSet></Tags>").toString();
    }

    @Test
    void setThenGetBlobTagsRoundTripsWithoutChangingTheEtag() {
        createContainerAndBlob(CONTAINER, BLOB);
        String etag = given().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).extract().header("ETag");

        given()
            .contentType("application/xml")
            .body(TAGS_BODY)
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(204);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("Tags.TagSet.Tag.size()", equalTo(2))
            .body("Tags.TagSet.Tag[0].Key", equalTo("env"))
            .body("Tags.TagSet.Tag[0].Value", equalTo("prod"))
            .body("Tags.TagSet.Tag[1].Key", equalTo("team"))
            .body("Tags.TagSet.Tag[1].Value", equalTo("data eng"));

        given().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .header("ETag", equalTo(etag))
            .header("x-ms-tag-count", equalTo("2"));
    }

    @Test
    void getBlobTagsOfAnUntaggedBlobIsAnEmptyTagSet() {
        createContainerAndBlob(CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body(containsString("<Tags><TagSet></TagSet></Tags>"))
            .body(not(containsString(BLOB_CONTENT)));

        given().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).header("x-ms-tag-count", nullValue());
    }

    @Test
    void setBlobTagsWithAnEmptyTagSetRemovesTheTags() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, BLOB, "env=prod");

        given()
            .body("<Tags><TagSet/></Tags>")
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body(containsString("<TagSet></TagSet>"));
    }

    @Test
    void setBlobTagsWithoutATagsDocumentIsRejectedAndKeepsTheTags() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, BLOB, "env=prod");

        given()
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", "InvalidXmlDocument");
        for (String body : new String[] {"<Foo/>", "<Tags/>", "<Foo><TagSet/></Foo>",
                "<TagSet><Tag><Key>k</Key><Value>v</Value></Tag></TagSet>"}) {
            given()
                .body(body)
                .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
                .then().statusCode(400).header("x-ms-error-code", "InvalidXmlDocument");
        }

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body("Tags.TagSet.Tag.size()", equalTo(1))
            .body("Tags.TagSet.Tag[0].Key", equalTo("env"))
            .body("Tags.TagSet.Tag[0].Value", equalTo("prod"));
    }

    @Test
    void blobTagsCanBeSetAndReadOnASnapshotWithoutTouchingTheBaseBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, BLOB, "env=prod");
        String snapshot = given()
            .put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201).extract().header("x-ms-snapshot");

        given()
            .body("<Tags><TagSet><Tag><Key>state</Key><Value>archived</Value></Tag></TagSet></Tags>")
            .when().put("/{account}/{container}/{blob}?comp=tags&snapshot={snapshot}",
                    ACCOUNT, CONTAINER, BLOB, snapshot)
            .then().statusCode(204);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags&snapshot={snapshot}",
                    ACCOUNT, CONTAINER, BLOB, snapshot)
            .then()
            .statusCode(200)
            .body("Tags.TagSet.Tag.size()", equalTo(1))
            .body("Tags.TagSet.Tag[0].Key", equalTo("state"))
            .body("Tags.TagSet.Tag[0].Value", equalTo("archived"));
        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body("Tags.TagSet.Tag.size()", equalTo(1))
            .body("Tags.TagSet.Tag[0].Key", equalTo("env"));

        given()
            .when().post("/{account}/{container}/{blob}?comp=tags&snapshot={snapshot}",
                    ACCOUNT, CONTAINER, BLOB, snapshot)
            .then().statusCode(501);
    }

    @Test
    void blobTagsOnAMissingBlobAreBlobNotFound() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, "missing")
            .then().statusCode(404).header("x-ms-error-code", "BlobNotFound");
        given()
            .body(TAGS_BODY)
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, "missing")
            .then().statusCode(404).header("x-ms-error-code", "BlobNotFound");
    }

    @Test
    void putBlobStoresTheTagsHeaderAndAnOverwriteReplacesThem() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, BLOB, "env=prod&team=data+eng&path=a%2Fb");

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then()
            .statusCode(200)
            .body("Tags.TagSet.Tag.find { it.Key == 'team' }.Value", equalTo("data eng"))
            .body("Tags.TagSet.Tag.find { it.Key == 'path' }.Value", equalTo("a/b"));

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .body("replacement")
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body(containsString("<TagSet></TagSet>"));
    }

    @Test
    void putBlockListStoresTheTagsHeader() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        String blockId = Base64.getEncoder().encodeToString("block-0".getBytes(StandardCharsets.UTF_8));
        given()
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}?comp=block&blockid={id}", ACCOUNT, CONTAINER, BLOB, blockId)
            .then().statusCode(201);

        given()
            .header("x-ms-tags", "stage=committed")
            .body("<BlockList><Latest>" + blockId + "</Latest></BlockList>")
            .when().put("/{account}/{container}/{blob}?comp=blocklist", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body("Tags.TagSet.Tag.Value", equalTo("committed"));
    }

    @Test
    void setBlobMetadataKeepsTheTags() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, BLOB, "env=prod");

        given()
            .header("x-ms-meta-owner", "me")
            .when().put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body("Tags.TagSet.Tag.Value", equalTo("prod"));
    }

    @Test
    void invalidTagSetsAreRejectedWithTheStorageErrorCodes() {
        createContainerAndBlob(CONTAINER, BLOB);
        String longValue = "v".repeat(257);

        given().body(tagSet(11))
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", "TagsTooLarge");
        given().body("<Tags><TagSet><Tag><Key>k</Key><Value>" + longValue + "</Value></Tag></TagSet></Tags>")
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", "TagsTooLarge");
        given().body("<Tags><TagSet><Tag><Key></Key><Value>v</Value></Tag></TagSet></Tags>")
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", "EmptyTagName");
        given().body("<Tags><TagSet><Tag><Key>k!</Key><Value>v</Value></Tag></TagSet></Tags>")
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", "InvalidTag");
        given().body("<Tags><TagSet>")
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", "InvalidXmlDocument");

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-tags", "bad*key=v")
            .body(BLOB_CONTENT)
            .when().put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "rejected.txt")
            .then().statusCode(400).header("x-ms-error-code", "InvalidTag");
        given().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, "rejected.txt")
            .then().statusCode(404);
    }

    @Test
    void ifTagsConditionGuardsBlobOperations() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, BLOB, "env=prod");

        given().header("x-ms-if-tags", "env='prod'")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body(equalTo(BLOB_CONTENT));
        given().header("x-ms-if-tags", "env='dev' or env='prod'")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);
        given().header("x-ms-if-tags", "env<>'prod'")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412).header("x-ms-error-code", "ConditionNotMet");
        given().header("x-ms-if-tags", "env='prod")
            .when().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(400).header("x-ms-error-code", "InvalidHeaderValue")
            .body(containsString("<HeaderName>x-ms-if-tags</HeaderName>"));

        given().header("x-ms-if-tags", "env='dev'")
            .body(TAGS_BODY)
            .when().put("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412).header("x-ms-error-code", "ConditionNotMet");
        given().header("x-ms-blob-if-match", "\"not-the-etag\"")
            .when().get("/{account}/{container}/{blob}?comp=tags", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412).header("x-ms-error-code", "ConditionNotMet");
    }

    @Test
    void findBlobsByTagsInAContainerReturnsTheMatchedTags() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, "a.txt", "env=prod&team=data");
        putTaggedBlob(CONTAINER, "b.txt", "env=dev&team=data");
        putTaggedBlob(CONTAINER, "c.txt", "team=web");

        given()
            .queryParam("where", "env='prod' AND team='data'")
            .when().get("/{account}/{container}?restype=container&comp=blobs", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("EnumerationResults.@ServiceEndpoint", endsWith("/" + ACCOUNT))
            .body("EnumerationResults.Where", equalTo("env='prod' AND team='data'"))
            .body("EnumerationResults.Blobs.Blob.size()", equalTo(1))
            .body("EnumerationResults.Blobs.Blob.Name", equalTo("a.txt"))
            .body("EnumerationResults.Blobs.Blob.ContainerName", equalTo(CONTAINER))
            .body("EnumerationResults.Blobs.Blob.Tags.TagSet.Tag.size()", equalTo(2));

        given()
            .queryParam("where", "\"team\" = 'data' and env >= 'd' and env < 'e'")
            .when().get("/{account}/{container}?restype=container&comp=blobs", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Blobs.Blob.Name", equalTo("b.txt"));
    }

    @Test
    void findBlobsByTagsAcrossTheAccountHonoursContainerScopeAndPaging() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, "tags-one");
        given().put("/{account}/{container}?restype=container", ACCOUNT, "tags-two");
        putTaggedBlob("tags-one", "x.txt", "kind=report");
        putTaggedBlob("tags-one", "y.txt", "kind=report");
        putTaggedBlob("tags-two", "x.txt", "kind=report");

        given()
            .queryParam("where", "kind='report'")
            .when().get("/{account}?comp=blobs", ACCOUNT)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Blobs.Blob.size()", equalTo(3));

        given()
            .queryParam("where", "@container='tags-two' AND kind='report'")
            .when().get("/{account}?comp=blobs", ACCOUNT)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Blobs.Blob.ContainerName", equalTo("tags-two"))
            .body("EnumerationResults.Blobs.Blob.Tags.TagSet.Tag.Key", equalTo("kind"));

        String nextMarker = given()
            .queryParam("where", "kind='report'")
            .queryParam("maxresults", 2)
            .when().get("/{account}?comp=blobs", ACCOUNT)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Blobs.Blob.size()", equalTo(2))
            .body("EnumerationResults.Blobs.Blob[0].ContainerName", equalTo("tags-one"))
            .body("EnumerationResults.Blobs.Blob[1].Name", equalTo("y.txt"))
            .extract().path("EnumerationResults.NextMarker");
        assertThat(nextMarker, not(emptyOrNullString()));

        given()
            .queryParam("where", "kind='report'")
            .queryParam("maxresults", 2)
            .queryParam("marker", nextMarker)
            .when().get("/{account}?comp=blobs", ACCOUNT)
            .then()
            .statusCode(200)
            .body("EnumerationResults.Blobs.Blob.size()", equalTo(1))
            .body("EnumerationResults.Blobs.Blob.ContainerName", equalTo("tags-two"))
            .body("EnumerationResults.NextMarker", emptyOrNullString());
    }

    @Test
    void findBlobsByTagsSkipsSnapshots() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        putTaggedBlob(CONTAINER, BLOB, "env=prod");
        given().put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        given()
            .queryParam("where", "env='prod'")
            .when().get("/{account}?comp=blobs", ACCOUNT)
            .then().statusCode(200).body("EnumerationResults.Blobs.Blob.size()", equalTo(1));
    }

    @Test
    void findBlobsByTagsRejectsMalformedFilters() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER);
        StringBuilder elevenTags = new StringBuilder("t0='v'");
        for (int i = 1; i <= 10; i++) {
            elevenTags.append(" and t").append(i).append("='v'");
        }

        for (String where : new String[] {"env='a' or env='b'", "env<>'a'", "env='a", "env", "env='a' and env='b'",
                "@owner='x'", elevenTags.toString()}) {
            given()
                .queryParam("where", where)
                .when().get("/{account}?comp=blobs", ACCOUNT)
                .then()
                .statusCode(400)
                .header("x-ms-error-code", "InvalidQueryParameterValue")
                .body(containsString("<QueryParameterName>where</QueryParameterName>"));
        }

        given()
            .queryParam("where", "env='a'")
            .when().get("/{account}/{container}?restype=container&comp=blobs", ACCOUNT, "no-such-container")
            .then().statusCode(404).header("x-ms-error-code", "ContainerNotFound");
    }

    @Test
    void blobTagOperationsRequireTheTagsAndFilterSasPermissions() {
        createContainerAndBlob(CONTAINER, BLOB);

        given()
            .when().get("/{account}/{container}/{blob}?comp=tags&{sas}", ACCOUNT, CONTAINER, BLOB,
                    sas("r", "b", CONTAINER, BLOB))
            .then().statusCode(403).header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given()
            .when().get("/{account}/{container}/{blob}?comp=tags&{sas}", ACCOUNT, CONTAINER, BLOB,
                    sas("t", "b", CONTAINER, BLOB))
            .then().statusCode(200);
    }

    private static String canonicalName(String container, String blobName) {
        if (blobName == null || blobName.isBlank()) {
            return "/blob/" + ACCOUNT + "/" + container;
        }
        return "/blob/" + ACCOUNT + "/" + container + "/" + blobName;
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

    // ── In-process listing (BlobServiceHandler.listBlobs, read by other services) ──

    @Test
    void theBlobsUnderAPrefixAreListedInProcessByNameWithoutTheirContent() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("docs/b.json", "{\"b\":1}", "application/json");
        given().header("x-ms-blob-type", "BlockBlob").header("x-ms-blob-content-type", "text/plain")
                .header("x-ms-blob-content-md5", "LBdDo5EwX782ffjk8Gn5+Q==").header("x-ms-meta-Origin", "test").body("alpha")
                .when().put("/{account}/{container}/docs/a.txt", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("other/c.txt", "gamma", "text/plain");

        List<BlobServiceHandler.ListedBlob> listed = blobs.listBlobs(ACCOUNT, CONTAINER, "docs/");

        assertThat(listed.stream().map(BlobServiceHandler.ListedBlob::name).toList(),
                contains("docs/a.txt", "docs/b.json"));
        assertThat(listed.getFirst().size(), equalTo(5L));
        assertThat(listed.getFirst().contentType(), equalTo("text/plain"));
        assertThat(listed.getFirst().contentMd5(), equalTo("LBdDo5EwX782ffjk8Gn5+Q=="));
        assertThat(listed.getFirst().directory(), equalTo(false));
        assertThat(listed.getFirst().metadata(), equalTo(Map.of("origin", "test")));
        assertThat(blobs.listBlobs(ACCOUNT, CONTAINER, null).stream().map(BlobServiceHandler.ListedBlob::name)
                .toList(), contains("docs/a.txt", "docs/b.json", "other/c.txt"));
        assertThat(blobs.listBlobs(ACCOUNT, "nosuchcontainer", ""), empty());
    }

    @Test
    void aBlobReadInProcessIsACopyThatCannotChangeTheStoredBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("doc.txt", "alpha", "text/plain");

        byte[] read = blobs.readBlob(ACCOUNT, CONTAINER, "doc.txt").orElseThrow();
        assertThat(new String(read, StandardCharsets.UTF_8), equalTo("alpha"));
        read[0] = 'X';
        assertThrows(UnsupportedOperationException.class,
                () -> blobs.listBlobs(ACCOUNT, CONTAINER, "").getFirst().metadata().put("origin", "x"));

        assertThat(new String(blobs.readBlob(ACCOUNT, CONTAINER, "doc.txt").orElseThrow(), StandardCharsets.UTF_8),
                equalTo("alpha"));
        given().when().get("/{account}/{container}/doc.txt", ACCOUNT, CONTAINER)
                .then().statusCode(200).body(equalTo("alpha"));
        assertThat(blobs.readBlob(ACCOUNT, CONTAINER, "missing.txt").isPresent(), equalTo(false));
    }

    @Test
    void uncommittedBlocksAndSnapshotsAreNotListedInProcess() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("kept.txt", "kept", "text/plain");
        given().body("staged").when()
                .put("/{account}/{container}/staged.txt?comp=block&blockid=YmxvY2sx", ACCOUNT, CONTAINER)
                .then().statusCode(201);
        given().when().put("/{account}/{container}/kept.txt?comp=snapshot", ACCOUNT, CONTAINER)
                .then().statusCode(201);

        assertThat(blobs.listBlobs(ACCOUNT, CONTAINER, "").stream().map(BlobServiceHandler.ListedBlob::name)
                .toList(), contains("kept.txt"));
    }

    @Test
    void dataLakeDirectoriesAreListedInProcessAndToldApartFromFiles() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net").header("x-ms-version", "2023-11-03")
                .when().put("/{container}/dir?resource=directory", CONTAINER).then().statusCode(201);
        given().header("Host", ACCOUNT + ".dfs.core.windows.net").header("x-ms-version", "2023-11-03")
                .when().put("/{container}/dir/file.txt?resource=file", CONTAINER).then().statusCode(201);

        List<BlobServiceHandler.ListedBlob> listed = blobs.listBlobs(ACCOUNT, CONTAINER, "dir");

        assertThat(listed.stream().filter(BlobServiceHandler.ListedBlob::directory)
                .map(BlobServiceHandler.ListedBlob::name).toList(), contains("dir"));
        assertThat(listed.stream().filter(blob -> !blob.directory())
                .map(BlobServiceHandler.ListedBlob::name).toList(), contains("dir/file.txt"));
    }

    @Test
    void listBlobsWithSnapshotsIncludesSnapshotsOrderedOldestToNewestBeforeBaseBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-version", "1.0")
            .body("first")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        String snap1 = given()
            .when().put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-version", "2.0")
            .body("second-body")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        String snap2 = given()
            .when().put("/{account}/{container}/{blob}?comp=snapshot", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");

        given()
            .header("x-ms-blob-type", "BlockBlob")
            .header("x-ms-meta-version", "3.0")
            .body("live-body-latest")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);

        // Default listing omits snapshots.
        String defaultXml = given()
            .when().get("/{account}/{container}?restype=container&comp=list", ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .extract().asString();
        assertThat(defaultXml, not(containsString("<Snapshot>")));

        // Comma-separated include=snapshots,metadata returns oldest snapshot, newer snapshot, then base blob.
        String xml = given()
            .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots,metadata",
                ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .extract().asString();

        String snap1Tag = "<Blob><Name>" + BLOB + "</Name><Snapshot>" + snap1 + "</Snapshot>";
        String snap2Tag = "<Blob><Name>" + BLOB + "</Name><Snapshot>" + snap2 + "</Snapshot>";
        String baseTag = "<Blob><Name>" + BLOB + "</Name><Properties>";
        int idxSnap1 = xml.indexOf(snap1Tag);
        int idxSnap2 = xml.indexOf(snap2Tag);
        int idxBase = xml.indexOf(baseTag);
        assertThat(idxSnap1, greaterThan(0));
        assertThat(idxSnap2, greaterThan(idxSnap1));
        assertThat(idxBase, greaterThan(idxSnap2));
        assertThat(xml.substring(idxSnap1, idxSnap2), allOf(
                containsString("<Content-Length>5</Content-Length>"),
                containsString("<version>1.0</version>")));
        assertThat(xml.substring(idxSnap2, idxBase), allOf(
                containsString("<Content-Length>11</Content-Length>"),
                containsString("<version>2.0</version>")));
        assertThat(xml.substring(idxBase), allOf(
                containsString("<Content-Length>16</Content-Length>"),
                containsString("<version>3.0</version>")));

        // Repeated include query parameters are also accepted.
        String repeatedXml = given()
            .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots&include=metadata",
                ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .extract().asString();
        assertThat(repeatedXml, allOf(
                containsString(snap1Tag),
                containsString(snap2Tag),
                containsString("<version>1.0</version>")));
    }

    @Test
    void listBlobsWithSnapshotsHonorsPrefixDelimiterAndDeletions() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("docs/a.txt", "one", "text/plain");
        String docsSnap = given()
            .when().put("/{account}/{container}/docs/a.txt?comp=snapshot", ACCOUNT, CONTAINER)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");
        putBlob("root:colon.txt", "two", "text/plain");
        String colonSnap = given()
            .when().put("/{account}/{container}/root:colon.txt?comp=snapshot", ACCOUNT, CONTAINER)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");
        putBlob("other.txt", "three", "text/plain");
        given().when().put("/{account}/{container}/other.txt?comp=snapshot", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        // Prefix filters snapshots cleanly, including blob names containing colons.
        String prefixed = given()
            .queryParam("prefix", "root:")
            .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots", ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .extract().asString();
        assertThat(prefixed, containsString("<Name>root:colon.txt</Name><Snapshot>" + colonSnap + "</Snapshot>"));
        assertThat(prefixed, not(containsString("docs/a.txt")));
        assertThat(prefixed, not(containsString("other.txt")));

        // Delimiter collapses nested snapshots into a single BlobPrefix while keeping top-level snapshots.
        String delimited = given()
            .queryParam("delimiter", "/")
            .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots", ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .extract().asString();
        assertThat(delimited, containsString("<BlobPrefix><Name>docs/</Name></BlobPrefix>"));
        assertThat(delimited, not(containsString(docsSnap)));
        assertThat(delimited, containsString("<Name>root:colon.txt</Name><Snapshot>" + colonSnap + "</Snapshot>"));

        // Deleted snapshots no longer appear in the listing.
        given().when().delete("/{account}/{container}/docs/a.txt?snapshot={snap}", ACCOUNT, CONTAINER, docsSnap)
            .then().statusCode(202);
        String afterDelete = given()
            .queryParam("prefix", "docs/")
            .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots", ACCOUNT, CONTAINER)
            .then().statusCode(200)
            .extract().asString();
        assertThat(afterDelete, not(containsString("<Snapshot>")));
        assertThat(afterDelete, containsString("<Name>docs/a.txt</Name>"));
    }

    @Test
    void listBlobsWithSnapshotsPaginatesAcrossSnapshotsAndBaseBlob() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("a.txt", "v1", "text/plain");
        String snap1 = given()
            .when().put("/{account}/{container}/a.txt?comp=snapshot", ACCOUNT, CONTAINER)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");
        String snap2 = given()
            .when().put("/{account}/{container}/a.txt?comp=snapshot", ACCOUNT, CONTAINER)
            .then().statusCode(201)
            .extract().header("x-ms-snapshot");
        putBlob("b.txt", "v1", "text/plain");

        List<String> pages = new ArrayList<>();
        String marker = "";
        for (int i = 0; i < 6; i++) {
            String page = given()
                .queryParam("maxresults", "1")
                .queryParam("marker", marker)
                .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots", ACCOUNT, CONTAINER)
                .then().statusCode(200)
                .extract().asString();
            pages.add(page);
            marker = nextMarker(page);
            if (marker.isEmpty()) {
                break;
            }
        }

        assertThat(pages, hasSize(4));
        assertThat(pages.get(0), containsString("<Blob><Name>a.txt</Name><Snapshot>" + snap1 + "</Snapshot>"));
        assertThat(pages.get(1), containsString("<Blob><Name>a.txt</Name><Snapshot>" + snap2 + "</Snapshot>"));
        assertThat(pages.get(2), containsString("<Blob><Name>a.txt</Name><Properties>"));
        assertThat(pages.get(3), containsString("<Blob><Name>b.txt</Name><Properties>"));
    }

    @Test
    void listBlobsRejectsDelimiterWithSnapshotsBefore20210608() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("dir/a.txt", "v1", "text/plain");
        given().when().put("/{account}/{container}/dir/a.txt?comp=snapshot", ACCOUNT, CONTAINER)
            .then().statusCode(201);

        given()
            .header("x-ms-version", "2020-10-02")
            .queryParam("delimiter", "/")
            .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots", ACCOUNT, CONTAINER)
            .then()
            .statusCode(400)
            .header("x-ms-error-code", "InvalidQueryParameterValue");

        given()
            .header("x-ms-version", "2021-06-08")
            .queryParam("delimiter", "/")
            .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots", ACCOUNT, CONTAINER)
            .then()
            .statusCode(200)
            .body(containsString("<BlobPrefix><Name>dir/</Name></BlobPrefix>"));
    }

    @Test
    void listBlobsPaginatesBlobWithCursorShapedName() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        String cursorShapedName = "2!" + Base64.getEncoder().encodeToString("0\0".getBytes(StandardCharsets.UTF_8));
        putBlob("1.txt", "first", "text/plain");
        putBlob(cursorShapedName, "second", "text/plain");

        for (String include : new String[] {"", "snapshots"}) {
            String query = include.isEmpty() ? "" : "&include=" + include;
            String page1 = given()
                .queryParam("maxresults", "1")
                .when().get("/{account}/{container}?restype=container&comp=list" + query, ACCOUNT, CONTAINER)
                .then().statusCode(200)
                .extract().asString();
            String page2 = given()
                .queryParam("maxresults", "1")
                .queryParam("marker", nextMarker(page1))
                .when().get("/{account}/{container}?restype=container&comp=list" + query, ACCOUNT, CONTAINER)
                .then().statusCode(200)
                .extract().asString();
            assertThat(page2, containsString("<Name>" + cursorShapedName + "</Name>"));
            assertThat(nextMarker(page2), is(""));
        }
    }

    @Test
    void listBlobsWithSnapshotsAndDelimiterPaginatesAcrossCursorPrefixedFolder() {
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER).then().statusCode(201);
        putBlob("1.txt", "first", "text/plain");
        putBlob("2!dir/file.txt", "nested", "text/plain");
        putBlob("3.txt", "last", "text/plain");

        List<String> pages = new ArrayList<>();
        String marker = "";
        for (int i = 0; i < 5; i++) {
            String page = given()
                .queryParam("delimiter", "/")
                .queryParam("maxresults", "1")
                .queryParam("marker", marker)
                .when().get("/{account}/{container}?restype=container&comp=list&include=snapshots", ACCOUNT, CONTAINER)
                .then().statusCode(200)
                .extract().asString();
            pages.add(page);
            marker = nextMarker(page);
            if (marker.isEmpty()) {
                break;
            }
        }

        assertThat(pages, hasSize(3));
        assertThat(pages.get(0), containsString("<Blob><Name>1.txt</Name><Properties>"));
        assertThat(pages.get(1), containsString("<BlobPrefix><Name>2!dir/</Name></BlobPrefix>"));
        assertThat(pages.get(2), containsString("<Blob><Name>3.txt</Name><Properties>"));
    }

    private static void putBlob(String name, String content, String contentType) {
        given().header("x-ms-blob-type", "BlockBlob").header("x-ms-blob-content-type", contentType)
                .header("x-ms-meta-Origin", "test").body(content)
                .when().put("/{account}/{container}/" + name, ACCOUNT, CONTAINER).then().statusCode(201);
    }
}
