package io.floci.az.services.datafactory;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The {@code Microsoft.DataFactory} management plane. The expected bodies, codes and messages are the ones Azure was
 * recorded to answer for the same requests (api-version 2018-06-01).
 */
@QuarkusTest
@DisplayName("Microsoft.DataFactory: factories")
class DataFactoryArmServiceTest {

    private static final String SUB = "/subscriptions/df000000-0000-4000-8000-000000000001";
    private static final String API = "?api-version=2018-06-01";
    private static final String MINIMAL = "{\"location\": \"eastus2\"}";
    private static final String CONFIGURE_REPO =
            SUB + "/providers/Microsoft.DataFactory/locations/eastus2/configureFactoryRepo" + API;
    private static final String REPO = "{\"type\": \"FactoryGitHubConfiguration\", \"accountName\": \"floci-io\", "
            + "\"repositoryName\": \"adf\", \"collaborationBranch\": \"main\", \"rootFolder\": \"/\"}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static String group(String rg) {
        return SUB + "/resourceGroups/" + rg + "/providers/Microsoft.DataFactory/factories";
    }

    private static String factory(String name) {
        return group("rg") + "/" + name;
    }

    private static RequestSpecification json(String body) {
        return given().contentType("application/json").body(body);
    }

    private static Response put(String name, String body) {
        return json(body).when().put(factory(name) + API);
    }

    private static Response patch(String name, String body) {
        return json(body).when().patch(factory(name) + API);
    }

    private static Response get(String name) {
        return given().when().get(factory(name) + API);
    }

    @Test
    void creatingAFactoryAnswers200WithTheResourceAzureDoes() {
        put("adf-one", MINIMAL).then().statusCode(200)
            .body("id", equalTo(factory("adf-one")))
            .body("name", equalTo("adf-one"))
            .body("type", equalTo("Microsoft.DataFactory/factories"))
            .body("location", equalTo("eastus2"))
            .body("tags", equalTo(Map.of()))
            .body("eTag", matchesPattern("\"[0-9a-f]{8}-0000-0200-0000-[0-9a-f]{12}\""))
            .body("$", not(hasKey("identity")))
            .body("properties.keySet()", contains("provisioningState", "createTime", "version"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.createTime", matchesPattern("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{7}Z"))
            .body("properties.version", equalTo("2018-06-01"));
    }

    @Test
    void onlyAReadOfTheOneFactoryCarriesTheStatisticsAndTheTrustMode() {
        put("adf-one", "{\"location\": \"eastus2\", \"properties\": {\"publicNetworkAccess\": \"Enabled\"}}")
            .then().statusCode(200)
            .body("properties", not(hasKey("factoryStatistics")))
            .body("properties", not(hasKey("trustModeClaimForMi")));

        get("adf-one").then().statusCode(200)
            .body("properties.keySet()", contains("provisioningState", "createTime", "version", "factoryStatistics",
                "publicNetworkAccess", "trustModeClaimForMi"))
            .body("properties.factoryStatistics", equalTo(Map.of("totalResourceCount", 0,
                "maxAllowedResourceCount", 0, "factorySizeInGbUnits", 0, "maxAllowedFactorySizeInGbUnits", 0)))
            .body("properties.trustModeClaimForMi",
                equalTo(Map.of("value", "Disabled", "editable", true, "isExplicitlySet", false)));

        given().when().get(group("rg") + API).then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].name", equalTo("adf-one"))
            .body("value[0].properties", not(hasKey("factoryStatistics")));
    }

    @Test
    void thePropertiesTerraformSendsAreAnsweredAsSent() {
        put("adf-one", """
            {"location": "eastus2", "identity": {"type": "SystemAssigned"}, "tags": {"env": "dev"},
             "properties": {"globalParameters": {"i": {"type": "Int", "value": "3"}, "f": {"type": "Bogus", "value": 1.5}},
                            "publicNetworkAccess": "Disabled"}}""").then().statusCode(200)
            .body("properties.globalParameters.i", equalTo(Map.of("type", "Int", "value", "3")))
            .body("properties.globalParameters.f.type", equalTo("Bogus"))
            .body("properties.publicNetworkAccess", equalTo("Disabled"))
            .body("identity.type", equalTo("SystemAssigned"))
            .body("identity.principalId", matchesPattern("[0-9a-f-]{36}"))
            .body("identity.tenantId", matchesPattern("[0-9a-f-]{36}"))
            .body("tags", equalTo(Map.of("env", "dev")));
    }

    @Test
    void whatOnlyTheServiceSetsIsNotTakenFromTheBody() {
        put("adf-one", """
            {"location": "eastus2", "properties": {"provisioningState": "Failed", "createTime": "x", "version": "1",
             "factoryStatistics": {}, "trustModeClaimForMi": {"value": "Enabled"}}}""").then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.version", equalTo("2018-06-01"))
            .body("properties.createTime", not(equalTo("x")))
            .body("properties", not(hasKey("trustModeClaimForMi")))
            .body("properties", not(hasKey("factoryStatistics")));
    }

    @Test
    void aPutReplacesThePropertiesAndTagsButKeepsAnIdentityItLeavesOut() {
        Response created = put("adf-one", """
            {"location": "eastus2", "identity": {"type": "SystemAssigned"}, "tags": {"env": "dev"},
             "properties": {"publicNetworkAccess": "Disabled"}}""");

        Response replaced = put("adf-one", MINIMAL);

        replaced.then().statusCode(200)
            .body("properties", not(hasKey("publicNetworkAccess")))
            .body("$", not(hasKey("tags")))
            .body("identity.principalId", equalTo(created.path("identity.principalId")))
            .body("properties.createTime", equalTo(created.path("properties.createTime")))
            .body("eTag", not(equalTo(created.path("eTag"))));
        put("adf-one", "{\"location\": \"eastus2\", \"identity\": {\"type\": \"None\"}}").then().statusCode(200)
            .body("$", not(hasKey("identity")));
    }

    @Test
    void aWriteThatChangesNothingKeepsTheEtag() {
        String body = "{\"location\": \"eastus2\", \"tags\": {\"a\": \"1\"}, "
            + "\"properties\": {\"globalParameters\": {\"p\": {\"type\": \"Float\", \"value\": 1.5}}}}";
        String etag = put("adf-one", body).path("eTag");

        put("adf-one", body).then().statusCode(200).body("eTag", equalTo(etag));
        patch("adf-one", "{}").then().statusCode(200).body("eTag", equalTo(etag));
        get("adf-one").then().statusCode(200).body("eTag", equalTo(etag));
    }

    @Test
    void aFactoryCreatedWithoutTagsKeepsItsEtagWhenTheCreateIsRepeated() {
        String etag = put("adf-one", MINIMAL).path("eTag");
        put("adf-one", MINIMAL).then().statusCode(200).body("eTag", equalTo(etag));
        put("adf-one", "{\"location\": \"eastus2\", \"tags\": {\"a\": \"1\"}}").then().statusCode(200)
            .body("eTag", not(equalTo(etag)));
    }

    @Test
    void aChangeOfTheIdentityAloneGivesANewEtag() {
        String etag = put("adf-one", MINIMAL).path("eTag");
        put("adf-one", "{\"location\": \"eastus2\", \"identity\": {\"type\": \"SystemAssigned\"}}")
            .then().statusCode(200).body("eTag", not(equalTo(etag)));
    }

    @Test
    void aPatchReplacesTheTagsAndTheOnePropertyItSends() {
        String etag = put("adf-one", """
            {"location": "eastus2", "identity": {"type": "SystemAssigned"}, "tags": {"a": "1"},
             "properties": {"publicNetworkAccess": "Disabled",
                            "globalParameters": {"p": {"type": "Int", "value": 1}}}}""").path("eTag");

        patch("adf-one", "{\"tags\": {\"b\": \"2\"}}").then().statusCode(200)
            .body("tags", equalTo(Map.of("b", "2")))
            .body("identity.type", equalTo("SystemAssigned"))
            .body("properties.publicNetworkAccess", equalTo("Disabled"))
            .body("eTag", not(equalTo(etag)));
        patch("adf-one", "{\"properties\": {\"globalParameters\": {}}}").then().statusCode(200)
            .body("properties.globalParameters", equalTo(Map.of()))
            .body("properties.publicNetworkAccess", equalTo("Disabled"))
            .body("tags", equalTo(Map.of("b", "2")));
        patch("adf-one", "{\"properties\": {\"publicNetworkAccess\": \"Enabled\"}, \"identity\": {\"type\": \"None\"}}")
            .then().statusCode(200)
            .body("properties.publicNetworkAccess", equalTo("Enabled"))
            .body("$", not(hasKey("identity")));
        patch("adf-one", "{\"tags\": 5}").then().statusCode(400).body("error.code", equalTo("InvalidRequestContent"));
        patch("adf-one", "{\"properties\": {\"publicNetworkAccess\": \"Bogus\"}}").then().statusCode(400);
    }

    @Test
    void aFactoryThatDoesNotExistIsNotFoundAndItsDeleteAnswers204() {
        String message = "The Resource 'Microsoft.DataFactory/factories/adf-none' under resource group 'rg' was not "
            + "found. For more details please go to https://aka.ms/ARMResourceNotFoundFix";
        get("adf-none").then().statusCode(404)
            .body("error", equalTo(Map.of("code", "ResourceNotFound", "message", message)));
        patch("adf-none", "{\"tags\": {}}").then().statusCode(404).body("error.message", equalTo(message));
        given().when().delete(factory("adf-none") + API).then().statusCode(204).body(emptyString());
    }

    @Test
    void anIdInAnotherCasingAnswersTheFactoryUnderItsOwnName() {
        put("adf-one", MINIMAL).then().statusCode(200);

        given().when().get(group("RG") + "/ADF-One" + API).then().statusCode(200)
            .body("name", equalTo("adf-one"))
            .body("id", equalTo(factory("adf-one")));
        json(MINIMAL).when().put(group("RG") + "/ADF-One" + API).then().statusCode(200)
            .body("id", equalTo(factory("adf-one")));
    }

    @Test
    void theSubscriptionListsTheFactoriesOfEveryGroup() {
        put("adf-one", MINIMAL).then().statusCode(200);
        json(MINIMAL).when().put(group("rg2") + "/adf-two" + API).then().statusCode(200);

        given().when().get(SUB + "/providers/Microsoft.DataFactory/factories" + API).then().statusCode(200)
            .body("value.name.sort()", contains("adf-one", "adf-two"));
        given().when().get(group("rg2") + API).then().statusCode(200).body("value.name", contains("adf-two"));
    }

    @Test
    void aBodyArmCannotReadIsRefused() {
        for (String body : List.of("{\"location\":", "[]", "{\"location\": \"eastus2\", \"properties\": 5}",
                "{\"location\": \"eastus2\", \"tags\": 5}",
                "{\"location\": \"eastus2\", \"identity\": {\"type\": \"Bogus\"}}")) {
            put("adf-one", body).then().statusCode(400)
                .body("error.code", equalTo("InvalidRequestContent"))
                .body("error.message", startsWith("The request content was invalid and could not be deserialized: '"));
        }
        get("adf-one").then().statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"properties\": {}}", "{\"location\": \"\"}"})
    void aLocationIsRequired(String body) {
        put("adf-one", body).then().statusCode(400)
            .body("error.code", equalTo("LocationRequired"))
            .body("error.message", equalTo("The location property is required for this definition."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "bad_name", "-adf", "adf-", "adf--one",
        "a234567890123456789012345678901234567890123456789012345678901234"})
    void aNameOutsideTheRuleIsRefused(String name) {
        put(name, MINIMAL).then().statusCode(400)
            .body("error.code", equalTo("InvalidName"))
            .body("error.message", equalTo("Name: '" + name + "' is not a valid name. For Data Factory naming "
                + "restrictions, please see http://msdn.microsoft.com/library/dn835027.aspx. "))
            .body("error", hasKey("target"))
            .body("error.target", nullValue())
            .body("error", hasKey("details"))
            .body("error.details", nullValue());
    }

    @Test
    void aRefusedNameIsNotReserved() {
        put("bad_name", MINIMAL).then().statusCode(400);
        json(MINIMAL).when().put(group("rg2") + "/bad_name" + API).then().statusCode(400)
            .body("error.code", equalTo("InvalidName"));
    }

    @Test
    void anUnknownPublicNetworkAccessIsAProblemDocumentAndANumberIsTaken() {
        put("adf-one", "{\"location\": \"eastus2\", \"properties\": {\"publicNetworkAccess\": \"Bogus\"}}")
            .then().statusCode(400)
            .contentType(startsWith("application/problem+json"))
            .body("errors.'properties.publicNetworkAccess'[0]", startsWith("Error converting value \"Bogus\" to type "
                + "'System.Nullable`1[Microsoft.ADF.Contract.PublicNetworkAccessOption]'."))
            .body("type", equalTo("https://tools.ietf.org/html/rfc9110#section-15.5.1"))
            .body("title", equalTo("One or more validation errors occurred."))
            .body("status", equalTo(400))
            .body("traceId", matchesPattern("00-[0-9a-f]{32}-[0-9a-f]{16}-00"));
        put("adf-one", "{\"location\": \"eastus2\", \"properties\": {\"publicNetworkAccess\": 5}}")
            .then().statusCode(200).body("properties.publicNetworkAccess", equalTo(5));
    }

    private static String withProperties(String properties) {
        return "{\"location\": \"eastus2\", \"properties\": " + properties + "}";
    }

    private static final String KEPT = """
        {"publicNetworkAccess": "Enabled", "globalParameters": {"keep": {"type": "String", "value": "x"}},
         "encryption": {"keyName": "k", "vaultBaseUrl": "https://v.vault.azure.net"},
         "purviewConfiguration": {"purviewResourceId":
             "/subscriptions/s/resourceGroups/rg/providers/Microsoft.Purview/accounts/p"},
         "repoConfiguration": """ + REPO + "}";

    @ParameterizedTest
    @ValueSource(strings = {"encryption", "globalParameters", "purviewConfiguration", "repoConfiguration"})
    void anObjectPropertyOfAnotherShapeIsRefusedAndLeavesTheFactoryAlone(String property) {
        String path = "properties." + property;
        put("adf-new", withProperties("{\"" + property + "\": []}")).then().statusCode(400);
        get("adf-new").then().statusCode(404);
        put("adf-one", withProperties(KEPT)).then().statusCode(200);
        String stored = get("adf-one").asString();

        for (String value : List.of("[]", "[\"x\"]", "\"x\"", "\"\"", "5", "true")) {
            String properties = "{\"" + property + "\": " + value + "}";
            String type = value.startsWith("[") ? "JArray" : "JValue";
            for (Response refused : List.of(put("adf-one", withProperties(properties)),
                    patch("adf-one", "{\"properties\": " + properties + "}"))) {
                refused.then().statusCode(400)
                    .contentType(startsWith("application/problem+json"))
                    .body("title", equalTo("One or more validation errors occurred."))
                    .body("errors", equalTo(Map.of(path, List.of("Deserialized JSON type 'Newtonsoft.Json.Linq."
                        + type + "' is not compatible with expected type 'Newtonsoft.Json.Linq.JObject'. Path '"
                        + path + "'."))));
            }
            assertEquals(stored, get("adf-one").asString());
        }
    }

    @Test
    void everyPropertyOfAnotherShapeIsNamedBeforeTheNameAndTheEtagAreLookedAt() {
        put("adf-one", MINIMAL).then().statusCode(200);
        String two = withProperties("{\"publicNetworkAccess\": \"Bogus\", \"encryption\": []}");

        put("adf-one", two).then().statusCode(400)
            .body("errors.keySet()", contains("properties.encryption", "properties.publicNetworkAccess"));
        put("bad_name", two).then().statusCode(400).body("errors", hasKey("properties.encryption"));
        json(two).header("If-Match", "\"stale\"").when().put(factory("adf-one") + API).then().statusCode(400);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{'globalParameters': {'p': 5}} | InvalidGlobalParameterFormat | parameters do not have \"type\" and \"value\" fields: p",
        "{'globalParameters': {'p': null}} | InvalidGlobalParameterFormat | fields: p",
        "{'globalParameters': {'p': {'type': 'Int'}}} | InvalidGlobalParameterFormat | fields: p",
        "{'globalParameters': {'p': {'type': {}, 'value': 1}}} | InvalidGlobalParameterFormat | fields: p",
        "{'repoConfiguration': {'accountName': 'a'}} | MissingRequiredProperty | Missing required property 'type' on repoConfiguration",
        "{'repoConfiguration': {'type': 'Bogus'}} | InvalidPropertyValue | Invalid value for property 'type'",
        "{'repoConfiguration': {'type': 'FactoryGitHubConfiguration'}} | MissingRequiredProperty | property 'accountName' on",
        "{'repoConfiguration': {'type': 'FactoryVSTSConfiguration', 'accountName': []}} | InvalidPropertyValue | 'accountName'",
        "{'purviewConfiguration': {'purviewResourceId': 5}} | InvalidPropertyValue | Invalid value for property 'purviewResourceId'",
        "{'purviewConfiguration': {'purviewResourceId': 'x'}} | InvalidPropertyValue | 'purviewResourceId'",
        "{'encryption': {'keyName': 'k', 'identity': []}} | InvalidEncryptionProperty | Path 'identity'.",
        "{'encryption': {'keyName': {}}} | InvalidEncryptionProperty | Path 'keyName'."})
    void whatAnObjectPropertyHoldsIsCheckedBeforeAnythingIsWritten(String properties, String code, String message) {
        String sent = properties.replace('\'', '"');
        put("adf-new", withProperties(sent)).then().statusCode(400);
        get("adf-new").then().statusCode(404);
        put("adf-one", withProperties(KEPT)).then().statusCode(200);
        String stored = get("adf-one").asString();

        for (Response refused : List.of(put("adf-one", withProperties(sent)),
                patch("adf-one", "{\"properties\": " + sent + "}"))) {
            refused.then().statusCode(400)
                .body("error.code", equalTo(code))
                .body("error.message", containsString(message));
        }
        assertEquals(stored, get("adf-one").asString());
    }

    @Test
    void aNullPropertyCountsAsNotSent() {
        String nulls = "{\"globalParameters\": null, \"encryption\": null, \"purviewConfiguration\": null, "
            + "\"repoConfiguration\": null}";
        put("adf-new", withProperties(nulls)).then().statusCode(200)
            .body("properties.keySet()", contains("provisioningState", "createTime", "version"));

        put("adf-one", withProperties(KEPT)).then().statusCode(200);
        String stored = get("adf-one").asString();
        patch("adf-one", "{\"properties\": " + nulls + "}").then().statusCode(200);
        patch("adf-one", "{\"properties\": {\"encryption\": {}}}").then().statusCode(200);
        assertEquals(stored, get("adf-one").asString());
    }

    @Test
    void anEmptyEncryptionOrRepositoryIsTakenAndNotAnswered() {
        put("adf-one", withProperties("{\"globalParameters\": {}, \"encryption\": {}, \"purviewConfiguration\": {}, "
            + "\"repoConfiguration\": {}}")).then().statusCode(200)
            .body("properties.globalParameters", equalTo(Map.of()))
            .body("properties.purviewConfiguration", equalTo(Map.of()))
            .body("properties", not(hasKey("encryption")))
            .body("properties", not(hasKey("repoConfiguration")));

        put("adf-one", withProperties("{\"repoConfiguration\": " + REPO + "}")).then().statusCode(200);
        patch("adf-one", "{\"properties\": {\"repoConfiguration\": {}}}").then().statusCode(200)
            .body("properties", not(hasKey("repoConfiguration")));
    }

    @Test
    void aPutCannotRemoveTheEncryptionOfAFactory() {
        put("adf-one", withProperties("{\"encryption\": {\"keyName\": \"k\"}}")).then().statusCode(200)
            .body("properties.encryption", equalTo(Map.of("keyName", "k")));
        String stored = get("adf-one").asString();

        put("adf-one", MINIMAL).then().statusCode(400)
            .body("error.code", equalTo("RemovedCMKToExistingFactory"))
            .body("error.message", equalTo("Update factory failed. You cannot remove CMK settings to existing factory"));
        assertEquals(stored, get("adf-one").asString());
    }

    @Test
    void configuringTheRepositoryChecksItBeforeWriting() {
        put("adf-one", withProperties("{\"repoConfiguration\": " + REPO + "}")).then().statusCode(200);
        String stored = get("adf-one").asString();

        for (String repo : List.of("[]", "\"x\"", "5")) {
            for (String name : List.of("adf-one", "adf-none")) {
                configureRepo(name, repo).then().statusCode(400)
                    .contentType(startsWith("application/problem+json"))
                    .body("errors.keySet()", contains("repoConfiguration"));
            }
        }
        configureRepo("adf-one", "{}").then().statusCode(400)
            .body("error.code", equalTo("MissingRequiredProperty"))
            .body("error.message", equalTo("Missing required property 'type' on repoConfiguration"));
        configureRepo("adf-one", "{\"type\": \"Bogus\"}").then().statusCode(400)
            .body("error.code", equalTo("InvalidPropertyValue"));
        assertEquals(stored, get("adf-one").asString());
    }

    private static Response configureRepo(String name, String repo) {
        return json("{\"factoryResourceId\": \"" + factory(name) + "\", \"repoConfiguration\": " + repo + "}")
            .when().post(CONFIGURE_REPO);
    }

    @Test
    void ifMatchTakesTheStoredEtagOrAnyAndRefusesAnother() {
        String etag = put("adf-one", MINIMAL).path("eTag");

        json(MINIMAL).header("If-Match", "\"stale\"").when().put(factory("adf-one") + API).then().statusCode(412)
            .body("error.code", equalTo("EntityUpdateFailedOnPrecondition"))
            .body("error.message", equalTo("The document 'adf-one' could not be updated because of etag conflict."));
        json(MINIMAL).header("If-Match", "*").when().put(factory("adf-one") + API).then().statusCode(200);
        json(MINIMAL).header("If-Match", etag).when().put(factory("adf-one") + API).then().statusCode(200);
        json(MINIMAL).header("If-Match", etag.replace("\"", "")).when().put(factory("adf-one") + API)
            .then().statusCode(200);
        json(MINIMAL).header("If-Match", etag).when().put(factory("adf-new") + API).then().statusCode(412);
        get("adf-new").then().statusCode(404);
    }

    @Test
    void aStaleIfMatchLeavesAPatchedFactoryAlone() {
        String etag = put("adf-one", MINIMAL).path("eTag");
        String tags = "{\"tags\": {\"a\": \"1\"}}";
        json(tags).header("If-Match", "\"stale\"").when().patch(factory("adf-one") + API).then().statusCode(412)
            .body("error.code", equalTo("EntityUpdateFailedOnPrecondition"));
        get("adf-one").then().statusCode(200).body("eTag", equalTo(etag));
        json(tags).header("If-Match", etag).when().patch(factory("adf-one") + API).then().statusCode(200);
        json(tags).header("If-Match", "*").when().patch(factory("adf-one") + API).then().statusCode(200);
    }

    @Test
    void aFactoryDoesNotMove() {
        put("adf-one", MINIMAL).then().statusCode(200);

        put("adf-one", "{\"location\": \"westus2\"}").then().statusCode(409)
            .body("error.code", equalTo("InvalidResourceLocation"))
            .body("error.message", equalTo("The resource 'adf-one' already exists in location 'eastus2' in resource "
                + "group 'rg'. A resource with the same name cannot be created in location 'westus2'. Please select a "
                + "new resource name."));
        put("adf-one", "{\"location\": \"East US 2\"}").then().statusCode(200).body("location", equalTo("eastus2"));
    }

    @Test
    void aNameIsTakenAcrossGroupsUntilItsFactoryIsDeleted() {
        put("adf-one", MINIMAL).then().statusCode(200);
        String elsewhere = group("rg2") + "/ADF-ONE" + API;

        json(MINIMAL).when().put(elsewhere).then().statusCode(409)
            .body("error.code", equalTo("DataFactoryNameInUse"))
            .body("error.message", equalTo("The specified resource name 'ADF-ONE' is already in use. Resource names "
                + "must be globally unique."))
            .body("error", hasKey("target"))
            .body("error", hasKey("details"));

        given().when().delete(factory("adf-one") + API).then().statusCode(200).body(emptyString());
        json(MINIMAL).when().put(elsewhere).then().statusCode(200);
    }

    @Test
    void configuringTheRepositoryStoresItUntilTheNextPut() {
        String etag = put("adf-one", "{\"location\": \"eastus2\", \"properties\": {\"publicNetworkAccess\": \"Enabled\"}}")
            .path("eTag");

        json("{\"factoryResourceId\": \"" + factory("adf-one") + "\", \"repoConfiguration\": " + REPO + "}")
            .when().post(CONFIGURE_REPO).then().statusCode(200)
            .body("name", equalTo("adf-one"))
            .body("eTag", not(equalTo(etag)))
            .body("properties.publicNetworkAccess", equalTo("Enabled"))
            .body("properties.repoConfiguration.accountName", equalTo("floci-io"));
        get("adf-one").then().statusCode(200)
            .body("properties.repoConfiguration.type", equalTo("FactoryGitHubConfiguration"));

        put("adf-one", MINIMAL).then().statusCode(200).body("properties", not(hasKey("repoConfiguration")));
    }

    @Test
    void configuringTheRepositoryWithoutOneRemovesIt() {
        put("adf-one", "{\"location\": \"eastus2\", \"properties\": {\"repoConfiguration\": " + REPO + "}}")
            .then().statusCode(200).body("properties.repoConfiguration.repositoryName", equalTo("adf"));

        json("{\"factoryResourceId\": \"" + factory("adf-one") + "\"}").when().post(CONFIGURE_REPO)
            .then().statusCode(200).body("properties", not(hasKey("repoConfiguration")));
    }

    @Test
    void configuringTheRepositoryNeedsAFactoryOfTheSubscription() {
        String repo = ", \"repoConfiguration\": " + REPO + "}";
        json("{\"factoryResourceId\": \"" + factory("adf-none") + "\"" + repo).when().post(CONFIGURE_REPO)
            .then().statusCode(404)
            .body("error.code", equalTo("DataFactoryNotFound"))
            .body("error.message", equalTo("Data factory not found."));
        for (String id : List.of("", "nonsense", SUB, group("rg"), factory("adf-one") + "/integrationRuntimes/ir1")) {
            json("{\"factoryResourceId\": \"" + id + "\"" + repo).when().post(CONFIGURE_REPO).then().statusCode(400)
                .body("error.code", equalTo("InvalidParameterValue"))
                .body("error.message", equalTo("Invalid value provided for Parameter 'factoryResourceId'"));
        }

        String other = "/subscriptions/df000000-0000-4000-8000-000000000002/resourceGroups/rg/providers/"
            + "Microsoft.DataFactory/factories/adf-other";
        json(MINIMAL).when().put(other + API).then().statusCode(200);
        json("{\"factoryResourceId\": \"" + other + "\"" + repo).when().post(CONFIGURE_REPO).then().statusCode(404);
        given().when().get(other + API).then().statusCode(200).body("properties", not(hasKey("repoConfiguration")));
    }

    @Test
    void aRecreatedFactoryIsANewOne() {
        Response first = put("adf-one", "{\"location\": \"eastus2\", \"identity\": {\"type\": \"SystemAssigned\"}}");
        given().when().delete(factory("adf-one") + API).then().statusCode(200);

        Response second = put("adf-one", "{\"location\": \"westus2\"}");

        second.then().statusCode(200).body("$", not(hasKey("identity"))).body("tags", equalTo(Map.of()));
        assertNotEquals(first.<String>path("properties.createTime"), second.<String>path("properties.createTime"));
    }

    @ParameterizedTest
    @CsvSource({"POST, factories/adf-one", "PUT, factories", "GET, locations/eastus2/configureFactoryRepo"})
    void aMethodAPathDoesNotTakeAnswers405(String method, String path) {
        String base = path.startsWith("locations") ? SUB : SUB + "/resourceGroups/rg";
        given().when().request(method, base + "/providers/Microsoft.DataFactory/" + path + API)
            .then().statusCode(405);
    }

    @Test
    void whatIsNotServedIsNotFound() {
        put("adf-one", MINIMAL).then().statusCode(200);
        given().when().get(factory("adf-one") + "/pipelines" + API).then().statusCode(404)
            .body("error.message", containsString("factories/adf-one/pipelines"));
        given().when().get(SUB + "/providers/Microsoft.DataFactory/factories/adf-one" + API).then().statusCode(404);
    }

    @Test
    void aFactoryIsListedAmongTheResourcesOfItsGroup() {
        put("adf-one", "{\"location\": \"eastus2\", \"tags\": {\"env\": \"dev\"}}").then().statusCode(200);
        List<Map<String, Object>> resources = given().when()
            .get(SUB + "/resourceGroups/rg/resources?api-version=2021-04-01").then().statusCode(200)
            .extract().path("value");

        Map<String, Object> entry = resources.stream()
            .filter(resource -> factory("adf-one").equals(resource.get("id"))).findFirst().orElseThrow();
        assertEquals("Microsoft.DataFactory/factories", entry.get("type"));
        assertEquals("eastus2", entry.get("location"));
        assertEquals(Map.of("env", "dev"), entry.get("tags"));
    }

    @Test
    void aFactoryWithNothingInItHasNoRuntimesOrNetworks() {
        put("adf-one", MINIMAL).then().statusCode(200);
        given().when().get(factory("adf-one") + "/integrationRuntimes" + API).then().statusCode(200)
            .body("value", empty());
        given().when().get(factory("adf-one") + "/managedVirtualNetworks" + API).then().statusCode(200)
            .body("value", empty());
    }
}
