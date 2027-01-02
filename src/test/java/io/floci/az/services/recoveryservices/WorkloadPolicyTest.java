package io.floci.az.services.recoveryservices;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The backup policies of a vault for SQL Server, SAP HANA and SAP ASE in a virtual machine. The expected bodies, codes
 * and messages are the ones Azure was recorded to answer for the same requests (api-version 2024-10-01), unless a test
 * says otherwise.
 */
@QuarkusTest
@DisplayName("Microsoft.RecoveryServices: workload backup policies")
class WorkloadPolicyTest {

    private static final String VAULT = "/subscriptions/b3000000-0000-4000-8000-000000000003/resourceGroups/rg"
            + "/providers/Microsoft.RecoveryServices/vaults/vault1";
    private static final String POLICIES = VAULT + "/backupPolicies";
    private static final String API = "?api-version=2024-10-01";
    private static final String T = "[\"2026-01-01T23:00:00Z\"]";
    private static final String SQL = "SQLDataBase";
    private static final String HANA = "SAPHanaDatabase";
    private static final String UTC = "{\"timeZone\": \"UTC\", \"isCompression\": false}";
    private static final String BAD_INPUT = "BMSUserErrorInvalidPolicyInput";
    private static final String PARTS = "properties.subProtectionPolicy.policyType";

    @BeforeEach
    void createVault() {
        given().post("/_floci/state/reset").then().statusCode(200);
        putVault("Disabled");
    }

    private static void putVault(String immutability) {
        given().contentType("application/json").body("{\"location\": \"eastus2\", \"sku\": {\"name\": \"Standard\"}, "
                + "\"properties\": {\"publicNetworkAccess\": \"Enabled\", \"securitySettings\": "
                + "{\"immutabilitySettings\": {\"state\": \"" + immutability + "\"}}}}")
                .when().put(VAULT + "?api-version=2025-08-01").then().statusCode(201);
    }

    private static String part(String type, String schedule, String retention) {
        return "{\"policyType\": \"" + type + "\", \"schedulePolicy\": {" + schedule + "}, \"retentionPolicy\": {"
                + retention + "}}";
    }

    private static String runs(String frequency, String days) {
        return "\"schedulePolicyType\": \"SimpleSchedulePolicy\", \"scheduleRunFrequency\": \"" + frequency + "\", "
                + (days == null ? "" : "\"scheduleRunDays\": [\"" + days + "\"], ") + "\"scheduleRunTimes\": " + T;
    }

    private static String simple(int days) {
        return "\"retentionPolicyType\": \"SimpleRetentionPolicy\", \"retentionDuration\": {\"count\": " + days
                + ", \"durationType\": \"Days\"}";
    }

    private static String full(int days) {
        return part("Full", runs("Daily", null), "\"retentionPolicyType\": \"LongTermRetentionPolicy\", "
                + "\"dailySchedule\": {\"retentionTimes\": " + T + ", \"retentionDuration\": {\"count\": " + days
                + ", \"durationType\": \"Days\"}}");
    }

    private static String weeklyFull() {
        return part("Full", runs("Weekly", "Sunday"), "\"retentionPolicyType\": \"LongTermRetentionPolicy\", "
                + "\"weeklySchedule\": {\"daysOfTheWeek\": [\"Sunday\"], \"retentionTimes\": " + T
                + ", \"retentionDuration\": {\"count\": 8, \"durationType\": \"Weeks\"}}");
    }

    private static String between(String type, String day, int days) {
        return part(type, runs("Weekly", day), simple(days));
    }

    private static String log(int minutes, int days) {
        return part("Log", "\"schedulePolicyType\": \"LogSchedulePolicy\", \"scheduleFrequencyInMins\": " + minutes,
                simple(days));
    }

    private static Response putNamed(String name, String workload, String settings, String... parts) {
        return send(name, "{\"backupManagementType\": \"AzureWorkload\", \"workLoadType\": \"" + workload
                + "\", \"settings\": " + settings + ", \"subProtectionPolicy\": [" + String.join(", ", parts) + "]}");
    }

