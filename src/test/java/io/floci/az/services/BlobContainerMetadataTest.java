package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * Container user metadata: Create Container, Set and Get Container Metadata, Get Container Properties, List Containers
 * with {@code include=metadata}, and the ARM container's {@code metadata}.
 */
@QuarkusTest
class BlobContainerMetadataTest {

    private static final String CONTAINER = "meta-c";
    private static final String BASE = "/devstoreaccount1/" + CONTAINER;
    private static final String PROPERTIES = BASE + "?restype=container";
    private static final String METADATA = BASE + "?restype=container&comp=metadata";
    private static final String ARM_CONTAINERS = "/subscriptions/sub-meta/resourceGroups/rg-meta"
            + "/providers/Microsoft.Storage/storageAccounts/devstoreaccount1/blobServices/default/containers/";
    private static final String ARM_API = "?api-version=2023-01-01";
    private static final DateTimeFormatter RFC1123 = DateTimeFormatter
            .ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneId.of("GMT"));

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    @Test
    void createContainerKeepsTheMetadataItIsGiven() {
        given().header("x-ms-meta-Category", "Images").header("x-ms-meta-owner", "team")
                .put(PROPERTIES).then().statusCode(201);

        given().get(METADATA).then().statusCode(200)
                .header("x-ms-meta-Category", "Images")
                .header("x-ms-meta-owner", "team")
                .header("ETag", notNullValue())
                .header("Last-Modified", notNullValue())
                .body(emptyString());
        given().head(METADATA).then().statusCode(200).header("x-ms-meta-Category", "Images");
    }

    @Test
    void getContainerPropertiesReturnsTheMetadataToo() {
        given().header("x-ms-meta-Category", "Images").put(PROPERTIES).then().statusCode(201);

        given().get(PROPERTIES).then().statusCode(200).header("x-ms-meta-Category", "Images");
        given().head(PROPERTIES).then().statusCode(200).header("x-ms-meta-Category", "Images");
    }

    @Test
    void setContainerMetadataReplacesAllOfItAndNoHeadersClearIt() {
        given().header("x-ms-meta-first", "1").header("x-ms-meta-second", "2").put(PROPERTIES).then().statusCode(201);

        given().header("x-ms-meta-third", "3").put(METADATA).then().statusCode(200)
                .header("ETag", notNullValue()).header("Last-Modified", notNullValue());

        given().get(METADATA).then().statusCode(200)
                .header("x-ms-meta-first", nullValue())
                .header("x-ms-meta-second", nullValue())
                .header("x-ms-meta-third", "3");

        given().put(METADATA).then().statusCode(200);

        given().get(PROPERTIES).then().statusCode(200).header("x-ms-meta-third", nullValue());
    }

    @Test
    void setContainerMetadataGivesTheContainerANewETagAndLastModified() {
        given().put(PROPERTIES).then().statusCode(201);
        String before = given().get(PROPERTIES).then().extract().header("ETag");

        String etag = given().header("x-ms-meta-k", "v").put(METADATA).then().statusCode(200)
                .extract().header("ETag");
        String lastModified = given().get(PROPERTIES).then().extract().header("Last-Modified");

        given().get(PROPERTIES).then().header("ETag", equalTo(etag));
        given().get(METADATA).then().header("ETag", equalTo(etag)).header("Last-Modified", equalTo(lastModified));
        given().get(METADATA).then().header("ETag", not(equalTo(before)));
    }

    @Test
    void setContainerMetadataKeepsThePublicLevelAndThePolicies() {
        given().put(PROPERTIES).then().statusCode(201);
        given().header("x-ms-blob-public-access", "blob")
                .body("<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers><SignedIdentifier><Id>p1</Id>"
                        + "<AccessPolicy><Permission>r</Permission></AccessPolicy></SignedIdentifier>"
                        + "</SignedIdentifiers>")
                .put(BASE + "?restype=container&comp=acl").then().statusCode(200);

        given().header("x-ms-meta-k", "v").put(METADATA).then().statusCode(200);

        given().get(BASE + "?restype=container&comp=acl").then().statusCode(200)
                .header("x-ms-blob-public-access", "blob")
                .body(containsString("<Id>p1</Id>"));
        // The internal parts of the container record never show as metadata.
        given().get(METADATA).then().statusCode(200)
                .header("x-ms-meta-k", "v")
                .header("x-ms-meta-PublicAccess", nullValue())
                .header("x-ms-meta-SignedIdentifiers", nullValue());
    }

    @Test
    void metadataOfAMissingContainerIsNotFound() {
        given().get("/devstoreaccount1/missing?restype=container&comp=metadata").then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
        given().header("x-ms-meta-k", "v").put("/devstoreaccount1/missing?restype=container&comp=metadata")
                .then().statusCode(404).header("x-ms-error-code", "ContainerNotFound");
        given().get("/devstoreaccount1/missing?restype=container").then().statusCode(404);
    }

    @Test
    void anActiveLeaseNeedsNoLeaseIdButAGivenOneMustMatch() {
        given().put(PROPERTIES).then().statusCode(201);
        String leaseId = given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
                .put(BASE + "?restype=container&comp=lease").then().statusCode(201)
                .extract().header("x-ms-lease-id");

        given().header("x-ms-meta-k", "v").put(METADATA).then().statusCode(200);
        given().header("x-ms-meta-k", "w").header("x-ms-lease-id", leaseId).put(METADATA).then().statusCode(200);
        given().header("x-ms-meta-k", "x").header("x-ms-lease-id", "00000000-0000-0000-0000-000000000000")
                .put(METADATA).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMismatchWithContainerOperation");
        given().header("x-ms-lease-id", "00000000-0000-0000-0000-000000000000").get(METADATA)
                .then().statusCode(412).header("x-ms-error-code", "LeaseIdMismatchWithContainerOperation");

        given().header("x-ms-lease-id", leaseId).get(METADATA).then().statusCode(200).header("x-ms-meta-k", "w");
    }

    @Test
    void aLeaseIdWithoutAnActiveLeaseIsRefused() {
        given().put(PROPERTIES).then().statusCode(201);

        given().header("x-ms-meta-k", "v").header("x-ms-lease-id", "00000000-0000-0000-0000-000000000000")
                .put(METADATA).then().statusCode(412)
                .header("x-ms-error-code", "LeaseNotPresentWithContainerOperation");
        given().header("x-ms-lease-id", "00000000-0000-0000-0000-000000000000").get(METADATA)
                .then().statusCode(412).header("x-ms-error-code", "LeaseNotPresentWithContainerOperation");
        given().get(METADATA).then().statusCode(200).header("x-ms-meta-k", nullValue());
    }

    @Test
    void ifModifiedSinceIsTheOnlyConditionSetContainerMetadataChecks() {
        given().put(PROPERTIES).then().statusCode(201);
        String future = RFC1123.format(Instant.now().plus(1, ChronoUnit.DAYS));
        String past = RFC1123.format(Instant.now().minus(1, ChronoUnit.DAYS));

        given().header("x-ms-meta-k", "v").header("If-Modified-Since", future).put(METADATA)
                .then().statusCode(412).header("x-ms-error-code", "ConditionNotMet");
        given().get(METADATA).then().header("x-ms-meta-k", nullValue());

        given().header("x-ms-meta-k", "v").header("If-Modified-Since", past).put(METADATA).then().statusCode(200);
        // Learn lists only If-Modified-Since for this operation; the other conditions are not evaluated.
        given().header("x-ms-meta-k", "w").header("If-Unmodified-Since", past).put(METADATA).then().statusCode(200);
        given().header("x-ms-meta-k", "x").header("If-Match", "\"0x0\"").put(METADATA).then().statusCode(200);
        given().header("x-ms-meta-k", "y").header("If-None-Match", "*").put(METADATA).then().statusCode(200);
        given().get(METADATA).then().header("x-ms-meta-k", "y");
    }

    @Test
    void aMetadataNameThatIsNotACSharpIdentifierIsRefused() {
        given().put(PROPERTIES).then().statusCode(201);

        given().header("x-ms-meta-1st", "v").put(METADATA).then().statusCode(400)
                .header("x-ms-error-code", "InvalidMetadata");
        given().header("x-ms-meta-a-b", "v").put(METADATA).then().statusCode(400)
                .header("x-ms-error-code", "InvalidMetadata");
        given().header("x-ms-meta-a$b", "v").put(METADATA).then().statusCode(400)
                .header("x-ms-error-code", "InvalidMetadata");
        given().header("x-ms-meta-_ok9", "v").put(METADATA).then().statusCode(200);

        given().header("x-ms-meta-a-b", "v").put("/devstoreaccount1/meta-bad?restype=container")
                .then().statusCode(400).header("x-ms-error-code", "InvalidMetadata");
        given().get("/devstoreaccount1/meta-bad?restype=container").then().statusCode(404);
    }

    @Test
    void anEmptyMetadataNameIsRefused() {
        given().put(PROPERTIES).then().statusCode(201);

        given().header("x-ms-meta-", "v").put(METADATA).then().statusCode(400)
                .header("x-ms-error-code", "EmptyMetadataKey");
    }

    /**
     * Learn: a name sent twice is {@code 400}. The HTTP layer already folds names that differ only in case into one
     * header, the last one sent, so only an exact repeat reaches the check here; the ARM test covers the case rule.
     */
    @Test
    void aMetadataNameSentTwiceIsRefused() {
        given().put(PROPERTIES).then().statusCode(201);

        given().header("x-ms-meta-name", "a").header("x-ms-meta-name", "b").put(METADATA).then().statusCode(400)
                .header("x-ms-error-code", "InvalidMetadata");
    }

    @Test
    void metadataOverEightKibibytesIsRefused() {
        given().put(PROPERTIES).then().statusCode(201);
        String half = "v".repeat(4100);

        given().header("x-ms-meta-a", half).header("x-ms-meta-b", half).put(METADATA).then().statusCode(400)
                .header("x-ms-error-code", "MetadataTooLarge");
        given().header("x-ms-meta-a", half).header("x-ms-meta-b", "v".repeat(4000)).put(METADATA)
                .then().statusCode(200);
    }

    @Test
    void listContainersCarriesTheMetadataOnlyWhenAskedFor() {
        given().header("x-ms-meta-Category", "Images").put(PROPERTIES).then().statusCode(201);
        given().put("/devstoreaccount1/meta-empty?restype=container").then().statusCode(201);

        given().get("/devstoreaccount1?comp=list&include=metadata").then().statusCode(200)
                .body(matchesPattern("(?s).*<Name>" + CONTAINER + "</Name><Properties>.*?</Properties>"
                        + "<Metadata><Category>Images</Category></Metadata>.*"))
                .body(matchesPattern("(?s).*<Name>meta-empty</Name><Properties>.*?</Properties><Metadata\\s*/>.*"));
        given().get("/devstoreaccount1?comp=list").then().statusCode(200)
                .body(containsString("<Name>" + CONTAINER + "</Name>"))
                .body(not(containsString("<Metadata")));
    }

    @Test
    void armContainerMetadataIsTheDataPlaneMetadata() {
        given().contentType("application/json").body("{\"properties\":{\"metadata\":{\"Category\":\"Images\"}}}")
                .put(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(201)
                .body("properties.metadata.Category", equalTo("Images"));

        given().get(METADATA).then().statusCode(200).header("x-ms-meta-Category", "Images");

        given().header("x-ms-meta-owner", "team").put(METADATA).then().statusCode(200);

        given().get(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(200)
                .body("properties.metadata.owner", equalTo("team"))
                .body("properties.metadata.Category", nullValue());
    }

    @Test
    void anArmWriteWithoutMetadataLeavesItAndOneWithMetadataReplacesIt() {
        given().header("x-ms-meta-owner", "team").put(PROPERTIES).then().statusCode(201);
        String etag = given().get(PROPERTIES).then().extract().header("ETag");

        given().contentType("application/json").body("{\"properties\":{}}")
                .patch(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(200)
                .body("properties.metadata.owner", equalTo("team"));
        given().get(PROPERTIES).then().header("ETag", equalTo(etag)).header("x-ms-meta-owner", "team");

        given().contentType("application/json").body("{\"properties\":{\"metadata\":{}}}")
                .put(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(200);
        given().get(METADATA).then().statusCode(200).header("x-ms-meta-owner", nullValue())
                .header("ETag", not(equalTo(etag)));

        given().contentType("application/json").body("{\"properties\":{\"metadata\":{\"a-b\":\"v\"}}}")
                .patch(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(400);
        given().contentType("application/json").body("{\"properties\":{\"metadata\":{\"k\":\"1\",\"K\":\"2\"}}}")
                .patch(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(400);
        given().contentType("application/json").body("{\"properties\":{\"metadata\":{\"k\":1}}}")
                .patch(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(400);
        given().get(METADATA).then().statusCode(200).header("x-ms-meta-a-b", nullValue())
                .header("x-ms-meta-k", nullValue());
    }
}
