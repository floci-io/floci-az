package io.floci.az.services;

import io.floci.az.testing.StrictStorageAccessProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

import static io.floci.az.testing.StorageSigning.ACCOUNT;
import static io.floci.az.testing.StorageSigning.DEV_KEY;
import static io.floci.az.testing.StorageSigning.OTHER_KEY;
import static io.floci.az.testing.StorageSigning.hmac;
import static io.floci.az.testing.StorageSigning.tokenFor;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.Matchers.nullValue;

/**
 * {@code parity-overrides.strict-storage-access} for the Table service: every request needs a credential the
 * account's keys or the emulator's Entra signed, and a table service SAS only reaches what it grants.
 */
@QuarkusTest
@TestProfile(StrictStorageAccessProfile.class)
class TableStrictAuthTest {

    private static final Matcher<String> CHALLENGE = matchesPattern(
            "Bearer authorization_uri=http://[^ ]+/00000000-0000-0000-0000-000000000002/oauth2/authorize "
                    + "resource_id=https://storage\\.azure\\.com");

    private static final String BASE = "/" + ACCOUNT + "-table";
    private static final String VERSION = "2019-02-02";
    private static final String JSON = "application/json";

    @BeforeEach
    void reset() {
        given().post("/_admin/reset").then().statusCode(204);
    }

    /** A table SAS takes only {@code r}, {@code a}, {@code u} and {@code d}; another letter fails authentication. */
    @Test
    void aTableSasWithALetterItDoesNotTakeFailsAuthentication() {
        createTable("letters");
        given().queryParams(serviceSas("letters", "rx", Map.of())).get(BASE + "/letters()")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(serviceSas("letters", "r", Map.of())).get(BASE + "/letters()").then().statusCode(200);
    }

    /** Live probe 2026-12-13: Azure answers an anonymous table request 401 with its Bearer challenge. */
    @Test
    void anonymousRequestsAreRefused() {
        createTable("anon");

        given().contentType(JSON).body("{\"TableName\":\"anon2\"}").post(BASE + "/Tables")
                .then().statusCode(401).header("WWW-Authenticate", startsWith("Bearer authorization_uri="))
                .body(containsString("NoAuthenticationInformation"));
        given().contentType(JSON).body("{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}").post(BASE + "/anon")
                .then().statusCode(401).body(containsString("NoAuthenticationInformation"));
        given().get(BASE + "/anon").then().statusCode(401).body(containsString("NoAuthenticationInformation"))
                .header("x-ms-request-id", not(emptyOrNullString()));
    }

    @Test
    void sharedKeyCreatesInsertsAndQueries() {
        createTable("keyed");
        insert("keyed", "p", "r");

        signed("GET", "keyed", null, null, DEV_KEY).get(BASE + "/keyed")
                .then().statusCode(200).body(containsString("\"RowKey\":\"r\""));
    }

    @Test
    void aTableWhoseNameStartsWithTablesIsAnOrdinaryTable() {
        createTable("TablesArchive");
        insert("TablesArchive", "p", "r");

        signed("GET", "TablesArchive", null, null, DEV_KEY).get(BASE + "/TablesArchive")
                .then().statusCode(200).body(containsString("\"RowKey\":\"r\""));
        // The SDKs sign the lowercase table name, as the canonical resource has it.
        given().queryParams(serviceSas("tablesarchive", "r", Map.of())).get(BASE + "/TablesArchive")
                .then().statusCode(200).body(containsString("\"RowKey\":\"r\""));
        given().queryParams(serviceSas("tablesarchive", "d", Map.of())).header("If-Match", "*")
                .delete(BASE + "/TablesArchive(PartitionKey='p',RowKey='r')").then().statusCode(204);
        signed("DELETE", "Tables%28%27TablesArchive%27%29", null, null, DEV_KEY)
                .delete(BASE + "/Tables('TablesArchive')").then().statusCode(204);
    }

