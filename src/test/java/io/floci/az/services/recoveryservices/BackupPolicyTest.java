package io.floci.az.services.recoveryservices;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The VM backup policies of a vault. The expected bodies, codes and messages are the ones Azure was recorded to answer
 * for the same requests (api-version 2024-10-01), unless a test says otherwise.
 */
@QuarkusTest
@DisplayName("Microsoft.RecoveryServices: VM backup policies")
class BackupPolicyTest {

    private static final String VAULT = "/subscriptions/b3000000-0000-4000-8000-000000000002/resourceGroups/rg"
            + "/providers/Microsoft.RecoveryServices/vaults/vault1";
    private static final String POLICIES = VAULT + "/backupPolicies";
    private static final String API = "?api-version=2024-10-01";
    private static final String T = "[\"2026-01-01T23:00:00Z\"]";

    private static final String V1_DAILY = "\"scheduleRunFrequency\": \"Daily\", \"scheduleRunTimes\": " + T;
    private static final String V1_SUNDAY = "\"scheduleRunFrequency\": \"Weekly\", \"scheduleRunDays\": [\"Sunday\"], "
            + "\"scheduleRunTimes\": " + T;
    private static final String V2_DAILY = "\"scheduleRunFrequency\": \"Daily\", \"dailySchedule\": "
            + "{\"scheduleRunTimes\": " + T + "}";
    private static final String WEEKLY = "\"weeklySchedule\": {\"daysOfTheWeek\": [\"Sunday\"], \"retentionTimes\": "
            + T + ", \"retentionDuration\": {\"count\": 42, \"durationType\": \"Weeks\"}}";
    private static final String MONTHLY = "\"monthlySchedule\": {\"retentionScheduleFormatType\": \"Weekly\", "
            + "\"retentionScheduleWeekly\": {\"daysOfTheWeek\": [\"Sunday\"], \"weeksOfTheMonth\": [\"First\"]}, "
            + "\"retentionTimes\": " + T + ", \"retentionDuration\": {\"count\": 7, \"durationType\": \"Months\"}}";
    private static final String YEARLY = "\"yearlySchedule\": {\"retentionScheduleFormatType\": \"Daily\", "
            + "\"monthsOfYear\": [\"January\"], \"retentionScheduleDaily\": {\"daysOfTheMonth\": [{\"date\": 1, "
            + "\"isLast\": false}, {\"date\": 0, \"isLast\": true}]}, \"retentionTimes\": " + T
            + ", \"retentionDuration\": {\"count\": 7, \"durationType\": \"Years\"}}";

    private static final String BAD_INPUT = "BMSUserErrorInvalidPolicyInput";
    private static final String BAD_PARAMETER = "UserErrorInvalidRequestParameter";
    private static final String INSTANT_TOO_LONG = "BMSUserErrorInstantRPRetentionExceedsVaultedRetention";

    private static final String INSTANT = "properties.instantRpRetentionRangeInDays";
    private static final String V2_SUNDAY = "\"scheduleRunFrequency\": \"Weekly\", \"weeklySchedule\": "
            + "{\"scheduleRunDays\": [\"Sunday\"], \"scheduleRunTimes\": " + T + "}";

    @BeforeEach
    void createVault() {
        given().post("/_floci/state/reset").then().statusCode(200);
        putVault();
    }

    private static void putVault() {
        given().contentType("application/json").body("{\"location\": \"eastus2\", \"sku\": {\"name\": \"Standard\"}, "
                + "\"properties\": {\"publicNetworkAccess\": \"Enabled\"}}")
                .when().put(VAULT + "?api-version=2025-08-01").then().statusCode(201);
    }

    private static String policy(String type, String schedule, String retention, String extra) {
        return "{\"backupManagementType\": \"AzureIaasVM\", \"timeZone\": \"UTC\", \"policyType\": \"" + type
                + "\", \"schedulePolicy\": {\"schedulePolicyType\": \"SimpleSchedulePolicy"
                + ("V2".equals(type) ? "V2" : "") + "\", " + schedule + "}, \"retentionPolicy\": "
                + "{\"retentionPolicyType\": \"LongTermRetentionPolicy\", " + retention + "}" + extra + "}";
    }

    private static String v1(String schedule, String retention) {
        return policy("V1", schedule, retention, "");
    }

    private static String v2(String schedule, String retention) {
        return policy("V2", schedule, retention, "");
    }

