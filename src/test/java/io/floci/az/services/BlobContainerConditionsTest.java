package io.floci.az.services;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;

/**
 * {@code If-Modified-Since} and {@code If-Unmodified-Since} on Lease Container, Delete Container and Set Container
 * ACL: a condition the
 * container's Last-Modified fails is {@code 412 ConditionNotMet}, and nothing changes.
 */
@QuarkusTest
class BlobContainerConditionsTest {

    private static final String CONTAINER = "/devstoreaccount1/cond-c";
    private static final String PROPS = CONTAINER + "?restype=container";
    private static final String LEASE = CONTAINER + "?restype=container&comp=lease";
    private static final String ACL = CONTAINER + "?restype=container&comp=acl";

    /** IMF-fixdate, as HTTP sends it: RFC_1123_DATE_TIME would write a one-digit day, which is not an HTTP date. */
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);

    private String lastModified;
    private String hourBefore;

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
        lastModified = given().put(PROPS).then().statusCode(201).extract().header("Last-Modified");
        Instant modified = DateTimeFormatter.RFC_1123_DATE_TIME.parse(lastModified, Instant::from);
        hourBefore = HTTP_DATE.format(modified.minusSeconds(3600).atOffset(ZoneOffset.UTC));
    }

    @Test
    void leaseContainerHonoursTheDateConditions() {
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
                .header("If-Modified-Since", lastModified).put(LEASE)
                .then().statusCode(412).body(containsString("ConditionNotMet"));
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
                .header("If-Unmodified-Since", hourBefore).put(LEASE)
                .then().statusCode(412).body(containsString("ConditionNotMet"));
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "available");

        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
                .header("If-Unmodified-Since", lastModified).header("If-Modified-Since", hourBefore).put(LEASE)
                .then().statusCode(201);
    }

    @Test
    void deleteContainerHonoursTheDateConditions() {
        given().header("If-Modified-Since", lastModified).delete(PROPS)
                .then().statusCode(412).body(containsString("ConditionNotMet"));
        given().header("If-Unmodified-Since", hourBefore).delete(PROPS)
                .then().statusCode(412).body(containsString("ConditionNotMet"));
        given().get(PROPS).then().statusCode(200);

        given().header("If-Modified-Since", hourBefore).header("If-Unmodified-Since", lastModified).delete(PROPS)
                .then().statusCode(202);
    }

    @Test
    void setContainerAclHonoursTheDateConditions() {
        given().header("x-ms-blob-public-access", "container")
                .header("If-Modified-Since", lastModified).put(ACL)
                .then().statusCode(412).body(containsString("ConditionNotMet"));
        given().header("x-ms-blob-public-access", "container")
                .header("If-Unmodified-Since", hourBefore).put(ACL)
                .then().statusCode(412).body(containsString("ConditionNotMet"));
        given().get(ACL).then().statusCode(200).header("x-ms-blob-public-access", nullValue());

        given().header("x-ms-blob-public-access", "container")
                .header("If-Modified-Since", hourBefore).header("If-Unmodified-Since", lastModified).put(ACL)
                .then().statusCode(200);
        given().get(ACL).then().statusCode(200).header("x-ms-blob-public-access", "container");
    }
}
