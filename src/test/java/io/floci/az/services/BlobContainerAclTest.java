package io.floci.az.services;

import io.floci.az.testing.StorageSigning;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/** Get and Set Container ACL, and service SAS tokens that name one of the container's stored access policies. */
@QuarkusTest
class BlobContainerAclTest {

    private static final String KEY =
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";
    private static final String CONTAINER = "acl-c";
    private static final String BASE = "/devstoreaccount1/" + CONTAINER;
    private static final String ACL = BASE + "?restype=container&comp=acl";
    private static final String VERSION = "2020-12-06";
    private static final String ARM_CONTAINERS = "/subscriptions/sub-acl/resourceGroups/rg-acl"
            + "/providers/Microsoft.Storage/storageAccounts/devstoreaccount1/blobServices/default/containers/";
    private static final String ARM_API = "?api-version=2023-01-01";

    @BeforeEach
    void setup() {
        given().post("/_admin/reset").then().statusCode(204);
        given().put(BASE + "?restype=container").then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("original")
                .put(BASE + "/file").then().statusCode(201);
    }

    @Test
    void setAclThenGetReturnsTheLevelAndThePolicies() {
        given().header("x-ms-blob-public-access", "blob").body(policies(policy("p1", "r", future())))
                .put(ACL).then().statusCode(200).header("ETag", not(nullValue()));

        given().get(ACL).then().statusCode(200)
                .header("x-ms-blob-public-access", "blob")
                .body(containsString("<Id>p1</Id>"))
                .body(containsString("<Permission>r</Permission>"));
        given().get(BASE + "?restype=container").then().statusCode(200)
                .header("x-ms-blob-public-access", "blob");
    }

    @Test
    void setAclWithoutTheHeaderMakesTheContainerPrivateAndAnEmptyBodyClearsThePolicies() {
        given().header("x-ms-blob-public-access", "container").body(policies(policy("p1", "r", future())))
                .put(ACL).then().statusCode(200);

        given().put(ACL).then().statusCode(200);

        given().get(ACL).then().statusCode(200)
                .header("x-ms-blob-public-access", nullValue())
                .body(not(containsString("<Id>")));
    }

    @Test
    void listContainersReportsEachPublicLevelAndLeavesItOutForAPrivateContainer() {
        given().header("x-ms-blob-public-access", "container").put(ACL).then().statusCode(200);
        given().header("x-ms-blob-public-access", "blob")
                .put("/devstoreaccount1/acl-blob?restype=container").then().statusCode(201);
        given().put("/devstoreaccount1/acl-private?restype=container").then().statusCode(201);

        given().get("/devstoreaccount1?comp=list").then().statusCode(200)
                .body(matchesPattern(publicAccessOf(CONTAINER, "container")))
                .body(matchesPattern(publicAccessOf("acl-blob", "blob")))
                .body(not(matchesPattern("(?s).*<Name>acl-private</Name><Properties>(?:(?!</Properties>).)*<PublicAccess.*")))
                .body(containsString("<Name>acl-private</Name>"));
    }