    private static String daily(int days) {
        return "\"dailySchedule\": {\"retentionTimes\": " + T + ", \"retentionDuration\": {\"count\": " + days
                + ", \"durationType\": \"Days\"}}";
    }

    private static String hourly(int interval, int duration) {
        return "\"scheduleRunFrequency\": \"Hourly\", \"hourlySchedule\": {\"interval\": " + interval
                + ", \"scheduleWindowStartTime\": \"2026-01-01T23:00:00Z\", \"scheduleWindowDuration\": " + duration
                + "}";
    }

    private static String instant(int days) {
        return ", \"instantRpRetentionRangeInDays\": " + days;
    }

    private static Response put(String name, String properties) {
        return given().contentType("application/json").body("{\"properties\": " + properties + "}")
                .when().put(POLICIES + "/" + name + API);
    }

    private static Response get(String name) {
        return given().when().get(POLICIES + "/" + name + API);
    }

    private static void refuses(Response response, String code) {
        response.then().statusCode(400).body("error.code", equalTo(code));
    }

    private static void immutability(String state) {
        given().contentType("application/json").body("{\"properties\": {\"securitySettings\": "
                + "{\"immutabilitySettings\": {\"state\": \"" + state + "\"}}}}")
                .when().patch(VAULT + "?api-version=2025-08-01").then().statusCode(202);
    }

    @Test
    void aNewVaultHasThreePolicies() {
        given().when().get(POLICIES + API).then().statusCode(200).body("value.name",
                containsInAnyOrder("HourlyLogBackup", "DefaultPolicy", "EnhancedPolicy"));
        LocalDate tomorrow = LocalDate.now(ZoneOffset.UTC).plusDays(1);
        Map<String, Object> standard = get("DefaultPolicy").path("properties");
        String time = String.valueOf(((Map<?, ?>) standard.get("schedulePolicy")).get("scheduleRunTimes"));
        assertEquals("[" + tomorrow + "T03:30:00Z]", time);
        get("DefaultPolicy").then().statusCode(200)
                .body("id", equalTo(POLICIES + "/DefaultPolicy"))
                .body("type", equalTo("Microsoft.RecoveryServices/vaults/backupPolicies"))
                .body("properties.policyType", equalTo("V1"))
                .body("properties.instantRPDetails", equalTo(Map.of()))
                .body("properties.schedulePolicy.scheduleWeeklyFrequency", equalTo(0))
                .body("properties.retentionPolicy.dailySchedule.retentionDuration.count", equalTo(30))
                .body("properties.instantRpRetentionRangeInDays", equalTo(2))
                .body("properties.protectedItemsCount", equalTo(0));
        get("EnhancedPolicy").then().statusCode(200)
                .body("properties.policyType", equalTo("V2"))
                .body("properties.schedulePolicy.hourlySchedule", equalTo(Map.of("interval", 4,
                        "scheduleWindowStartTime", tomorrow + "T08:00:00Z", "scheduleWindowDuration", 12)))
                .body("properties.instantRpRetentionRangeInDays", equalTo(2));
        get("HourlyLogBackup").then().statusCode(200)
                .body("properties.backupManagementType", equalTo("AzureWorkload"))
                .body("properties.workLoadType", equalTo("SQLDataBase"))
                .body("properties.subProtectionPolicy.policyType", contains("Full", "Log"));
    }

    @Test
    void theListIsFilteredByManagementType() {
        String filter = "$filter";
        given().queryParam(filter, "backupManagementType eq 'AzureWorkload'").when().get(POLICIES + API)
                .then().statusCode(200).body("value.name", contains("HourlyLogBackup"));
        given().queryParam(filter, "backupManagementType eq 'AzureIaasVM'").when().get(POLICIES + API)
                .then().body("value.name", containsInAnyOrder("DefaultPolicy", "EnhancedPolicy"));
        refuses(given().queryParam(filter, "backupManagementType eq 'Nope'").when().get(POLICIES + API),
                "UserErrorBackupManagementTypeIsInvalid");
    }