    @Test
    void aSharedKeyFromTheWrongKeyIsRefused() {
        signed("POST", "Tables", JSON, "{\"TableName\":\"wrong\"}", OTHER_KEY).post(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        signed("GET", "Tables", null, null, OTHER_KEY).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aServiceSasGrantsOnlyItsPermissions() {
        createTable("adds");
        Map<String, String> sas = serviceSas("adds", "a", Map.of());

        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}")
                .post(BASE + "/adds").then().statusCode(201);
        given().queryParams(sas).get(BASE + "/adds")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        // Insert Or Replace may create the entity: it needs a and u.
        given().queryParams(sas).contentType(JSON).body("{\"v\":1}")
                .put(BASE + "/adds(PartitionKey='p',RowKey='x')")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(sas).get(BASE + "/Tables").then().statusCode(403)
                .body(containsString("AuthorizationFailure"));
    }

    @Test
    void aTunnelledMethodNeedsThePermissionOfTheMethodItCarries() {
        createTable("tunnel");
        insert("tunnel", "p", "r");
        String entity = BASE + "/tunnel(PartitionKey='p',RowKey='r')";

        given().queryParams(serviceSas("tunnel", "a", Map.of())).header("X-HTTP-Method", "MERGE")
                .header("If-Match", "*").contentType(JSON).body("{\"v\":1}").post(entity)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(serviceSas("tunnel", "u", Map.of())).header("X-HTTP-Method", "MERGE")
                .header("If-Match", "*").contentType(JSON).body("{\"v\":1}").post(entity)
                .then().statusCode(204);
        // As a plain POST this would pass with a and u; the DELETE it carries needs d.
        given().queryParams(serviceSas("tunnel", "au", Map.of())).header("X-HTTP-Method", "DELETE")
                .header("If-Match", "*").post(entity)
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(serviceSas("tunnel", "d", Map.of())).header("X-HTTP-Method", "DELETE")
                .header("If-Match", "*").post(entity).then().statusCode(204);
    }

    @Test
    void aServiceSasForOneTableCannotReadAnother() {
        createTable("tablea");
        createTable("tableb");

        given().queryParams(serviceSas("tablea", "r", Map.of())).get(BASE + "/tableb")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(serviceSas("tablea", "r", Map.of())).get(BASE + "/TableA").then().statusCode(200);
    }

    /**
     * Learn's "Create a service SAS": before 2015-04-05 the string to sign has no signed IP or protocol, and before
     * 2015-02-21 the canonicalized resource has no {@code /table} service name. The key range fields are always
     * there.
     */
    @Test
    void aServiceSasIsCheckedAgainstTheStringToSignOfItsVersion() {
        createTable("oldtbl");
        insert("oldtbl", "p", "r");
        String unprefixed = "/" + ACCOUNT + "/oldtbl";
        String prefixed = "/table/" + ACCOUNT + "/oldtbl";

        given().queryParams(versionedServiceSas("oldtbl", "2012-02-12", unprefixed, false, DEV_KEY))
                .get(BASE + "/oldtbl").then().statusCode(200).body(containsString("\"RowKey\":\"r\""));
        given().queryParams(versionedServiceSas("oldtbl", "2013-08-15", unprefixed, false, DEV_KEY))
                .get(BASE + "/oldtbl").then().statusCode(200).body(containsString("\"RowKey\":\"r\""));
        given().queryParams(versionedServiceSas("oldtbl", "2015-02-21", prefixed, false, DEV_KEY))
                .get(BASE + "/oldtbl").then().statusCode(200).body(containsString("\"RowKey\":\"r\""));
        given().queryParams(versionedServiceSas("oldtbl", VERSION, prefixed, true, DEV_KEY))
                .get(BASE + "/oldtbl").then().statusCode(200).body(containsString("\"RowKey\":\"r\""));
    }

    @Test
    void anOldVersionServiceSasWithTheWrongSignatureIsRefused() {
        createTable("oldbad");
        given().queryParams(versionedServiceSas("oldbad", "2013-08-15", "/" + ACCOUNT + "/oldbad", false, OTHER_KEY))
                .get(BASE + "/oldbad").then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(versionedServiceSas("oldbad", "2013-08-15", "/table/" + ACCOUNT + "/oldbad", true,
                        DEV_KEY))
                .get(BASE + "/oldbad").then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aServiceSasWithAVersionTableSasNeverHadIsRefused() {
        createTable("noversion");
        given().queryParams(versionedServiceSas("noversion", "2011-08-18", "/" + ACCOUNT + "/noversion", false,
                        DEV_KEY))
                .get(BASE + "/noversion").then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(versionedServiceSas("noversion", "latest", "/table/" + ACCOUNT + "/noversion", true,
                        DEV_KEY))
                .get(BASE + "/noversion").then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aTamperedServiceSasIsRefused() {
        createTable("tamper");
        Map<String, String> sas = new HashMap<>(serviceSas("tamper", "r", Map.of()));
        sas.put("sp", "raud");

        given().queryParams(sas).get(BASE + "/tamper")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aStoredPolicyGrantsUntilItIsRemoved() {
        createTable("policy");
        String expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
        setAcl("policy", "<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers><SignedIdentifier>"
                + "<Id>p1</Id><AccessPolicy><Expiry>" + expiry + "</Expiry><Permission>a</Permission>"
                + "</AccessPolicy></SignedIdentifier></SignedIdentifiers>");
        Map<String, String> sas = storedPolicySas("policy", "p1");

        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"p\",\"RowKey\":\"1\"}")
                .post(BASE + "/policy").then().statusCode(201);

        setAcl("policy", "<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers></SignedIdentifiers>");
        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"p\",\"RowKey\":\"2\"}")
                .post(BASE + "/policy").then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void aKeyRangeLimitsPointOperationsAndInserts() {
        createTable("ranged");
        insert("ranged", "a", "1");
        insert("ranged", "z", "1");
        Map<String, String> sas = serviceSas("ranged", "ra", Map.of("spk", "a", "epk", "b"));

        given().queryParams(sas).get(BASE + "/ranged(PartitionKey='a',RowKey='1')").then().statusCode(200);
        given().queryParams(sas).get(BASE + "/ranged(PartitionKey='z',RowKey='1')")
                .then().statusCode(404).body(containsString("ResourceNotFound"));
        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"b\",\"RowKey\":\"2\"}")
                .post(BASE + "/ranged").then().statusCode(201);
        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"c\",\"RowKey\":\"2\"}")
                .post(BASE + "/ranged").then().statusCode(403).body(containsString("AuthorizationFailure"));
    }

    /**
     * Azure answers a point read outside the key range as a missing entity: the .NET Tables live recording
     * ValidateSasCredentialsWithRowKeyAndPartitionKeyRanges gets 404 ResourceNotFound for an entity that Shared Key
     * reads with 200. Status, headers and body match a read of an entity that does not exist.
     */
    @Test
    void aPointReadOutsideTheKeyRangeLooksLikeAMissingEntity() {
        createTable("rangeread");
        insert("rangeread", "p", "02");
        Map<String, String> sas = serviceSas("rangeread", "r",
                Map.of("spk", "p", "srk", "01", "epk", "p", "erk", "01"));

        given().queryParams(serviceSas("rangeread", "r", Map.of()))
                .get(BASE + "/rangeread(PartitionKey='p',RowKey='02')").then().statusCode(200);
        Response outside = given().queryParams(sas)
                .get(BASE + "/rangeread(PartitionKey='p',RowKey='02')");
        Response missing = given().queryParams(sas)
                .get(BASE + "/rangeread(PartitionKey='p',RowKey='01')");

        missing.then().statusCode(404).body("'odata.error'.code", equalTo("ResourceNotFound"));
        outside.then().statusCode(missing.statusCode())
                .contentType(equalTo(missing.contentType()))
                .header("x-ms-error-code", equalTo(missing.header("x-ms-error-code")))
                .header("DataServiceVersion", equalTo(missing.header("DataServiceVersion")))
                .body("'odata.error'.code", equalTo("ResourceNotFound"))
                .body("'odata.error'.message.value", equalTo(missing.<String>path("'odata.error'.message.value")));
    }

    @Test
    void aWriteOutsideTheKeyRangeIsStillRefused() {
        createTable("rangewrite");
        insert("rangewrite", "z", "1");
        Map<String, String> sas = serviceSas("rangewrite", "raud", Map.of("spk", "a", "epk", "b"));

        given().queryParams(sas).contentType(JSON).header("If-Match", "*")
                .body("{\"PartitionKey\":\"z\",\"RowKey\":\"1\"}")
                .put(BASE + "/rangewrite(PartitionKey='z',RowKey='1')")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(sas).header("If-Match", "*")
                .delete(BASE + "/rangewrite(PartitionKey='z',RowKey='1')")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(sas).contentType(JSON).header("If-Match", "*")
                .body("{\"PartitionKey\":\"a\",\"RowKey\":\"1\",\"v\":\"merged\"}")
                .request("MERGE", BASE + "/rangewrite(PartitionKey='z',RowKey='1')")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(sas).contentType(JSON)
                .body("{\"PartitionKey\":\"a\",\"RowKey\":\"1\",\"v\":\"upserted\"}")
                .put(BASE + "/rangewrite(PartitionKey='y',RowKey='1')")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(sas).contentType(JSON)
                .body("{\"PartitionKey\":\"x\",\"RowKey\":\"9\",\"v\":\"upserted\"}")
                .put(BASE + "/rangewrite")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));