    private static Response send(String name, String properties) {
        return given().contentType("application/json").body("{\"properties\": " + properties + "}")
                .when().put(POLICIES + "/" + name + API);
    }

    private static Response put(String workload, String... parts) {
        return putNamed("sql", workload, UTC, parts);
    }

    private static void refuses(Response response, String code) {
        response.then().statusCode(400).body("error.code", equalTo(code));
    }

    @Test
    void aPolicyIsAnsweredAsAzureAnswersIt() {
        String body = put(SQL, full(30), log(60, 15)).then().statusCode(200).body("name", equalTo("sql"))
                .body("type", equalTo("Microsoft.RecoveryServices/vaults/backupPolicies"))
                .body("properties.backupManagementType", equalTo("AzureWorkload"))
                .body("properties.workLoadType", equalTo(SQL))
                .body("properties.settings.timeZone", equalTo("UTC"))
                .body("properties.settings.issqlcompression", equalTo(false))
                .body("properties.settings.isCompression", equalTo(false))
                .body("properties.protectedItemsCount", equalTo(0))
                .body("properties.subProtectionPolicy[0].schedulePolicy.scheduleWeeklyFrequency", equalTo(0))
                .body("properties.subProtectionPolicy[0].schedulePolicy.scheduleRunTimes[0]",
                        equalTo("2026-01-01T23:00:00Z"))
                .body("properties.subProtectionPolicy[0].retentionPolicy.dailySchedule.retentionDuration.count",
                        equalTo(30))
                .body("properties.subProtectionPolicy[1].schedulePolicy.scheduleFrequencyInMins", equalTo(60))
                .body("properties.subProtectionPolicy[1].schedulePolicy", not(hasKey("scheduleWeeklyFrequency")))
                .body("properties.subProtectionPolicy[1].retentionPolicy.retentionDuration.count", equalTo(15))
                .extract().asString();
        assertEquals(body, given().when().get(POLICIES + "/sql" + API).then().statusCode(200).extract().asString());
    }

    @Test
    void thePartsAreAnsweredInAzuresOrderAndOnce() {
        put(SQL, log(60, 15), between("Differential", "Monday", 20), weeklyFull(), weeklyFull())
                .then().statusCode(200).body(PARTS, contains("Full", "Differential", "Log"));
        putNamed("only", SQL, UTC, full(30)).then().statusCode(200).body(PARTS, contains("Full"));
        putNamed("hana", HANA, UTC, weeklyFull(), between("Incremental", "Monday", 20), log(15, 15))
                .then().statusCode(200).body(PARTS, contains("Full", "Incremental", "Log"));
        putNamed("ase", "SAPAseDatabase", UTC, full(30), log(60, 15)).then().statusCode(200)
                .body("properties.workLoadType", equalTo("SAPAseDatabase"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"isCompression", "issqlcompression"})
    void eitherNameOfTheCompressionSetsBoth(String name) {
        putNamed("sql", SQL, "{\"timeZone\": \"Pacific Standard Time\", \"" + name + "\": true}", full(30))
                .then().statusCode(200).body("properties.settings.timeZone", equalTo("Pacific Standard Time"))
                .body("properties.settings.issqlcompression", equalTo(true))
                .body("properties.settings.isCompression", equalTo(true));
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 14, 15, 45, 1440, 2880})
    void anyIntervalBetweenLogsIsTaken(int minutes) {
        put(SQL, full(30), log(minutes, 15)).then().statusCode(200)
                .body("properties.subProtectionPolicy[1].schedulePolicy.scheduleFrequencyInMins", equalTo(minutes));
    }

    @Test
    void aLogWithoutAnIntervalHasNoSchedule() {
        put(SQL, full(30), log(0, 15)).then().statusCode(200)
                .body("properties.subProtectionPolicy[1]", not(hasKey("schedulePolicy")));
    }