    @Test
    void aFullPolicyIsAnsweredAsAzureDoes() {
        put("full", policy("V1", V1_DAILY, daily(10) + "," + WEEKLY + "," + MONTHLY + "," + YEARLY, instant(3)
                + ", \"instantRPDetails\": {\"azureBackupRGNamePrefix\": \"pre\", \"azureBackupRGNameSuffix\": "
                + "\"suf\"}")).then().statusCode(200)
                .body("id", equalTo(POLICIES + "/full"))
                .body("properties.instantRPDetails", equalTo(Map.of("azureBackupRGNamePrefix", "pre",
                        "azureBackupRGNameSuffix", "suf")))
                .body("properties.schedulePolicy", equalTo(Map.of("schedulePolicyType", "SimpleSchedulePolicy",
                        "scheduleRunFrequency", "Daily", "scheduleRunTimes", List.of("2026-01-01T23:00:00Z"),
                        "scheduleWeeklyFrequency", 0)))
                .body("properties.retentionPolicy.weeklySchedule.retentionDuration.count", equalTo(42))
                .body("properties.retentionPolicy.monthlySchedule.retentionScheduleWeekly.weeksOfTheMonth",
                        contains("First"))
                .body("properties.retentionPolicy.yearlySchedule.monthsOfYear", contains("January"))
                .body("properties.instantRpRetentionRangeInDays", equalTo(3))
                .body("properties", not(hasKey("tieringPolicy")))
                .body("properties", not(hasKey("snapshotConsistencyType")));
        assertEquals(get("full").asString(), get("FULL").asString());
    }

    @Test
    void anEnhancedPolicyKeepsSevenDaysAtHand() {
        put("enhanced", policy("V2", hourly(4, 12), daily(10),
                ", \"snapshotConsistencyType\": \"OnlyCrashConsistent\"")).then().statusCode(200)
                .body("properties.policyType", equalTo("V2"))
                .body("properties.snapshotConsistencyType", equalTo("OnlyCrashConsistent"))
                .body("properties.instantRpRetentionRangeInDays", equalTo(7))
                .body("properties.schedulePolicy", not(hasKey("scheduleWeeklyFrequency")));
    }

    @Test
    void aTieringPolicyIsKeptWhenAWriteLeavesItOut() {
        String tiering = ", \"tieringPolicy\": {\"ArchivedRP\": {\"tieringMode\": \"DoNotTier\", \"duration\": 0, "
                + "\"durationType\": \"Invalid\"}}";
        put("daily", policy("V1", V1_DAILY, daily(10), tiering)).then().statusCode(200);
        put("daily", v1(V1_DAILY, daily(20))).then().statusCode(200)
                .body("properties.tieringPolicy.ArchivedRP.tieringMode", equalTo("DoNotTier"))
                .body("properties.retentionPolicy.dailySchedule.retentionDuration.count", equalTo(20));
        refuses(put("daily", policy("V1", V1_DAILY, daily(20), tiering.replace("DoNotTier", "Nope"))),
                BAD_PARAMETER);
    }

    /** Recorded for 7 and 12 months; the limit between them is the documented 6 months in the archive tier. */
    @ParameterizedTest
    @CsvSource({"12, 3, Months,", "12, 90, Days,", "9, 3, Months,", "8, 3, Months, " + BAD_INPUT,
        "9, 100, Days, " + BAD_INPUT,
        "7, 3, Months, " + BAD_INPUT, "12, 2, Months, " + BAD_INPUT, "12, 89, Days, " + BAD_INPUT,
        "12, 3, Invalid, " + BAD_INPUT})
    void archivedBackupsStayForSixMonths(int months, int after, String unit, String code) {
        String tiering = ", \"tieringPolicy\": {\"ArchivedRP\": {\"tieringMode\": \"TierAfter\", \"duration\": " + after
                + ", \"durationType\": \"" + unit + "\"}}";
        String monthly = MONTHLY.replaceFirst("\"count\": \\d+", "\"count\": " + months);
        answers(put("tiered", policy("V1", V1_DAILY, daily(10) + "," + monthly, tiering)), code);
        refuses(put("short", policy("V1", V1_DAILY, daily(10), tiering)), BAD_INPUT);
        answers(put("yearly", policy("V1", V1_DAILY, daily(10) + "," + YEARLY, tiering)),
                code == null || months < 12 ? null : code);
    }

    @Test
    void aTierWithoutADurationIsAnsweredWithNone() {
        put("tiered", policy("V1", V1_DAILY, daily(10) + "," + MONTHLY,
                ", \"tieringPolicy\": {\"ArchivedRP\": {\"tieringMode\": \"TierRecommended\"}}")).then().statusCode(200)
                .body("properties.tieringPolicy.ArchivedRP", equalTo(Map.of("tieringMode", "TierRecommended",
                        "duration", 0, "durationType", "Invalid")));
    }