        signed("GET", "rangewrite", null, null, DEV_KEY).get(BASE + "/rangewrite")
                .then().statusCode(200)
                .body("value.size()", equalTo(1))
                .body("value[0].PartitionKey", equalTo("z"))
                .body(not(containsString("merged")))
                .body(not(containsString("upserted")));
    }

    /**
     * Probed live on 2026-12-13: Update Entity at a path inside the key range with a body naming keys outside it
     * answers 204, ignores the body's keys and keeps the entity at the path's keys. Merge follows the same rule. Only
     * Insert Entity, whose keys come from the body, is refused for body keys outside the range.
     */
    @Test
    void anUpdateOrMergeInsideTheKeyRangeKeepsThePathKeysWhateverTheBodyNames() {
        createTable("pathkeys");
        insert("pathkeys", "c", "1");
        Map<String, String> sas = serviceSas("pathkeys", "raud",
                Map.of("spk", "b", "srk", "5", "epk", "d", "erk", "5"));

        given().queryParams(sas).contentType(JSON).header("If-Match", "*")
                .body("{\"PartitionKey\":\"x\",\"RowKey\":\"1\",\"v\":\"put\"}")
                .put(BASE + "/pathkeys(PartitionKey='c',RowKey='1')")
                .then().statusCode(204);
        given().queryParams(sas).contentType(JSON).header("If-Match", "*")
                .body("{\"PartitionKey\":\"x\",\"RowKey\":\"1\",\"w\":\"merged\"}")
                .request("MERGE", BASE + "/pathkeys(PartitionKey='c',RowKey='1')")
                .then().statusCode(204);
        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"x\",\"RowKey\":\"2\"}")
                .post(BASE + "/pathkeys").then().statusCode(403).body(containsString("AuthorizationFailure"));

        signed("GET", "pathkeys", null, null, DEV_KEY).get(BASE + "/pathkeys")
                .then().statusCode(200)
                .body("value.size()", equalTo(1))
                .body("value[0].PartitionKey", equalTo("c"))
                .body("value[0].RowKey", equalTo("1"))
                .body("value[0].v", equalTo("put"))
                .body("value[0].w", equalTo("merged"));
    }

    /**
     * Probed live on 2026-12-13 with a ranged SAS: on a table that does not exist, writes inside and outside the
     * range and point reads all answer 404 TableNotFound, so the table lookup comes before the key range check.
     */
    @Test
    void aWriteOutsideTheKeyRangeOnAMissingTableIsNotFound() {
        Map<String, String> ranged = serviceSas("ghost", "raud",
                Map.of("spk", "b", "srk", "5", "epk", "d", "erk", "5"));

        given().queryParams(ranged).contentType(JSON).body("{\"PartitionKey\":\"x\",\"RowKey\":\"2\"}")
                .post(BASE + "/ghost").then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(ranged).contentType(JSON).body("{\"PartitionKey\":\"c\",\"RowKey\":\"2\"}")
                .post(BASE + "/ghost").then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(ranged).header("If-Match", "*")
                .delete(BASE + "/ghost(PartitionKey='x',RowKey='1')")
                .then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(ranged).contentType(JSON).header("If-Match", "*")
                .body("{\"PartitionKey\":\"x\",\"RowKey\":\"1\"}")
                .put(BASE + "/ghost(PartitionKey='x',RowKey='1')")
                .then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(ranged).contentType(JSON).header("If-Match", "*")
                .body("{\"v\":\"merged\"}")
                .request("MERGE", BASE + "/ghost(PartitionKey='x',RowKey='1')")
                .then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(ranged).get(BASE + "/ghost(PartitionKey='x',RowKey='1')")
                .then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(ranged).get(BASE + "/ghost(PartitionKey='b',RowKey='5')")
                .then().statusCode(404).body(containsString("TableNotFound"));
    }

    @Test
    void aStartRowKeyWithoutAStartPartitionKeyIsRefused() {
        createTable("startrow");
        insert("startrow", "a", "5");
        Map<String, String> sas = serviceSas("startrow", "r", Map.of("srk", "1"));

        given().queryParams(sas).get(BASE + "/startrow(PartitionKey='a',RowKey='5')")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(sas).get(BASE + "/startrow")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void anEndRowKeyWithoutAnEndPartitionKeyIsRefused() {
        createTable("endrow");
        insert("endrow", "a", "5");
        Map<String, String> sas = serviceSas("endrow", "r", Map.of("spk", "a", "erk", "9"));

        given().queryParams(sas).get(BASE + "/endrow(PartitionKey='a',RowKey='5')")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(sas).get(BASE + "/endrow")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void theStartRowKeyIsInclusiveAtTheStartPartitionKey() {
        createTable("startbound");
        insert("startbound", "b", "5");
        insert("startbound", "b", "4");
        Map<String, String> sas = serviceSas("startbound", "ra",
                Map.of("spk", "b", "srk", "5", "epk", "d", "erk", "5"));

        given().queryParams(sas).get(BASE + "/startbound(PartitionKey='b',RowKey='5')").then().statusCode(200);
        given().queryParams(sas).get(BASE + "/startbound(PartitionKey='b',RowKey='4')")
                .then().statusCode(404).body(containsString("ResourceNotFound"));
        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"b\",\"RowKey\":\"3\"}")
                .post(BASE + "/startbound").then().statusCode(403).body(containsString("AuthorizationFailure"));
    }

    @Test
    void theEndRowKeyIsInclusiveAtTheEndPartitionKey() {
        createTable("endbound");
        insert("endbound", "d", "5");
        insert("endbound", "d", "6");
        Map<String, String> sas = serviceSas("endbound", "ra",
                Map.of("spk", "b", "srk", "5", "epk", "d", "erk", "5"));

        given().queryParams(sas).get(BASE + "/endbound(PartitionKey='d',RowKey='5')").then().statusCode(200);
        given().queryParams(sas).get(BASE + "/endbound(PartitionKey='d',RowKey='6')")
                .then().statusCode(404).body(containsString("ResourceNotFound"));
        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"d\",\"RowKey\":\"7\"}")
                .post(BASE + "/endbound").then().statusCode(403).body(containsString("AuthorizationFailure"));
    }

    @Test
    void aPartitionKeyStrictlyInsideTheRangeIgnoresTheRowKeyBounds() {
        createTable("midbound");
        insert("midbound", "c", "0");
        insert("midbound", "c", "9");
        Map<String, String> sas = serviceSas("midbound", "ra",
                Map.of("spk", "b", "srk", "5", "epk", "d", "erk", "5"));

        given().queryParams(sas).get(BASE + "/midbound(PartitionKey='c',RowKey='0')").then().statusCode(200);
        given().queryParams(sas).get(BASE + "/midbound(PartitionKey='c',RowKey='9')").then().statusCode(200);
        given().queryParams(sas).contentType(JSON).body("{\"PartitionKey\":\"c\",\"RowKey\":\"1\"}")
                .post(BASE + "/midbound").then().statusCode(201);
    }

    @Test
    void accessIsCheckedBeforeTheTableIsLookedUp() {
        given().queryParams(serviceSas("ghost", "r", Map.of("srk", "1"))).get(BASE + "/ghost")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(serviceSas("tablea", "r", Map.of())).get(BASE + "/ghost")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(serviceSas("ghost", "r", Map.of()))
                .delete(BASE + "/ghost(PartitionKey='a',RowKey='1')")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        Map<String, String> tampered = new HashMap<>(serviceSas("ghost", "r", Map.of()));
        tampered.put("sp", "raud");
        given().queryParams(tampered).get(BASE + "/ghost").then().statusCode(403)
                .body(containsString("AuthenticationFailed"));
        given().get(BASE + "/ghost").then().statusCode(401).body(containsString("NoAuthenticationInformation"));
        given().delete(BASE + "/Tables('ghost')").then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
        given().get(BASE + "/ghost?comp=acl").then().statusCode(401)
                .body(containsString("NoAuthenticationInformation"));
    }

    @Test
    void aGrantedRequestOnAMissingTableIsNotFound() {
        given().queryParams(serviceSas("ghost", "raud", Map.of("spk", "a", "epk", "b")))
                .get(BASE + "/ghost(PartitionKey='a',RowKey='1')")
                .then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(serviceSas("ghost", "raud", Map.of("spk", "a", "epk", "b")))
                .get(BASE + "/ghost(PartitionKey='z',RowKey='1')")
                .then().statusCode(404).body(containsString("TableNotFound"));
        given().queryParams(serviceSas("ghost", "raud", Map.of("spk", "a", "epk", "b")))
                .contentType(JSON).body("{\"PartitionKey\":\"a\",\"RowKey\":\"1\"}")
                .post(BASE + "/ghost").then().statusCode(404).body(containsString("TableNotFound"));
        signed("GET", "ghost", null, null, DEV_KEY).get(BASE + "/ghost")
                .then().statusCode(404).body(containsString("TableNotFound"));
        signed("DELETE", "Tables%28%27ghost%27%29", null, null, DEV_KEY).delete(BASE + "/Tables('ghost')")
                .then().statusCode(404).body(containsString("ResourceNotFound"));
    }

    @Test
    void aBatchChecksEveryOperationBeforeRunningAny() {
        Map<String, String> sas = serviceSas("ghost", "a", Map.of());
        String batch = "--batch_g\r\n"
                + "Content-Type: multipart/mixed; boundary=changeset_g\r\n\r\n"
                + "--changeset_g\r\n" + operation("POST", "ghost", "{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}")
                + "--changeset_g\r\n" + operation("DELETE", "ghost(PartitionKey='p',RowKey='seed')", "")
                + "--changeset_g--\r\n--batch_g--\r\n";

        given().queryParams(sas).contentType("multipart/mixed; boundary=batch_g")
                .body(batch.getBytes(StandardCharsets.UTF_8)).post(BASE + "/$batch")
                .then().statusCode(202)
                .body(containsString("403 Forbidden"))
                .body(containsString("1:This request is not authorized"))
                .body(containsString("AuthorizationPermissionMismatch"))
                .body(not(containsString("TableNotFound")));
    }

    @Test
    void aBatchNeedsEveryOperationsPermission() {
        createTable("batched");
        insert("batched", "p", "seed");
        Map<String, String> sas = serviceSas("batched", "a", Map.of());
        String batch = "--batch_s\r\n"
                + "Content-Type: multipart/mixed; boundary=changeset_s\r\n\r\n"
                + "--changeset_s\r\n" + operation("POST", "batched", "{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}")
                + "--changeset_s\r\n" + operation("DELETE", "batched(PartitionKey='p',RowKey='seed')", "")
                + "--changeset_s--\r\n--batch_s--\r\n";

        given().queryParams(sas).contentType("multipart/mixed; boundary=batch_s")
                .body(batch.getBytes(StandardCharsets.UTF_8)).post(BASE + "/$batch")
                .then().statusCode(202)
                .body(containsString("403 Forbidden"))
                .body(containsString("1:This request is not authorized"))
                .body(containsString("AuthorizationPermissionMismatch"));

        signed("GET", "batched", null, null, DEV_KEY).get(BASE + "/batched")
                .then().statusCode(200).body(containsString("seed")).body(not(containsString("\"new\"")));
    }

    @Test
    void aServiceSasOutsideItsTimeWindowIsRefused() {
        createTable("svcwindow");
        String soon = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS).toString();
        String past = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(serviceSas("svcwindow", "r", "", past)).get(BASE + "/svcwindow")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(serviceSas("svcwindow", "r", soon, hourFromNow())).get(BASE + "/svcwindow")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(serviceSas("svcwindow", "r", past, hourFromNow())).get(BASE + "/svcwindow")
                .then().statusCode(200);
    }

    @Test
    void aStoredPolicyThatHasNotStartedIsRefused() {
        createTable("policystart");
        String soon = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS).toString();
        String past = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString();

        setPolicy("policystart", "p1", soon);
        given().queryParams(storedPolicySas("policystart", "p1")).get(BASE + "/policystart")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        setPolicy("policystart", "p1", past);
        given().queryParams(storedPolicySas("policystart", "p1")).get(BASE + "/policystart").then().statusCode(200);
    }

    @Test
    void aSasCannotRepeatTheExpiryItsStoredPolicySets() {
        createTable("policyboth");
        setPolicy("policyboth", "p1", "");

        given().queryParams(storedPolicySas("policyboth", "p1", hourFromNow())).get(BASE + "/policyboth")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(storedPolicySas("policyboth", "p1")).get(BASE + "/policyboth").then().statusCode(200);
    }

    @Test
    void aBatchDeleteIsCheckedAgainstThePathKeysItDeletes() {
        createTable("rangedel");
        insert("rangedel", "z", "r");
        insert("rangedel", "b", "r");
        Map<String, String> sas = serviceSas("rangedel", "d", Map.of("spk", "a", "epk", "m"));

        batch(sas, "DELETE", "rangedel(PartitionKey='z',RowKey='r')", "{\"PartitionKey\":\"b\",\"RowKey\":\"r\"}")
                .then().statusCode(202).body(containsString("403 Forbidden"))
                .body(containsString("0:This request is not authorized"))
                .body(containsString("AuthorizationFailure"));
        signed("GET", "rangedel", null, null, DEV_KEY).get(BASE + "/rangedel")
                .then().statusCode(200).body(containsString("\"PartitionKey\":\"z\""));

        batch(sas, "DELETE", "rangedel(PartitionKey='b',RowKey='r')", "")
                .then().statusCode(202).body(not(containsString("403 Forbidden")));
        signed("GET", "rangedel", null, null, DEV_KEY).get(BASE + "/rangedel")
                .then().statusCode(200).body(not(containsString("\"PartitionKey\":\"b\"")));
    }

    @Test
    void aBatchMergeIsCheckedAgainstTheKeysItWrites() {
        createTable("rangemerge");
        insert("rangemerge", "z", "r");
        insert("rangemerge", "b", "r");
        Map<String, String> sas = serviceSas("rangemerge", "au", Map.of("spk", "a", "epk", "m"));

        batch(sas, "MERGE", "rangemerge(PartitionKey='z',RowKey='r')", "{\"PartitionKey\":\"b\",\"v\":\"hit\"}")
                .then().statusCode(202).body(containsString("403 Forbidden"))
                .body(containsString("AuthorizationFailure"));
        signed("GET", "rangemerge", null, null, DEV_KEY).get(BASE + "/rangemerge")
                .then().statusCode(200).body(not(containsString("hit")));

        batch(sas, "MERGE", "rangemerge(PartitionKey='b',RowKey='r')", "{\"PartitionKey\":\"b\",\"v\":\"ok\"}")
                .then().statusCode(202).body(not(containsString("403 Forbidden")));
        signed("GET", "rangemerge", null, null, DEV_KEY).get(BASE + "/rangemerge")
                .then().statusCode(200).body(containsString("\"v\":\"ok\""));
    }

    @Test
    void aBatchMergeTakesThePathKeysOverTheBodyKeys() {
        createTable("rangepath");
        insert("rangepath", "z", "r");
        insert("rangepath", "b", "r");
        Map<String, String> sas = serviceSas("rangepath", "au", Map.of("spk", "a", "epk", "m"));

        batch(sas, "MERGE", "rangepath(PartitionKey='z',RowKey='r')",
                "{\"PartitionKey\":\"b\",\"RowKey\":\"r\",\"v\":\"escape\"}")
                .then().statusCode(202).body(containsString("403 Forbidden"))
                .body(containsString("AuthorizationFailure"));
        signed("GET", "rangepath", null, null, DEV_KEY).get(BASE + "/rangepath")
                .then().statusCode(200).body(not(containsString("escape")));

        batch(sas, "MERGE", "rangepath(PartitionKey='b',RowKey='r')",
                "{\"PartitionKey\":\"z\",\"RowKey\":\"r\",\"v\":\"inside\"}")
                .then().statusCode(202).body(not(containsString("403 Forbidden")));
        signed("GET", "rangepath", null, null, DEV_KEY).get(BASE + "/rangepath")
                .then().statusCode(200)
                .body("value.find { it.PartitionKey == 'b' }.v", equalTo("inside"))
                .body("value.find { it.PartitionKey == 'z' }.v", nullValue());
    }

    @Test
    void aBatchStraddlingTheEndRowKeyIsRefusedWholeAndAppliesNothing() {
        createTable("straddle");
        insert("straddle", "d", "3");
        Map<String, String> sas = serviceSas("straddle", "ad",
                Map.of("spk", "d", "srk", "1", "epk", "d", "erk", "5"));
        String batch = "--batch_r\r\n"
                + "Content-Type: multipart/mixed; boundary=changeset_r\r\n\r\n"
                + "--changeset_r\r\n" + operation("POST", "straddle", "{\"PartitionKey\":\"d\",\"RowKey\":\"2\"}")
                + "--changeset_r\r\n" + operation("DELETE", "straddle(PartitionKey='d',RowKey='3')", "")
                + "--changeset_r\r\n" + operation("POST", "straddle", "{\"PartitionKey\":\"d\",\"RowKey\":\"7\"}")
                + "--changeset_r--\r\n--batch_r--\r\n";

        given().queryParams(sas).contentType("multipart/mixed; boundary=batch_r")
                .body(batch.getBytes(StandardCharsets.UTF_8)).post(BASE + "/$batch")
                .then().statusCode(202)
                .body(containsString("403 Forbidden"))
                .body(containsString("2:This request is not authorized"))
                .body(containsString("AuthorizationFailure"));

        signed("GET", "straddle", null, null, DEV_KEY).get(BASE + "/straddle")
                .then().statusCode(200)
                .body(containsString("\"RowKey\":\"3\""))
                .body(not(containsString("\"RowKey\":\"2\"")))
                .body(not(containsString("\"RowKey\":\"7\"")));
    }

    @Test
    void aBatchStraddlingTheStartRowKeyIsRefusedWholeAndAppliesNothing() {
        createTable("straddlestart");
        Map<String, String> sas = serviceSas("straddlestart", "a",
                Map.of("spk", "d", "srk", "3", "epk", "d", "erk", "5"));
        String batch = "--batch_t\r\n"
                + "Content-Type: multipart/mixed; boundary=changeset_t\r\n\r\n"
                + "--changeset_t\r\n"
                + operation("POST", "straddlestart", "{\"PartitionKey\":\"d\",\"RowKey\":\"3\"}")
                + "--changeset_t\r\n"
                + operation("POST", "straddlestart", "{\"PartitionKey\":\"d\",\"RowKey\":\"2\"}")
                + "--changeset_t--\r\n--batch_t--\r\n";

        given().queryParams(sas).contentType("multipart/mixed; boundary=batch_t")
                .body(batch.getBytes(StandardCharsets.UTF_8)).post(BASE + "/$batch")
                .then().statusCode(202)
                .body(containsString("403 Forbidden"))
                .body(containsString("1:This request is not authorized"))
                .body(containsString("AuthorizationFailure"));

        signed("GET", "straddlestart", null, null, DEV_KEY).get(BASE + "/straddlestart")
                .then().statusCode(200)
                .body(not(containsString("\"RowKey\":\"3\"")))
                .body(not(containsString("\"RowKey\":\"2\"")));
    }

    @Test
    void aBatchWhollyInsideTheKeyRangeRunsEveryOperation() {
        createTable("inrange");
        insert("inrange", "d", "3");
        Map<String, String> sas = serviceSas("inrange", "ad",
                Map.of("spk", "d", "srk", "1", "epk", "d", "erk", "5"));
        String batch = "--batch_i\r\n"
                + "Content-Type: multipart/mixed; boundary=changeset_i\r\n\r\n"
                + "--changeset_i\r\n" + operation("POST", "inrange", "{\"PartitionKey\":\"d\",\"RowKey\":\"1\"}")
                + "--changeset_i\r\n" + operation("DELETE", "inrange(PartitionKey='d',RowKey='3')", "")
                + "--changeset_i\r\n" + operation("POST", "inrange", "{\"PartitionKey\":\"d\",\"RowKey\":\"5\"}")
                + "--changeset_i--\r\n--batch_i--\r\n";

        given().queryParams(sas).contentType("multipart/mixed; boundary=batch_i")
                .body(batch.getBytes(StandardCharsets.UTF_8)).post(BASE + "/$batch")
                .then().statusCode(202)
                .body(not(containsString("403 Forbidden")));

        signed("GET", "inrange", null, null, DEV_KEY).get(BASE + "/inrange")
                .then().statusCode(200)
                .body(containsString("\"RowKey\":\"1\""))
                .body(containsString("\"RowKey\":\"5\""))
                .body(not(containsString("\"RowKey\":\"3\"")));
    }

    @Test
    void aQueryReturnsOnlyTheEntitiesInTheKeyRange() {
        createTable("rangequery");
        insert("rangequery", "a", "1");
        insert("rangequery", "b", "2");
        insert("rangequery", "z", "3");
        Map<String, String> sas = serviceSas("rangequery", "r", Map.of("spk", "a", "epk", "b"));

        given().queryParams(sas).get(BASE + "/rangequery").then().statusCode(200)
                .body(containsString("\"RowKey\":\"1\"")).body(containsString("\"RowKey\":\"2\""))
                .body(not(containsString("\"RowKey\":\"3\"")));
        given().queryParams(sas).queryParam("$filter", "PartitionKey eq 'z'").get(BASE + "/rangequery")
                .then().statusCode(200).body(not(containsString("\"RowKey\":\"3\"")));
        given().queryParams(serviceSas("rangequery", "r", Map.of())).get(BASE + "/rangequery").then().statusCode(200)
                .body(containsString("\"RowKey\":\"3\""));
    }

    @Test
    void onlyABearerTokenTheEmulatorIssuedForStorageIsAccepted() {
        createTable("bearer");

        given().auth().oauth2(tokenFor("https://storage.azure.com")).get(BASE + "/Tables")
                .then().statusCode(200).body(containsString("bearer"));
        given().header("Authorization", "Bearer junk").get(BASE + "/Tables")
                .then().statusCode(401).header("WWW-Authenticate", CHALLENGE)
                .body(containsString("InvalidAuthenticationInfo"));
    }

    @Test
    void anAccountSasMustGrantTheTableServiceAndResourceType() {
        createTable("acct");
        String expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(accountSas("t", "c", expiry, DEV_KEY)).get(BASE + "/Tables").then().statusCode(200);
        // Azure's account SAS table puts Query Tables at the container level, not the service level.
        given().queryParams(accountSas("t", "s", expiry, DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
        given().queryParams(accountSas("t", "so", expiry, DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
        given().queryParams(accountSas("b", "c", expiry, DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthorizationServiceMismatch"));
        given().queryParams(accountSas("t", "sc", expiry, DEV_KEY)).get(BASE + "/acct")
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
        given().queryParams(accountSas("t", "o", expiry, OTHER_KEY)).get(BASE + "/acct")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void anAccountSasWithoutPermissionsOrExpiryIsRefused() {
        String expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
        given().queryParams(accountSas("t", "c", "", expiry, DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("t", "c", "rl", "", DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
    }

    @Test
    void anAccountSasMustGrantTheTablePermissions() {
        given().queryParams(accountSas("t", "c", "rld", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{\"TableName\":\"denied\"}").post(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "c", "c", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{\"TableName\":\"created\"}").post(BASE + "/Tables").then().statusCode(201);
        given().queryParams(accountSas("t", "c", "w", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{\"TableName\":\"written\"}").post(BASE + "/Tables").then().statusCode(201);
        given().queryParams(accountSas("t", "c", "r", hourFromNow(), DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "c", "l", hourFromNow(), DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(200).body(containsString("written"));
        given().queryParams(accountSas("t", "c", "rwc", hourFromNow(), DEV_KEY)).delete(BASE + "/Tables('created')")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "c", "d", hourFromNow(), DEV_KEY)).delete(BASE + "/Tables('created')")
                .then().statusCode(204);
        given().queryParams(accountSas("t", "c", "rwdlacu", hourFromNow(), DEV_KEY)).get(BASE + "/written?comp=acl")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(accountSas("t", "c", "rwdlacu", hourFromNow(), DEV_KEY)).put(BASE + "/written?comp=acl")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(accountSas("t", "s", "l", hourFromNow(), DEV_KEY))
                .get(BASE + "/?restype=service&comp=properties")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "s", "r", hourFromNow(), DEV_KEY))
                .get(BASE + "/?restype=service&comp=properties").then().statusCode(200);
    }

    @Test
    void anAccountSasMustGrantTheEntityPermissions() {
        createTable("acctent");
        insert("acctent", "p", "seed");
        String entity = BASE + "/acctent(PartitionKey='p',RowKey='seed')";

        given().queryParams(accountSas("t", "o", "rud", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}").post(BASE + "/acctent")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "o", "a", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}").post(BASE + "/acctent")
                .then().statusCode(201);
        given().queryParams(accountSas("t", "o", "aud", hourFromNow(), DEV_KEY)).get(BASE + "/acctent")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "o", "r", hourFromNow(), DEV_KEY)).get(BASE + "/acctent")
                .then().statusCode(200).body(containsString("seed"));
        // Insert Or Replace may create the entity: it needs a and u.
        given().queryParams(accountSas("t", "o", "a", hourFromNow(), DEV_KEY)).contentType(JSON).body("{\"v\":1}")
                .put(BASE + "/acctent(PartitionKey='p',RowKey='up')")
                .then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "o", "au", hourFromNow(), DEV_KEY)).contentType(JSON).body("{\"v\":1}")
                .put(BASE + "/acctent(PartitionKey='p',RowKey='up')").then().statusCode(204);
        given().queryParams(accountSas("t", "o", "rau", hourFromNow(), DEV_KEY)).header("If-Match", "*")
                .delete(entity).then().statusCode(403).body(containsString("AuthorizationPermissionMismatch"));
        given().queryParams(accountSas("t", "o", "d", hourFromNow(), DEV_KEY)).header("If-Match", "*")
                .delete(entity).then().statusCode(204);
    }

    @Test
    void anAccountSasBatchNeedsEveryOperationsPermission() {
        createTable("acctbatch");
        insert("acctbatch", "p", "seed");
        String batch = "--batch_s\r\n"
                + "Content-Type: multipart/mixed; boundary=changeset_s\r\n\r\n"
                + "--changeset_s\r\n" + operation("POST", "acctbatch", "{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}")
                + "--changeset_s\r\n" + operation("DELETE", "acctbatch(PartitionKey='p',RowKey='seed')", "")
                + "--changeset_s--\r\n--batch_s--\r\n";

        given().queryParams(accountSas("t", "o", "a", hourFromNow(), DEV_KEY))
                .contentType("multipart/mixed; boundary=batch_s")
                .body(batch.getBytes(StandardCharsets.UTF_8)).post(BASE + "/$batch")
                .then().statusCode(202)
                .body(containsString("1:This request is not authorized"))
                .body(containsString("AuthorizationPermissionMismatch"));
        signed("GET", "acctbatch", null, null, DEV_KEY).get(BASE + "/acctbatch")
                .then().statusCode(200).body(containsString("seed")).body(not(containsString("\"new\"")));
    }

    /** A batch needs no permission of its own, but still the Table service and the object level. */
    @Test
    void anAccountSasReachesABatchOnlyForTheTableServiceAtTheObjectLevel() {
        createTable("scopedbatch");
        String insert = "{\"PartitionKey\":\"p\",\"RowKey\":\"new\"}";

        batch(accountSas("t", "sc", "rwdlacu", hourFromNow(), DEV_KEY), "POST", "scopedbatch", insert)
                .then().statusCode(403).body(containsString("AuthorizationResourceTypeMismatch"));
        batch(accountSas("b", "o", "rwdlacu", hourFromNow(), DEV_KEY), "POST", "scopedbatch", insert)
                .then().statusCode(403).body(containsString("AuthorizationServiceMismatch"));
        batch(accountSas("t", "o", "a", hourFromNow(), DEV_KEY), "POST", "scopedbatch", insert)
                .then().statusCode(202).body(not(containsString("AuthorizationPermissionMismatch")));
        signed("GET", "scopedbatch", null, null, DEV_KEY).get(BASE + "/scopedbatch")
                .then().statusCode(200).body(containsString("\"new\""));
    }

    /**
     * A Tables shape the service does not route that names a table is in no account SAS operation table, so no
     * account SAS reaches it. On /Tables itself Azure answers PUT, PATCH, MERGE and DELETE 405 and HEAD 501, for a
     * key and an account SAS alike (live probe 2026-12-13).
     */
    @Test
    void anAccountSasWithEveryPermissionDoesNotReachAnUnroutedTablesOperation() {
        createTable("unrouted");

        given().queryParams(accountSas("t", "c", "rwdlacu", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{\"TableName\":\"unrouted\"}").put(BASE + "/Tables('unrouted')")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(accountSas("t", "c", "rwdlacu", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{\"TableName\":\"unrouted\"}").patch(BASE + "/Tables('unrouted')")
                .then().statusCode(403).body(containsString("AuthorizationFailure"));
        given().queryParams(accountSas("t", "c", "rwdlacu", hourFromNow(), DEV_KEY)).head(BASE + "/Tables")
                .then().statusCode(501);
        for (String method : new String[] {"PUT", "PATCH", "DELETE"}) {
            given().queryParams(accountSas("t", "c", "rwdlacu", hourFromNow(), DEV_KEY)).contentType(JSON)
                    .body("{}").request(method, BASE + "/Tables")
                    .then().statusCode(405).body(containsString("MethodNotAllowed"));
            signed(method, "Tables", JSON, "{}", DEV_KEY).request(method, BASE + "/Tables")
                    .then().statusCode(405).body(containsString("MethodNotAllowed"));
        }
        given().queryParams(accountSas("t", "s", "rwdlacu", hourFromNow(), DEV_KEY)).contentType(JSON)
                .body("{}").put(BASE + "/Tables").then().statusCode(403)
                .body(containsString("AuthorizationResourceTypeMismatch"));
    }

    @Test
    void anAccountSasOutsideItsTimeWindowIsRefused() {
        String soon = Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.SECONDS).toString();
        String past = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS).toString();

        given().queryParams(accountSas("t", "c", "l", soon, hourFromNow(), DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("t", "c", "l", "", past, DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(403).body(containsString("AuthenticationFailed"));
        given().queryParams(accountSas("t", "c", "l", past, hourFromNow(), DEV_KEY)).get(BASE + "/Tables")
                .then().statusCode(200);
    }

    private static String hourFromNow() {
        return Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static void createTable(String name) {
        signed("POST", "Tables", JSON, "{\"TableName\":\"" + name + "\"}", DEV_KEY).post(BASE + "/Tables")
                .then().statusCode(201);
    }

    private static void insert(String table, String pk, String rk) {
        signed("POST", table, JSON, "{\"PartitionKey\":\"" + pk + "\",\"RowKey\":\"" + rk + "\"}", DEV_KEY)
                .post(BASE + "/" + table).then().statusCode(201);
    }

    private static void setAcl(String table, String xml) {
        signedWith("PUT", table, "acl", "application/xml", xml, DEV_KEY)
                .put(BASE + "/" + table + "?comp=acl").then().statusCode(204);
    }

    private static RequestSpecification signed(String method, String path, String contentType, String body,
                                               String key) {
        return signedWith(method, path, null, contentType, body, key);
    }

    /**
     * Table Shared Key: VERB, Content-MD5, Content-Type, Date (x-ms-date) and the canonicalized resource, which for
     * the path-style endpoint repeats the account ({@code /devstoreaccount1/devstoreaccount1-table/...}).
     */
    private static RequestSpecification signedWith(String method, String path, String comp, String contentType,
                                                   String body, String key) {
        String date = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC));
        String resource = "/" + ACCOUNT + BASE + "/" + path + (comp == null ? "" : "?comp=" + comp);
        String toSign = String.join("\n", method, "", contentType == null ? "" : contentType, date, resource);
        RequestSpecification spec = given().config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .header("x-ms-date", date)
                .header("x-ms-version", VERSION)
                .header("Authorization", "SharedKey " + ACCOUNT + ":" + hmac(key, toSign));
        if (body != null) {
            spec.contentType(contentType).body(body.getBytes(StandardCharsets.UTF_8));
        }
        return spec;
    }

    /** A table service SAS for {@code table} with these permissions, an hour long, plus any key range fields. */
    private static Map<String, String> serviceSas(String table, String permissions, Map<String, String> range) {
        String expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", permissions, "", expiry, "/table/" + ACCOUNT + "/" + table, "", "",
                "", VERSION, range.getOrDefault("spk", ""), range.getOrDefault("srk", ""),
                range.getOrDefault("epk", ""), range.getOrDefault("erk", ""));
        Map<String, String> query = new HashMap<>(range);
        query.put("sv", VERSION);
        query.put("tn", table);
        query.put("sp", permissions);
        query.put("se", expiry);
        query.put("sig", hmac(DEV_KEY, stringToSign));
        return query;
    }

    /**
     * A query-only table service SAS at signed version {@code version}, an hour long, signed with {@code key} over
     * {@code resource} and, when {@code ipAndProtocol}, the (empty) signed IP and protocol fields.
     */
    private static Map<String, String> versionedServiceSas(String table, String version, String resource,
                                                           boolean ipAndProtocol, String key) {
        String expiry = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
        String stringToSign = String.join("\n", "r", "", expiry, resource, "", version, "", "", "", "");
        if (ipAndProtocol) {
            stringToSign = String.join("\n", "r", "", expiry, resource, "", "", "", version, "", "", "", "");
        }
        return Map.of("sv", version, "tn", table, "sp", "r", "se", expiry, "sig", hmac(key, stringToSign));
    }

    /** A table service SAS that takes its permissions and expiry from stored access policy {@code id}. */
    private static Map<String, String> storedPolicySas(String table, String id) {
        return storedPolicySas(table, id, "");
    }

    /** A table service SAS naming stored policy {@code id} that also sets its own expiry unless empty. */
    private static Map<String, String> storedPolicySas(String table, String id, String expiry) {
        String stringToSign = String.join("\n", "", "", expiry, "/table/" + ACCOUNT + "/" + table, id, "", "",
                VERSION, "", "", "", "");
        Map<String, String> query = new HashMap<>(Map.of("sv", VERSION, "tn", table, "si", id, "se", expiry,
                "sig", hmac(DEV_KEY, stringToSign)));
        query.values().removeIf(String::isEmpty);
        return query;
    }

    /** A table service SAS with {@code permissions} and no key range; an empty {@code start} leaves it out. */
    private static Map<String, String> serviceSas(String table, String permissions, String start, String expiry) {
        String stringToSign = String.join("\n", permissions, start, expiry, "/table/" + ACCOUNT + "/" + table, "",
                "", "", VERSION, "", "", "", "");
        Map<String, String> query = new HashMap<>(Map.of("sv", VERSION, "tn", table, "sp", permissions,
                "st", start, "se", expiry, "sig", hmac(DEV_KEY, stringToSign)));
        query.values().removeIf(String::isEmpty);
        return query;
    }

    /** Sets the table's ACL to one query policy {@code id}, starting at {@code start} unless empty. */
    private static void setPolicy(String table, String id, String start) {
        String startElement = start.isEmpty() ? "" : "<Start>" + start + "</Start>";
        setAcl(table, "<?xml version=\"1.0\" encoding=\"utf-8\"?><SignedIdentifiers><SignedIdentifier><Id>" + id
                + "</Id><AccessPolicy>" + startElement + "<Expiry>" + hourFromNow()
                + "</Expiry><Permission>r</Permission></AccessPolicy></SignedIdentifier></SignedIdentifiers>");
    }

    private static Map<String, String> accountSas(String services, String resourceTypes, String expiry, String key) {
        return accountSas(services, resourceTypes, "rl", expiry, key);
    }

    private static Map<String, String> accountSas(
            String services, String resourceTypes, String permissions, String expiry, String key) {
        return accountSas(services, resourceTypes, permissions, "", expiry, key);
    }

    /**
     * A signed account SAS; an empty {@code permissions}, {@code start} or {@code expiry} leaves that field out of
     * the query.
     */
    private static Map<String, String> accountSas(
            String services, String resourceTypes, String permissions, String start, String expiry, String key) {
        String fields = ACCOUNT + "\n" + permissions + "\n" + services + "\n" + resourceTypes + "\n" + start + "\n"
                + expiry + "\n\n\n" + VERSION + "\n";
        Map<String, String> query = new HashMap<>(Map.of("sv", VERSION, "ss", services, "srt", resourceTypes,
                "sp", permissions, "st", start, "se", expiry));
        query.values().removeIf(String::isEmpty);
        query.put("sig", hmac(key, fields));
        return query;
    }

    /** A {@code $batch} with one changeset operation, sent with {@code sas}. */
    private static io.restassured.response.Response batch(Map<String, String> sas, String method, String path,
                                                          String json) {
        String body = "--batch_k\r\n"
                + "Content-Type: multipart/mixed; boundary=changeset_k\r\n\r\n"
                + "--changeset_k\r\n" + operation(method, path, json)
                + "--changeset_k--\r\n--batch_k--\r\n";
        return given().queryParams(sas).contentType("multipart/mixed; boundary=batch_k")
                .body(body.getBytes(StandardCharsets.UTF_8)).post(BASE + "/$batch");
    }

    private static String operation(String method, String path, String json) {
        return "Content-Type: application/http\r\n"
                + "Content-Transfer-Encoding: binary\r\n\r\n"
                + method + " http://localhost" + BASE + "/" + path + " HTTP/1.1\r\n"
                + "Content-Type: application/json\r\n\r\n"
                + json + "\r\n";
    }
}