    @Test
    void aLevelSetOnTheDataPlaneShowsInTheArmContainer() {
        given().header("x-ms-blob-public-access", "container").put(ACL).then().statusCode(200);

        given().get(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(200)
                .body("properties.publicAccess", equalTo("Container"));

        given().put(ACL).then().statusCode(200);

        given().get(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(200)
                .body("properties.publicAccess", equalTo("None"));
    }

    @Test
    void anArmPatchSetsTheLevelAndKeepsTheStoredPolicies() {
        given().body(policies(policy("p1", "r", future()))).put(ACL).then().statusCode(200);

        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Blob\"}}")
                .patch(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(200)
                .body("properties.publicAccess", equalTo("Blob"));

        given().get(ACL).then().statusCode(200)
                .header("x-ms-blob-public-access", "blob")
                .body(containsString("<Id>p1</Id>"));
        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Blob\"}}")
                .patch(ARM_CONTAINERS + "missing" + ARM_API).then().statusCode(404);
        given().contentType("application/json").body("{\"properties\":{\"publicAccess\":\"Everyone\"}}")
                .put(ARM_CONTAINERS + CONTAINER + ARM_API).then().statusCode(400);
    }

    @Test
    void createContainerRefusesAPublicAccessValueThatNamesNoLevel() {
        for (String value : new String[] {"off", "foo"}) {
            String name = "acl-bad-" + value;
            given().header("x-ms-blob-public-access", value)
                    .put("/devstoreaccount1/" + name + "?restype=container").then().statusCode(400)
                    .header("x-ms-error-code", "InvalidHeaderValue")
                    .body(containsString("<Code>InvalidHeaderValue</Code>"))
                    .body(containsString("<HeaderName>x-ms-blob-public-access</HeaderName>"))
                    .body(containsString("<HeaderValue>" + value + "</HeaderValue>"));

            given().get("/devstoreaccount1/" + name + "?restype=container").then().statusCode(404);
        }
    }

    @Test
    void setAclRefusesAPublicAccessValueThatNamesNoLevelAndKeepsTheLevel() {
        given().header("x-ms-blob-public-access", "container").body(policies(policy("p1", "r", future())))
                .put(ACL).then().statusCode(200);

        given().header("x-ms-blob-public-access", "foo").body(policies(""))
                .put(ACL).then().statusCode(400)
                .header("x-ms-error-code", "InvalidHeaderValue")
                .body(containsString("<HeaderName>x-ms-blob-public-access</HeaderName>"))
                .body(containsString("<HeaderValue>foo</HeaderValue>"));

        given().get(ACL).then().statusCode(200)
                .header("x-ms-blob-public-access", "container")
                .body(containsString("<Id>p1</Id>"));
    }

    /**
     * A live probe against Azure on 2026-12-13, on an account that allows public access: Create Container with an
     * empty or blank {@code x-ms-blob-public-access} answered 201 and left the container private.
     */
    @Test
    void createContainerTakesAnEmptyOrBlankPublicAccessValueAsPrivate() {
        String[][] cases = {{"acl-empty", ""}, {"acl-blank", "   "}};
        for (String[] entry : cases) {
            String path = "/devstoreaccount1/" + entry[0] + "?restype=container";
            given().header("x-ms-blob-public-access", entry[1]).put(path).then().statusCode(201);

            given().get("/devstoreaccount1/" + entry[0] + "?restype=container&comp=acl").then().statusCode(200)
                    .header("x-ms-blob-public-access", nullValue());
        }
    }

    /**
     * A live probe against Azure on 2026-12-13, on an account that allows public access: Set Container ACL with an
     * empty or blank {@code x-ms-blob-public-access} on a container at level {@code container} answered 200 and made
     * it private.
     */
    @Test
    void setAclWithAnEmptyOrBlankPublicAccessValueMakesTheContainerPrivate() {
        for (String value : new String[] {"", "   "}) {
            given().header("x-ms-blob-public-access", "container").put(ACL).then().statusCode(200);

            given().header("x-ms-blob-public-access", value).put(ACL).then().statusCode(200);

            given().get(ACL).then().statusCode(200)
                    .header("x-ms-blob-public-access", nullValue());
        }
    }

    @Test
    void setAclChangesTheContainerETag() {
        String before = given().get(BASE + "?restype=container").then().extract().header("ETag");

        String after = given().body(policies(policy("p1", "r", future())))
                .put(ACL).then().statusCode(200).extract().header("ETag");

        given().get(BASE + "?restype=container").then().header("ETag", equalTo(after));
        given().get(ACL).then().header("ETag", not(equalTo(before)));
    }

    @Test
    void aBadAclBodyIsRefused() {
        given().body("<NotSignedIdentifiers/>").put(ACL).then().statusCode(400)
                .header("x-ms-error-code", "InvalidXmlDocument");
        StringBuilder six = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            six.append(policy("p" + i, "r", future()));
        }
        given().body(policies(six.toString())).put(ACL).then().statusCode(400);
        given().body(policies(policy("p1", "q", future()))).put(ACL).then().statusCode(400);
    }

    @Test
    void aclOfAMissingContainerIsNotFound() {
        given().get("/devstoreaccount1/missing?restype=container&comp=acl").then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
        given().put("/devstoreaccount1/missing?restype=container&comp=acl").then().statusCode(404);
    }

    @Test
    void aServiceSasCannotReadOrChangeTheAcl() throws Exception {
        Map<String, String> sas = sas("rwl", "c", null, Map.of());
        given().queryParams(sas).get(ACL).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure");
        given().queryParams(sas).put(ACL).then().statusCode(403);
    }

    /**
     * Learn's Get and Set Container ACL pages take Microsoft Entra ID or Shared Key only, not an account SAS. A live
     * probe against Azure on 2026-12-13 answered an account SAS there, even {@code ss=b srt=c sp=rwdl}, with
     * AuthorizationPermissionMismatch.
     */
    @Test
    void anAccountSasCannotReadOrChangeTheAcl() {
        Map<String, String> sas = StorageSigning.accountSas("b", "sco", "rwdlacup").query();
        given().queryParams(sas).get(ACL).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch")
                .body(containsString("This request is not authorized to perform this operation using this "
                        + "permission."));
        given().queryParams(sas).put(ACL).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
        Map<String, String> containerOnly = StorageSigning.accountSas("b", "c", "rwdl").query();
        given().queryParams(containerOnly).get(ACL).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().queryParams(containerOnly).put(ACL).then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().queryParams(sas).get(BASE + "?restype=container&comp=metadata").then().statusCode(200);
    }