    @ParameterizedTest
    @CsvSource({"6, " + BAD_INPUT, "10000, " + BAD_INPUT, "7,", "9999,"})
    void dailyBackupsAreKept7To9999Days(int days, String code) {
        answers(put("days", v1(V1_DAILY, daily(days))), code);
    }

    @ParameterizedTest
    @CsvSource({"1188, 99,", "1189, 99, " + BAD_INPUT, "1188, 100, " + BAD_INPUT})
    void monthlyAndYearlyBackupsHaveALongestRetention(int months, int years, String code) {
        String retention = MONTHLY.replaceFirst("\"count\": \\d+", "\"count\": " + months) + ","
                + YEARLY.replaceFirst("\"count\": \\d+", "\"count\": " + years);
        answers(put("long", v1(V1_DAILY, daily(10) + "," + retention)), code);
    }

    /** Azure's answer to a fraction is not recorded. The last duration is 104 days if 32 bits overflow. */
    @Test
    void numbersAreWhole() {
        refuses(put("whole", v1(V1_DAILY, daily(10).replace("10", "10.5"))), BAD_INPUT);
        refuses(put("whole", v1(V1_DAILY, daily(10) + "," + YEARLY.replace("\"date\": 1", "\"date\": 1.5"))),
                BAD_INPUT);
        refuses(put("whole", policy("V1", V1_DAILY, daily(10), instant(2).replace("2", "2.5"))), BAD_PARAMETER);
        refuses(put("whole", v2(hourly(4, 12).replace("\"interval\": 4", "\"interval\": 4.5"), daily(10))),
                BAD_INPUT);
        refuses(put("whole", v2(hourly(4, 12).replace("\"scheduleWindowDuration\": 12",
                "\"scheduleWindowDuration\": 12.5"), daily(10))), BAD_INPUT);
        for (String tier : List.of("\"TierAfter\", \"duration\": 90.5, \"durationType\": \"Days\"",
                "\"DoNotTier\", \"duration\": 0.5, \"durationType\": \"Invalid\"",
                "\"TierAfter\", \"duration\": 143165580, \"durationType\": \"Months\"")) {
            refuses(put("whole", policy("V1", V1_DAILY, daily(10) + "," + YEARLY,
                    ", \"tieringPolicy\": {\"ArchivedRP\": {\"tieringMode\": " + tier + "}}")), BAD_INPUT);
        }
        get("whole").then().statusCode(404);
    }

    @Test
    void instantRestoreIsShorterThanTheWeeklyRetention() {
        String week = WEEKLY.replaceFirst("\"count\": \\d+", "\"count\": 1");
        String sunday = "\"scheduleRunFrequency\": \"Weekly\", \"weeklySchedule\": {\"scheduleRunDays\": "
                + "[\"Sunday\"], \"scheduleRunTimes\": " + T + "}";
        put("weekly", policy("V2", sunday, week, instant(6))).then().statusCode(200);
        refuses(put("weekly", policy("V2", sunday, week, instant(7))), INSTANT_TOO_LONG);
    }

    @Test
    void aNewVaultHasNoPolicyOfADeletedOne() {
        put("mine", v1(V1_DAILY, daily(10))).then().statusCode(200);
        given().when().delete(VAULT + "?api-version=2025-08-01").then().statusCode(202);
        putVault();
        get("mine").then().statusCode(404);
    }

    @ParameterizedTest
    @CsvSource({"V1, 0, " + BAD_PARAMETER, "V1, 1,", "V1, 5,", "V1, 6, " + BAD_PARAMETER, "V2, 0, " + BAD_PARAMETER,
        "V2, 1,", "V2, 9,", "V2, 10, " + INSTANT_TOO_LONG, "V2, 30, " + INSTANT_TOO_LONG,
        "V2, 31, " + BAD_PARAMETER})
    void instantRestoreHasItsOwnRange(String type, int days, String code) {
        answers(put("instant", policy(type, "V1".equals(type) ? V1_DAILY : V2_DAILY, daily(10), instant(days))), code);
    }

