package io.floci.az.services.arm;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.StorageFactory;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@DisplayName("ARM storage child resources: blob containers and queues answer from the data plane's state")
class ArmStorageChildResourcesTest {

    private static final String ACCOUNT = "/subscriptions/sub-children/resourceGroups/rg-children"
        + "/providers/Microsoft.Storage/storageAccounts/childacct";
    private static final String API = "?api-version=2023-01-01";
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter
        .ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    @Inject
    StorageFactory storageFactory;

    @BeforeEach
    void account() {
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(ACCOUNT + API).then().statusCode(200);
    }

    @Test
    void aContainerExistsFromItsPutUntilItsDeleteThroughBothPlanes() {
        String container = ACCOUNT + "/blobServices/default/containers/";

        given().when().get(container + "never" + API).then().statusCode(404)
            .body("error.code", equalTo("ContainerNotFound"));

        given().contentType("application/json").body("{}")
            .when().put(container + "logs" + API).then().statusCode(201);
        given().when().get(container + "logs" + API).then().statusCode(200).body("name", equalTo("logs"));
        given().when().get("/childacct/logs?restype=container").then().statusCode(200);

        given().when().delete(container + "logs" + API).then().statusCode(200);
        given().when().get(container + "logs" + API).then().statusCode(404);
        given().when().get("/childacct/logs?restype=container").then().statusCode(404);
        given().when().delete(container + "logs" + API).then().statusCode(204);
    }

    @Test
    void anArmDeleteOfALeasedContainerIsRefusedAndKeepsIt() {
        String container = ACCOUNT + "/blobServices/default/containers/leased" + API;
        given().when().put("/childacct/leased?restype=container").then().statusCode(201);
        acquireContainerLease("leased", "-1");

        given().when().delete(container).then().statusCode(409)
            .body("error.code", equalTo("LeaseIdMissing"))
            .body("error.message", equalTo(
                "There is currently a lease on the container and no lease ID was specified in the request."));

        given().when().get(container).then().statusCode(200);
        given().when().get("/childacct/leased?restype=container").then().statusCode(200)
            .header("x-ms-lease-state", "leased");

        given().header("x-ms-lease-action", "break").header("x-ms-lease-break-period", "0")
            .when().put("/childacct/leased?restype=container&comp=lease").then().statusCode(202);
        given().when().delete(container).then().statusCode(200);
    }

    @Test
    void anArmDeleteOfAContainerWhoseLeaseIsBreakingIsRefusedToo() {
        // The lease stays breaking for a minute, so each run takes a fresh container.
        String name = "breaking-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        String container = ACCOUNT + "/blobServices/default/containers/" + name + API;
        given().when().put("/childacct/" + name + "?restype=container").then().statusCode(201);
        acquireContainerLease(name, "-1");
        given().header("x-ms-lease-action", "break").header("x-ms-lease-break-period", "60")
            .when().put("/childacct/" + name + "?restype=container&comp=lease").then().statusCode(202);

        given().when().delete(container).then().statusCode(409)
            .body("error.code", equalTo("LeaseIdMissing"));

        given().when().get("/childacct/" + name + "?restype=container").then().statusCode(200)
            .header("x-ms-lease-state", "breaking");
    }

    @Test
    void anArmDeleteGoesAheadOnceTheContainerLeaseIsBrokenAndDropsIt() {
        String container = ACCOUNT + "/blobServices/default/containers/broken" + API;
        given().when().put("/childacct/broken?restype=container").then().statusCode(201);
        acquireContainerLease("broken", "60");
        given().header("x-ms-lease-action", "break").header("x-ms-lease-break-period", "0")
            .when().put("/childacct/broken?restype=container&comp=lease").then().statusCode(202);

        given().when().delete(container).then().statusCode(200);

        given().when().get(container).then().statusCode(404);
        given().when().put("/childacct/broken?restype=container").then().statusCode(201);
        given().when().get("/childacct/broken?restype=container").then().statusCode(200)
            .header("x-ms-lease-state", "available");
    }