    @Test
    void aSasNamingAStoredPolicyGetsThePolicyPermissions() throws Exception {
        given().body(policies(policy("p1", "r", future()))).put(ACL).then().statusCode(200);
        Map<String, String> sas = sas(null, "c", null, Map.of("si", "p1"));

        given().queryParams(sas).get(BASE + "/file").then().statusCode(200).body(equalTo("original"));
        given().queryParams(sas).header("x-ms-blob-type", "BlockBlob").body("x")
                .put(BASE + "/other").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
    }

    @Test
    void aPolicyWithoutFieldsLeavesThemToTheSas() throws Exception {
        given().body(policies("<SignedIdentifier><Id>p1</Id></SignedIdentifier>")).put(ACL).then().statusCode(200);

        given().queryParams(sas("r", "b", "file", Map.of("si", "p1", "se", future())))
                .get(BASE + "/file").then().statusCode(200);
    }

    @Test
    void removingThePolicyRevokesTheSas() throws Exception {
        given().body(policies(policy("p1", "r", future()))).put(ACL).then().statusCode(200);
        Map<String, String> sas = sas(null, "c", null, Map.of("si", "p1"));
        given().queryParams(sas).get(BASE + "/file").then().statusCode(200);

        given().body(policies(policy("p2", "r", future()))).put(ACL).then().statusCode(200);

        given().queryParams(sas).get(BASE + "/file").then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void aSasNamingAnUnknownPolicyIsRefused() throws Exception {
        given().queryParams(sas(null, "c", null, Map.of("si", "nope"))).get(BASE + "/file")
                .then().statusCode(403).header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void aSasThatRepeatsAPolicyFieldIsRefused() throws Exception {
        given().body(policies(policy("p1", "r", future()))).put(ACL).then().statusCode(200);

        given().queryParams(sas("r", "c", null, Map.of("si", "p1"))).get(BASE + "/file")
                .then().statusCode(403).header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void anExpiredPolicyRefusesTheSas() throws Exception {
        String past = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
        given().body(policies(policy("p1", "r", past))).put(ACL).then().statusCode(200);

        given().queryParams(sas(null, "c", null, Map.of("si", "p1"))).get(BASE + "/file")
                .then().statusCode(403).header("x-ms-error-code", "AuthenticationFailed");
    }

    @Test
    void aStoredPolicySasWithABadSignatureIsRefused() throws Exception {
        given().body(policies(policy("p1", "r", future()))).put(ACL).then().statusCode(200);
        Map<String, String> sas = new LinkedHashMap<>(sas(null, "c", null, Map.of("si", "p1")));
        sas.put("sig", Base64.getEncoder().encodeToString(new byte[32]));

        given().queryParams(sas).get(BASE + "/file").then().statusCode(403)
                .header("x-ms-error-code", "AuthenticationFailed");
    }

    /** A List Containers body in which {@code name}'s properties hold {@code level} as its public access. */
    private static String publicAccessOf(String name, String level) {
        return "(?s).*<Name>" + name + "</Name><Properties>(?:(?!</Properties>).)*<PublicAccess>" + level
                + "</PublicAccess>.*";
    }

    private static String policies(String entries) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers>" + entries + "</SignedIdentifiers>";
    }

    private static String policy(String id, String permission, String expiry) {
        return "<SignedIdentifier><Id>" + id + "</Id><AccessPolicy><Expiry>" + expiry + "</Expiry><Permission>"
                + permission + "</Permission></AccessPolicy></SignedIdentifier>";
    }

    private static String future() {
        return Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /**
     * A service SAS (2020-12-06 layout) for the test container. {@code permissions} null leaves {@code sp} out, and
     * {@code extra} may add {@code si} and {@code se}; without {@code si} the SAS gets an expiry of its own.
     */
    private static Map<String, String> sas(String permissions, String resource, String path,
                                           Map<String, String> extra) throws Exception {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("sv", VERSION);
        query.put("sr", resource);
        if (permissions != null) {
            query.put("sp", permissions);
        }
        if (!extra.containsKey("si")) {
            query.put("se", future());
        }
        query.putAll(extra);
        String canonical = "/blob/devstoreaccount1/" + CONTAINER + (path == null ? "" : "/" + path);
        String fields = String.join("\n", query.getOrDefault("sp", ""), "", query.getOrDefault("se", ""), canonical,
                query.getOrDefault("si", ""), "", "", VERSION, resource, "", "", "", "", "", "", "");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.getDecoder().decode(KEY), "HmacSHA256"));
        query.put("sig", Base64.getEncoder().encodeToString(mac.doFinal(fields.getBytes(StandardCharsets.UTF_8))));
        return query;
    }
}