    /** Recorded: Azure takes 5 days or more here, also where it answers 2 to a write without them. */
    @ParameterizedTest
    @CsvSource({"V1, 1, " + BAD_PARAMETER, "V1, 2, " + BAD_PARAMETER, "V1, 4, " + BAD_PARAMETER, "V1, 5,",
        "V1, 6, " + BAD_PARAMETER, "V2, 1, " + BAD_PARAMETER, "V2, 4, " + BAD_PARAMETER, "V2, 5,", "V2, 30,",
        "V2, 31, " + BAD_PARAMETER})
    void instantRestoreOfAWeeklyPolicyIsAtLeastFiveDays(String type, int days, String code) {
        answers(put("weekly", policy(type, "V1".equals(type) ? V1_SUNDAY : V2_SUNDAY, WEEKLY, instant(days))), code);
    }

    @Test
    void aWeeklyPolicyKeepsTheDaysItCouldNotBeSent() {
        put("weekly", v1(V1_SUNDAY, WEEKLY)).then().statusCode(200).body(INSTANT, equalTo(2));
        put("weekly", v1(V1_SUNDAY, WEEKLY)).then().statusCode(200).body(INSTANT, equalTo(2));
        refuses(put("weekly", policy("V1", V1_SUNDAY, WEEKLY, instant(2))), BAD_PARAMETER);

        put("change", policy("V1", V1_DAILY, daily(30), instant(3))).then().statusCode(200);
        put("change", v1(V1_SUNDAY, WEEKLY)).then().statusCode(200).body(INSTANT, equalTo(3));
        put("change", policy("V1", V1_SUNDAY, WEEKLY, instant(5))).then().statusCode(200).body(INSTANT, equalTo(5));
        put("change", v1(V1_DAILY, daily(30))).then().statusCode(200).body(INSTANT, equalTo(5));
    }

    /** Azure documents 17 days as the longest for every 4 hours of a day, but it took 30 for each of these. */
    @ParameterizedTest
    @CsvSource({"4, 24", "4, 12", "4, 4", "6, 24", "8, 24", "12, 24"})
    void anHourlyPolicyTakesThirtyDaysOfInstantRestore(int interval, int duration) {
        put("hourly", policy("V2", hourly(interval, duration), daily(40), instant(30))).then().statusCode(200)
                .body(INSTANT, equalTo(30));
    }

    @Test
    void onlyAV1PolicyKeepsItsInstantRestoreDays() {
        put("enhanced", policy("V2", V2_DAILY, daily(30), instant(20) + ", \"snapshotConsistencyType\": "
                + "\"OnlyCrashConsistent\", \"instantRPDetails\": {\"azureBackupRGNamePrefix\": \"pre\"}"))
                .then().statusCode(200)
                .body("properties.instantRPDetails.azureBackupRGNamePrefix", equalTo("pre"));
        put("enhanced", v2(V2_DAILY, daily(30))).then().statusCode(200)
                .body("properties.instantRpRetentionRangeInDays", equalTo(7))
                .body("properties.instantRPDetails", equalTo(Map.of()))
                .body("properties", not(hasKey("snapshotConsistencyType")));
        put("instant", policy("V1", V1_DAILY, daily(10), instant(5))).then().statusCode(200);
        put("instant", v1(V1_DAILY, daily(9))).then().statusCode(200)
                .body("properties.instantRpRetentionRangeInDays", equalTo(5));
        put("instant", policy("V1", V1_DAILY, daily(9), instant(1))).then()
                .body("properties.instantRpRetentionRangeInDays", equalTo(1));
    }

    @ParameterizedTest
    @CsvSource({"4, 4,", "4, 10,", "4, 24,", "6, 12,", "8, 24,", "12, 24,", "12, 12,",
        "12, 4, " + BAD_INPUT, "2, 10, " + BAD_INPUT, "5, 10, " + BAD_INPUT, "4, 2, " + BAD_INPUT, "4, 28, " + BAD_INPUT})
    void hourlySchedulesHaveFixedIntervals(int interval, int duration, String code) {
        answers(put("hourly", v2(hourly(interval, duration), daily(10))), code);
    }

    private static void answers(Response response, String code) {
        if (code == null) {
            response.then().statusCode(200);
        } else {
            refuses(response, code);
        }
    }