    @ParameterizedTest
    @CsvSource({"30, 7, ", "15, 15, ", "9999, 7, ",
            "30, 6, UserErrorLogRetentionNotInValidRangeInPolicy",
            "60, 36, UserErrorLogRetentionNotInValidRangeInPolicy",
            "30, 35, UserErrorLogRetentionMoreThanFullRetentionInPolicy",
            "10, 15, UserErrorLogRetentionMoreThanFullRetentionInPolicy",
            "6, 7, BMSUserErrorInvalidPolicyInput", "10000, 7, BMSUserErrorInvalidPolicyInput"})
    void aLogIsKeptNoLongerThanTheFullBackup(int fullDays, int logDays, String code) {
        Response response = put(SQL, full(fullDays), log(60, logDays));
        if (code == null) {
            response.then().statusCode(200);
        } else {
            refuses(response, code);
        }
    }

    /** 57 days, one more than the 8 weeks of the full backup, was not recorded: 180 was. */
    @ParameterizedTest
    @CsvSource({"SQLDataBase, Differential, 7, 7, ", "SQLDataBase, Differential, 36, 7, ",
            "SQLDataBase, Differential, 15, 15, ", "SAPHanaDatabase, Incremental, 7, 7, ",
            "SAPHanaDatabase, Incremental, 35, 7, ", "SQLDataBase, Differential, 56, 7, ",
            "SQLDataBase, Differential, 6, 7, BMSUserErrorInvalidPolicyInput",
            "SQLDataBase, Differential, 181, 7, BMSUserErrorInvalidPolicyInput",
            "SQLDataBase, Differential, 180, 15, BMSUserErrorPolicyRetentionInvalid",
            "SQLDataBase, Differential, 57, 15, BMSUserErrorPolicyRetentionInvalid",
            "SQLDataBase, Differential, 7, 15, UserErrorLogRetentionMoreThanDiffRetentionInPolicy",
            "SAPHanaDatabase, Incremental, 180, 7, BMSUserErrorInvalidPolicyInput",
            "SAPAseDatabase, Incremental, 20, 15, BMSUserErrorInvalidPolicyInput",
            "SQLDataBase, Incremental, 20, 15, UserErrorUnSupportedBackupTypeFoundInPolicy"})
    void aDifferentialOrIncrementalBackupHasLimits(String workload, String type, int days, int logDays, String code) {
        Response response = put(workload, weeklyFull(), between(type, "Monday", days), log(60, logDays));
        if (code == null) {
            response.then().statusCode(200);
        } else {
            refuses(response, code);
        }
    }

    @Test
    void schedulesThatDoNotFitAreRefused() {
        refuses(put(SQL, weeklyFull(), between("Differential", "Sunday", 20)), BAD_INPUT);
        refuses(put(SQL, full(30), between("Differential", "Monday", 20)), BAD_INPUT);
        refuses(put(HANA, weeklyFull(), between("Differential", "Monday", 20), between("Incremental", "Tuesday", 20)),
                BAD_INPUT);
        refuses(put(SQL, full(30).replace("23:00", "23:15")), BAD_INPUT);
        refuses(put(SQL, full(30).replaceFirst("23:00", "22:00")), BAD_INPUT);
        // Inferred from the full backup, as are a schedule without days and a daily one.
        refuses(put(SQL, weeklyFull(), between("Differential", "Monday", 20).replace("23:00", "23:15")), BAD_INPUT);
        refuses(put(SQL, weeklyFull(), part("Differential", runs("Weekly", null), simple(20))), BAD_INPUT);
        refuses(put(SQL, weeklyFull(), part("Differential", runs("Daily", "Monday"), simple(20))), BAD_INPUT);
    }