    @Test
    void anArmContainerReportsTheLeaseTheDataPlaneHolds() {
        String name = "armlease-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        String container = ACCOUNT + "/blobServices/default/containers/" + name + API;
        given().when().put("/childacct/" + name + "?restype=container").then().statusCode(201);
        given().when().get(container).then().statusCode(200)
            .body("properties.leaseStatus", equalTo("Unlocked"))
            .body("properties.leaseState", equalTo("Available"))
            .body("properties.leaseDuration", nullValue());

        acquireContainerLease(name, "-1");
        given().when().get(container).then().statusCode(200)
            .body("properties.leaseStatus", equalTo("Locked"))
            .body("properties.leaseState", equalTo("Leased"))
            .body("properties.leaseDuration", equalTo("Infinite"));
        given().when().get(ACCOUNT + "/blobServices/default/containers" + API).then().statusCode(200)
            .body("value.find { it.name == '" + name + "' }.properties.leaseState", equalTo("Leased"));

        given().header("x-ms-lease-action", "break").header("x-ms-lease-break-period", "60")
            .when().put("/childacct/" + name + "?restype=container&comp=lease").then().statusCode(202);
        given().when().get(container).then().statusCode(200)
            .body("properties.leaseStatus", equalTo("Locked"))
            .body("properties.leaseState", equalTo("Breaking"))
            .body("properties.leaseDuration", nullValue());

        given().header("x-ms-lease-action", "break").header("x-ms-lease-break-period", "0")
            .when().put("/childacct/" + name + "?restype=container&comp=lease").then().statusCode(202);
        given().when().get(container).then().statusCode(200)
            .body("properties.leaseStatus", equalTo("Unlocked"))
            .body("properties.leaseState", equalTo("Broken"));
    }

    @Test
    void anArmContainerReportsAFixedLeaseAsFixed() {
        String name = "armfixed-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        given().when().put("/childacct/" + name + "?restype=container").then().statusCode(201);
        acquireContainerLease(name, "60");

        given().when().get(ACCOUNT + "/blobServices/default/containers/" + name + API).then().statusCode(200)
            .body("properties.leaseState", equalTo("Leased"))
            .body("properties.leaseDuration", equalTo("Fixed"));
    }

    private static void acquireContainerLease(String container, String duration) {
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", duration)
            .when().put("/childacct/" + container + "?restype=container&comp=lease").then().statusCode(201);
    }

    @Test
    void aContainerMadeOnTheDataPlaneIsReadThroughArm() {
        given().when().put("/childacct/dataplane?restype=container").then().statusCode(201);

        given().when().get(ACCOUNT + "/blobServices/default/containers/dataplane" + API).then().statusCode(200);
    }

    @Test
    void aContainerPutAnswersTheEtagAndLastModifiedTheDataPlaneStores() {
        String container = ACCOUNT + "/blobServices/default/containers/versioned" + API;

        Response first = given().contentType("application/json").body("{}")
            .when().put(container);
        first.then().statusCode(201)
            .body("etag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"))
            .body("properties.lastModifiedTime", matchesPattern("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z$"));
        String etag = first.path("etag");
        String lastModified = first.path("properties.lastModifiedTime");

        given().when().get("/childacct/versioned?restype=container").then().statusCode(200)
            .header("ETag", equalTo(etag))
            .header("Last-Modified", equalTo(HTTP_DATE.format(Instant.parse(lastModified))));