    @Test
    void aWeeklyScheduleKeepsWeeklyBackupsOfItsDays() {
        put("weekly", v1(V1_SUNDAY, WEEKLY)).then().statusCode(200)
                .body("properties.schedulePolicy.scheduleRunDays", contains("Sunday"))
                .body("properties.instantRpRetentionRangeInDays", equalTo(2));
        put("weekly2", v2("\"scheduleRunFrequency\": \"Weekly\", \"weeklySchedule\": {\"scheduleRunDays\": "
                + "[\"Sunday\"], \"scheduleRunTimes\": " + T + "}", WEEKLY)).then().statusCode(200);
        refuses(put("bad", v1(V1_SUNDAY, daily(10) + "," + WEEKLY)), BAD_INPUT);
        refuses(put("bad", v1(V1_SUNDAY, MONTHLY)), BAD_INPUT);
        refuses(put("bad", v1(V1_SUNDAY.replace("Sunday", "Monday"), WEEKLY)), BAD_INPUT);
        refuses(put("bad", v1(V1_SUNDAY.replace("\"scheduleRunDays\": [\"Sunday\"], ", ""), WEEKLY)), BAD_INPUT);
        refuses(put("bad", v1(V1_DAILY, WEEKLY)), BAD_INPUT);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "\"count\": 42             | \"count\": 0",
        "\"count\": 42             | \"count\": 6000",
        "\"Sunday\"                | \"Funday\"",
        "\"durationType\": \"Weeks\" | \"durationType\": \"Days\"",
        "\"durationType\": \"Months\" | \"durationType\": \"Years\"",
        "\"First\"                 | \"Fifth\"",
        "\"January\"               | \"Smarch\"",
        "\"date\": 1               | \"date\": 32",
        "\"isLast\": true          | \"isLast\": false"
    })
    void aBadRetentionScheduleIsRefused(String good, String bad) {
        String policy = v1(V1_DAILY, daily(10) + "," + WEEKLY + "," + MONTHLY + "," + YEARLY);
        put("retention", policy).then().statusCode(200);
        assertEquals(true, policy.contains(good));
        refuses(put("retention", policy.replace(good, bad)), BAD_INPUT);
    }

    @Test
    void backupsStartOnTheHourOrHalfPast() {
        String policy = v1(V1_DAILY, daily(10));
        put("time", policy.replace("23:00:00Z", "23:30:00Z")).then().statusCode(200);
        refuses(put("time", policy.replace("23:00:00Z", "23:07:00Z")), BAD_INPUT);
        refuses(put("time", policy.replace("23:00:00Z", "soon")), BAD_INPUT);
        // The backup and what keeps it name one time.
        refuses(put("time", policy.replaceFirst("23:00:00Z", "22:00:00Z")), BAD_INPUT);
    }

    /** What Terraform sends. */
    @Test
    void timesWithoutADateAreDated() {
        LocalDate before = LocalDate.now(ZoneOffset.UTC);
        Response written = put("terraform", policy("V1", V1_DAILY, daily(10),
                ", \"snapshotConsistencyType\": \"\"").replace("2026-01-01T23:00:00Z", "23:00:00Z"));
        written.then().statusCode(200).body("properties.snapshotConsistencyType", equalTo(""));
        List<String> days = List.of(before + "T23:00:00Z", LocalDate.now(ZoneOffset.UTC) + "T23:00:00Z");
        String time = written.path("properties.schedulePolicy.scheduleRunTimes[0]");
        assertTrue(days.contains(time), time);
        assertEquals(time, written.path("properties.retentionPolicy.dailySchedule.retentionTimes[0]"));
    }

    @Test
    void timeZonesAreTheWindowsOnes() {
        String policy = v1(V1_DAILY, daily(10));
        put("zone", policy.replace("\"UTC\"", "\"Pacific Standard Time\"")).then().statusCode(200)
                .body("properties.timeZone", equalTo("Pacific Standard Time"));
        for (String zone : List.of("America/Denver", "Mars")) {
            refuses(put("zone", policy.replace("\"UTC\"", "\"" + zone + "\"")), BAD_PARAMETER);
        }
        refuses(put("zone", policy.replace("\"timeZone\": \"UTC\", ", "")), BAD_PARAMETER);
    }

    @Test
    void theTypeAndTheScheduleBelongTogether() {
        refuses(put("type", policy("V1", V1_DAILY, daily(10), "").replace("SimpleSchedulePolicy",
                "SimpleSchedulePolicyV2")), BAD_PARAMETER);
        refuses(put("type", v2(V2_DAILY, daily(10)).replace("\"policyType\": \"V2\", ", "")), BAD_PARAMETER);
        refuses(put("type", policy("V1", V1_DAILY, daily(10),
                ", \"snapshotConsistencyType\": \"OnlyCrashConsistent\"")), BAD_INPUT);
        refuses(put("type", "{\"timeZone\": \"UTC\"}"), BAD_PARAMETER);
        refuses(put("type", "{\"backupManagementType\": \"AzureIaasVM\", \"timeZone\": \"UTC\"}"), BAD_PARAMETER);
        refuses(put("type", "{\"backupManagementType\": \"Nope\"}"), BAD_PARAMETER);
        refuses(put("type", v1(V1_DAILY, daily(10)).replace("LongTerm", "Simple")), BAD_PARAMETER);
        refuses(put("type", "null"), BAD_PARAMETER);
        put("type", v1(V1_DAILY, daily(10)).replace("\"policyType\": \"V1\", ", "")).then().statusCode(200)
                .body("properties", not(hasKey("policyType")))
                .body("properties.schedulePolicy.scheduleWeeklyFrequency", equalTo(0));
        // It is a V1 policy all the same.
        put("type", v1(V1_DAILY, daily(10))).then().statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab", "a_b"})
    void aBadNameIsReportedLast(String name) {
        refuses(put(name, v1(V1_DAILY, daily(6))), BAD_INPUT);
        refuses(put(name, v1(V1_DAILY, daily(10))), "UserErrorInvalidPolicyName");
    }

    @Test
    void theTypeOfAPolicyCannotChange() {
        put("typed", v2(V2_DAILY, daily(10))).then().statusCode(200);
        refuses(put("typed", v1(V1_DAILY, daily(10))), "UserErrorBMSUpdatePolicyNotSupported");
        put("other", v1(V1_DAILY, daily(10))).then().statusCode(200);
        refuses(put("other", v2(V2_DAILY, daily(10))), "UserErrorBMSUpdatePolicyNotSupported");
        // Inferred: the policy for SQL Server cannot become one for machines.
        put("HourlyLogBackup", v1(V1_DAILY, daily(10))).then().statusCode(409)
                .body("error.code", equalTo("BMSUserErrorPolicyWithSameNameAlreadyExist"));
    }

    @Test
    void anImmutableVaultRefusesAShorterRetention() {
        put("kept", v1(V1_DAILY, daily(20) + "," + WEEKLY)).then().statusCode(200);
        immutability("Unlocked");
        refuses(put("kept", v1(V1_DAILY, daily(19) + "," + WEEKLY)),
                "UserErrorModifyPolicyOrProtectionWithReducedRetentionNotSupported");
        refuses(put("kept", v1(V1_DAILY, daily(20))),
                "UserErrorModifyPolicyOrProtectionWithReducedRetentionNotSupported");
        put("kept", v1(V1_DAILY, daily(21) + "," + WEEKLY)).then().statusCode(200);
        immutability("Disabled");
        put("kept", v1(V1_DAILY, daily(7))).then().statusCode(200);
        // A policy nothing uses can be deleted from an immutable vault.
        immutability("Unlocked");
        given().when().delete(POLICIES + "/kept" + API).then().statusCode(200);
    }

    @Test
    void aPolicyIsDeletedOnce() {
        given().when().delete(POLICIES + "/EnhancedPolicy" + API).then().statusCode(200).body(emptyString());
        get("EnhancedPolicy").then().statusCode(404).body("$", equalTo(Map.of()));
        given().when().delete(POLICIES + "/EnhancedPolicy" + API).then().statusCode(400)
                .body("error.code", equalTo("BMSUserErrorPolicyObjectNotFound"))
                .body("error.message", equalTo("Policy not found. Make sure the policy exists."));
        given().when().post(POLICIES + "/HourlyLogBackup" + API).then().statusCode(404);
    }

    @Test
    void theDefaultPoliciesCanBeDeleted() {
        given().when().delete(POLICIES + "/DefaultPolicy" + API).then().statusCode(200).body(emptyString());
        get("DefaultPolicy").then().statusCode(404);
    }

    /** floci-az's own answer: Azure has policies for other workloads. */
    @Test
    void aPolicyForAnotherWorkloadIsNotImplemented() {
        put("files", "{\"backupManagementType\": \"AzureStorage\"}").then().statusCode(501)
                .body("error.code", equalTo("NotImplemented"));
    }
}