    @Test
    void whatEveryPolicyNeeds() {
        refuses(put(SQL, log(60, 15)), BAD_INPUT);
        refuses(put(SQL), BAD_INPUT);
        refuses(put(SQL, full(30), part("Nope", "", simple(20))), BAD_INPUT);
        refuses(putNamed("sql", SQL, "{\"isCompression\": false}", full(30)), BAD_INPUT);
        refuses(putNamed("sql", SQL, "{\"timeZone\": \"Nope\"}", full(30)), BAD_INPUT);
        refuses(putNamed("sql", SQL, "null", full(30)), BAD_INPUT);
        refuses(put("Nope", full(30)), "UserErrorWorkloadTypeIsInvalid");
        refuses(putNamed("name_bad", SQL, UTC, full(30)), "UserErrorInvalidPolicyName");
        given().when().get(POLICIES + "/sql" + API).then().statusCode(404);
        put("SAPHanaDBInstance", full(30)).then().statusCode(501)
                .body("error.message", containsString("snapshots"));
    }

    @Test
    void aWriteReplacesThePartsButNotTheWorkload() {
        put(SQL, full(30), log(60, 15)).then().statusCode(200);
        put(HANA, weeklyFull(), between("Incremental", "Monday", 20)).then().statusCode(200)
                .body("properties.workLoadType", equalTo(SQL));
        put(SQL, full(30)).then().statusCode(200).body(PARTS, contains("Full"));
        String machine = "{\"backupManagementType\": \"AzureIaasVM\", \"timeZone\": \"UTC\", \"policyType\": \"V1\", "
                + "\"schedulePolicy\": {" + runs("Daily", null) + "}, \"retentionPolicy\": {\"retentionPolicyType\": "
                + "\"LongTermRetentionPolicy\", \"dailySchedule\": {\"retentionTimes\": " + T
                + ", \"retentionDuration\": {\"count\": 30, \"durationType\": \"Days\"}}}}";
        for (Response response : List.of(send("sql", machine), putNamed("DefaultPolicy", SQL, UTC, full(30)))) {
            response.then().statusCode(409)
                    .body("error.code", equalTo("BMSUserErrorPolicyWithSameNameAlreadyExist"));
        }
    }

    @Test
    void aListNamesTheWorkload() {
        put(SQL, full(30)).then().statusCode(200);
        putNamed("hana", HANA, UTC, full(30)).then().statusCode(200);
        String type = "backupManagementType eq 'AzureWorkload'";
        given().queryParam("$filter", type).when().get(POLICIES + API).then().statusCode(200)
                .body("value.name", containsInAnyOrder("HourlyLogBackup", "sql", "hana"));
        given().queryParam("$filter", type + " and workloadType eq 'SQLDataBase'").when().get(POLICIES + API)
                .then().statusCode(200).body("value.name", containsInAnyOrder("HourlyLogBackup", "sql"));
    }

    /** Inferred from the policies for machines. */
    @Test
    void anImmutableVaultKeepsTheRetention() {
        put(SQL, weeklyFull(), between("Differential", "Monday", 20), log(60, 15)).then().statusCode(200);
        putVault("Unlocked");
        String code = "UserErrorModifyPolicyOrProtectionWithReducedRetentionNotSupported";
        refuses(put(SQL, weeklyFull(), between("Differential", "Monday", 19), log(60, 15)), code);
        refuses(put(SQL, weeklyFull(), between("Differential", "Monday", 20)), code);
        refuses(put(SQL, full(9999)), code);
        refuses(put(SQL, weeklyFull().replace("\"count\": 8", "\"count\": 7"), between("Differential", "Monday", 20),
                log(60, 15)), code);
        put(SQL, weeklyFull(), between("Differential", "Monday", 21), log(60, 16)).then().statusCode(200);
    }

    /** Azure was recorded for two equal parts. That the first of two different ones counts is inferred. */
    @Test
    void oneOfTwoPartsOfATypeCountsAndNullsAreLeftOut() {
        put(SQL, full(30).replace("\"dailySchedule\"", "\"monthlySchedule\": null, \"dailySchedule\""), full(31))
                .then().statusCode(200).body(PARTS, contains("Full"))
                .body("properties.subProtectionPolicy[0].retentionPolicy", not(hasKey("monthlySchedule")))
                .body("properties.subProtectionPolicy[0].retentionPolicy.dailySchedule.retentionDuration.count",
                        equalTo(30));
    }
}