        given().contentType("application/json").body("{}")
            .when().put(container).then().statusCode(200)
            .body("etag", equalTo(etag))
            .body("properties.lastModifiedTime", equalTo(lastModified));
        given().when().get("/childacct/versioned?restype=container").then().statusCode(200)
            .header("ETag", equalTo(etag));
    }

    @Test
    void aContainerPutOverAContainerStoredWithoutAnEtagAnswersTheEtagItGivesIt() {
        storageFactory.create("blob").put("__ns__:childacct/legacy", new StoredObject("", new byte[0],
                Map.of(), Instant.EPOCH, ""));

        String etag = given().contentType("application/json").body("{}")
            .when().put(ACCOUNT + "/blobServices/default/containers/legacy" + API).then().statusCode(200)
            .body("etag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"))
            .body("properties.lastModifiedTime", not(equalTo("1970-01-01T00:00:00Z")))
            .extract().path("etag");

        given().when().get("/childacct/legacy?restype=container").then().statusCode(200)
            .header("ETag", equalTo(etag));
    }

    @Test
    void aContainerGetAnswersTheEtagAndLastModifiedOfItsPut() {
        String container = ACCOUNT + "/blobServices/default/containers/readback" + API;
        Response put = given().contentType("application/json").body("{}").when().put(container);
        put.then().statusCode(201);

        given().when().get(container).then().statusCode(200)
            .body("etag", equalTo(put.path("etag")))
            .body("properties.lastModifiedTime", equalTo(put.path("properties.lastModifiedTime")))
            .body("properties.publicAccess", equalTo("None"))
            .body("properties.leaseStatus", equalTo("Unlocked"))
            .body("properties.leaseState", equalTo("Available"));
    }

    @Test
    void aContainerGetOfAContainerMadeOnTheDataPlaneAnswersTheDataPlanesEtag() {
        String lastModified = given().when().put("/childacct/dataplane-etag?restype=container")
            .then().statusCode(201).extract().header("Last-Modified");
        String etag = given().when().get("/childacct/dataplane-etag?restype=container")
            .then().statusCode(200).extract().header("ETag");

        String armLastModified = given()
            .when().get(ACCOUNT + "/blobServices/default/containers/dataplane-etag" + API)
            .then().statusCode(200)
            .body("etag", equalTo(etag))
            .extract().path("properties.lastModifiedTime");
        assertEquals(lastModified,
            HTTP_DATE.format(Instant.parse(armLastModified)));
    }

    @Test
    void aContainerGetOverAContainerStoredWithoutAnEtagAnswersTheEtagItGivesIt() {
        storageFactory.create("blob").put("__ns__:childacct/legacy-get", new StoredObject("", new byte[0],
                Map.of(), Instant.EPOCH, ""));

        String etag = given().when().get(ACCOUNT + "/blobServices/default/containers/legacy-get" + API)
            .then().statusCode(200)
            .body("etag", matchesPattern("^\"0x[A-F0-9]{15,}\"$"))
            .body("properties.lastModifiedTime", not(equalTo("1970-01-01T00:00:00Z")))
            .extract().path("etag");

        given().when().get("/childacct/legacy-get?restype=container").then().statusCode(200)
            .header("ETag", equalTo(etag));
    }

    @Test
    void aRepeatedContainerPutKeepsTheFilesystemProperties() {
        given().header("Host", "childacct.dfs.core.windows.net").header("x-ms-properties", "a2V5PXZhbHVl")
            .when().put("/withprops?resource=filesystem").then().statusCode(201);
        String etag = given().header("Host", "childacct.dfs.core.windows.net")
            .when().head("/withprops?resource=filesystem").then().statusCode(200)
            .extract().header("ETag");

        given().contentType("application/json").body("{}")
            .when().put(ACCOUNT + "/blobServices/default/containers/withprops" + API).then().statusCode(200)
            .body("etag", equalTo(etag));

        given().header("Host", "childacct.dfs.core.windows.net")
            .when().head("/withprops?resource=filesystem").then().statusCode(200)
            .header("ETag", equalTo(etag))
            .header("x-ms-properties", equalTo("a2V5PXZhbHVl"));
    }

    @Test
    void anArmLevelShowsOnTheDataPlane() {
        String container = ACCOUNT + "/blobServices/default/containers/armlevel" + API;

        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Container\"}}")
            .when().put(container).then().statusCode(201)
            .body("properties.publicAccess", equalTo("Container"));
        given().when().get("/childacct/armlevel?restype=container&comp=acl").then().statusCode(200)
            .header("x-ms-blob-public-access", "container");

        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"None\"}}")
            .when().put(container).then().statusCode(200)
            .body("properties.publicAccess", equalTo("None"));
        given().when().get("/childacct/armlevel?restype=container").then().statusCode(200)
            .header("x-ms-blob-public-access", nullValue());
    }

    @Test
    void theContainerListAnswersEveryContainerWithItsLevel() {
        String account = "/subscriptions/sub-children/resourceGroups/rg-children"
            + "/providers/Microsoft.Storage/storageAccounts/listacct";
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(account + API).then().statusCode(200);
        given().when().put("/listacct/a-private?restype=container").then().statusCode(201);
        given().header("x-ms-blob-public-access", "blob")
            .when().put("/listacct/b-public?restype=container").then().statusCode(201);

        given().when().get(account + "/blobServices/default/containers" + API).then().statusCode(200)
            .body("value.size()", equalTo(2))
            .body("value[0].name", equalTo("a-private"))
            .body("value[0].properties.publicAccess", equalTo("None"))
            .body("value[1].name", equalTo("b-public"))
            .body("value[1].id", endsWith("/blobServices/default/containers/b-public"))
            .body("value[1].properties.publicAccess", equalTo("Blob"));

        given().when().delete(account + API).then().statusCode(200);
    }

    /** Outside strict storage access an account that leaves {@code allowBlobPublicAccess} unset allows public levels. */
    @Test
    void anAccountThatLeavesPublicAccessUnsetAllowsPublicLevelsWithoutStrictAccess() {
        String account = "/subscriptions/sub-children/resourceGroups/rg-children"
            + "/providers/Microsoft.Storage/storageAccounts/unsetpublicacct";
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(account + API).then().statusCode(200)
            .body("properties.allowBlobPublicAccess", nullValue());

        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Blob\"}}")
            .when().put(account + "/blobServices/default/containers/armpublic" + API).then().statusCode(201);
        given().header("x-ms-blob-public-access", "container")
            .when().put("/unsetpublicacct/dataplane?restype=container").then().statusCode(201);
        given().get(account + API).then().statusCode(200)
            .body("properties.allowBlobPublicAccess", nullValue());

        given().when().delete(account + API).then().statusCode(200);
    }

    @Test
    void anAccountThatDisallowsPublicAccessRefusesEveryPublicLevel() {
        String account = "/subscriptions/sub-children/resourceGroups/rg-children"
            + "/providers/Microsoft.Storage/storageAccounts/nopublicacct";
        String container = account + "/blobServices/default/containers/";
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"allowBlobPublicAccess\":false}}")
            .when().put(account + API).then().statusCode(200);

        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Blob\"}}")
            .when().put(container + "refused" + API).then().statusCode(409)
            .body("error.code", equalTo("PublicAccessNotPermitted"));
        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"None\"}}")
            .when().put(container + "private" + API).then().statusCode(201);
        given().header("x-ms-blob-public-access", "blob")
            .when().put("/nopublicacct/dataplane?restype=container").then().statusCode(409)
            .header("x-ms-error-code", "PublicAccessNotPermitted");
        given().header("x-ms-blob-public-access", "container")
            .when().put("/nopublicacct/private?restype=container&comp=acl").then().statusCode(409)
            .header("x-ms-error-code", "PublicAccessNotPermitted");

        given().contentType("application/json").body("{\"properties\":{\"allowBlobPublicAccess\":true}}")
            .when().patch(account + API).then().statusCode(200);
        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Container\"}}")
            .when().patch(container + "private" + API).then().statusCode(200)
            .body("properties.publicAccess", equalTo("Container"));
        given().when().get("/nopublicacct/private?restype=container").then().statusCode(200)
            .header("x-ms-blob-public-access", "container");

        given().when().delete(account + API).then().statusCode(200);
    }

    /** Azure deletes all of an account's data with it (live probe 2026-12-13), and only that account's. */
    @Test
    void deletingAnAccountDeletesItsQueuesAndTablesButNotAnotherAccounts() {
        String base = "/subscriptions/sub-children/resourceGroups/rg-children/providers/Microsoft.Storage/storageAccounts/";
        for (String name : new String[] {"wipeacct", "wipeacct2"}) {
            given().contentType("application/json").body("{\"location\":\"eastus\"}")
                .when().put(base + name + API).then().statusCode(200);
            given().when().put("/" + name + "-queue/jobs").then().statusCode(201);
            given().contentType("application/xml").body("<QueueMessage><MessageText>m</MessageText></QueueMessage>")
                .when().post("/" + name + "-queue/jobs/messages").then().statusCode(201);
            given().contentType("application/json").body("{\"TableName\":\"rows\"}")
                .when().post("/" + name + "-table/Tables").then().statusCode(201);
            given().contentType("application/json").body("{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}")
                .when().post("/" + name + "-table/rows").then().statusCode(201);
        }

        given().when().delete(base + "wipeacct" + API).then().statusCode(200);

        given().when().get("/wipeacct-queue/jobs?comp=metadata").then().statusCode(404);
        given().when().get("/wipeacct-table/rows(PartitionKey='p',RowKey='r')").then().statusCode(404);
        given().when().get("/wipeacct-table/Tables").then().statusCode(200).body("value.size()", equalTo(0));
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(base + "wipeacct" + API).then().statusCode(200);
        given().contentType("application/json").body("{\"TableName\":\"rows\"}")
            .when().post("/wipeacct-table/Tables").then().statusCode(201);
        given().when().get("/wipeacct-table/rows()").then().statusCode(200).body("value.size()", equalTo(0));
        given().when().put("/wipeacct-queue/jobs").then().statusCode(201);
        given().when().get("/wipeacct-queue/jobs/messages").then().statusCode(200)
            .body(not(containsString("<MessageText>")));

        given().when().get("/wipeacct2-queue/jobs/messages?peekonly=true").then().statusCode(200)
            .body(containsString("<MessageText>m</MessageText>"));
        given().when().get("/wipeacct2-table/rows(PartitionKey='p',RowKey='r')").then().statusCode(200);

        given().when().delete(base + "wipeacct" + API).then().statusCode(200);
        given().when().delete(base + "wipeacct2" + API).then().statusCode(200);
    }

    @Test
    void aQueueAnswersTheSpecsStatusesAndItsDeleteReachesTheDataPlane() {
        String queue = ACCOUNT + "/queueServices/default/queues/";

        given().when().get(queue + "never" + API).then().statusCode(404)
            .body("error.code", equalTo("QueueNotFound"));

        given().contentType("application/json").body("{}")
            .when().put(queue + "jobs" + API).then().statusCode(200).body("name", equalTo("jobs"));
        given().contentType("application/json").body("{}")
            .when().put(queue + "jobs" + API).then().statusCode(200);
        given().when().get(queue + "jobs" + API).then().statusCode(200);
        given().when().get("/childacct-queue/jobs?comp=metadata").then().statusCode(200);

        given().when().delete(queue + "jobs" + API).then().statusCode(204);
        given().when().get(queue + "jobs" + API).then().statusCode(404);
        given().when().get("/childacct-queue/jobs?comp=metadata").then().statusCode(404);
        given().when().delete(queue + "jobs" + API).then().statusCode(204);
    }

    @Test
    void anArmDeleteTakesTheContainersBlobsAndTheQueuesMessagesWithIt() {
        String container = ACCOUNT + "/blobServices/default/containers/withblobs";
        given().contentType("application/json").body("{}").when().put(container + API).then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("kept?")
            .when().put("/childacct/withblobs/old.txt").then().statusCode(201);
        given().when().delete(container + API).then().statusCode(200);
        given().contentType("application/json").body("{}").when().put(container + API).then().statusCode(201);
        given().when().get("/childacct/withblobs/old.txt").then().statusCode(404);

        String queue = ACCOUNT + "/queueServices/default/queues/withmessages";
        given().contentType("application/json").body("{}").when().put(queue + API).then().statusCode(200);
        given().body("<QueueMessage><MessageText>kept?</MessageText></QueueMessage>")
            .when().post("/childacct-queue/withmessages/messages").then().statusCode(201);
        given().when().delete(queue + API).then().statusCode(204);
        given().contentType("application/json").body("{}").when().put(queue + API).then().statusCode(200);
        given().when().get("/childacct-queue/withmessages/messages?peekonly=true").then().statusCode(200)
            .body(not(containsString("kept?")));
    }

    /**
     * Azure deletes all of a deleted account's data, so an account delete takes every container and its blobs with
     * it, a leased one too, with strict storage access off as well as on. A new account of the same name starts empty.
     */
    @Test
    void deletingTheAccountDeletesItsContainersAndTheirBlobs() {
        String account = "/subscriptions/sub-children/resourceGroups/rg-children"
            + "/providers/Microsoft.Storage/storageAccounts/wipedacct";
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(account + API).then().statusCode(200);
        given().header("x-ms-blob-public-access", "blob")
            .when().put("/wipedacct/public?restype=container").then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("kept?")
            .when().put("/wipedacct/public/old.txt").then().statusCode(201);
        given().when().put("/wipedacct/leased?restype=container").then().statusCode(201);
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
            .when().put("/wipedacct/leased?restype=container&comp=lease").then().statusCode(201);

        given().when().delete(account + API).then().statusCode(200);

        given().when().get("/wipedacct/public?restype=container").then().statusCode(404)
            .header("x-ms-error-code", "ContainerNotFound");
        given().when().get("/wipedacct/leased?restype=container").then().statusCode(404)
            .header("x-ms-error-code", "ContainerNotFound");

        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(account + API).then().statusCode(200);
        given().when().get(account + "/blobServices/default/containers" + API).then().statusCode(200)
            .body("value.size()", equalTo(0));
        given().when().put("/wipedacct/public?restype=container").then().statusCode(201);
        given().when().get("/wipedacct/public/old.txt").then().statusCode(404);
        given().when().get("/wipedacct/public?restype=container").then().statusCode(200)
            .header("x-ms-blob-public-access", nullValue());

        given().when().delete(account + API).then().statusCode(200);
    }

    /** The CORS rules are the account's data, so deleting the account drops them; a same-named account starts bare. */
    @Test
    void deletingTheAccountDeletesItsBlobServiceCorsRules() {
        String account = "/subscriptions/sub-children/resourceGroups/rg-children"
            + "/providers/Microsoft.Storage/storageAccounts/corsacct";
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(account + API).then().statusCode(200);
        given().contentType("application/xml")
            .body("<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>http://app.test</AllowedOrigins>"
                + "<AllowedMethods>GET</AllowedMethods><AllowedHeaders>*</AllowedHeaders>"
                + "<ExposedHeaders>*</ExposedHeaders><MaxAgeInSeconds>5</MaxAgeInSeconds></CorsRule></Cors>"
                + "</StorageServiceProperties>")
            .when().put("/corsacct?restype=service&comp=properties").then().statusCode(202);
        given().when().get("/corsacct?restype=service&comp=properties").then().statusCode(200)
            .body(containsString("<CorsRule>"));

        given().when().delete(account + API).then().statusCode(200);

        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(account + API).then().statusCode(200);
        given().when().get("/corsacct?restype=service&comp=properties").then().statusCode(200)
            .body(containsString("<Cors/>"))
            .body(not(containsString("CorsRule")));

        given().when().delete(account + API).then().statusCode(200);
    }
}
