package io.floci.az.services.iothub.routing;

import io.floci.az.services.iothub.mqtt.IotHubRef;
import io.floci.az.services.iothub.mqtt.IotHubTelemetry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("IoT Hub routing: route conditions")
class RouteConditionTest {

    private static final String BODY = """
            {"temperature": 31.5, "unit": "C", "alarm": true, "note": null,
             "Weather": {"HistoricalData": [{"Month": "Feb"}, {"Month": "Mar"}]}}""";

    /** A JSON telemetry message from device d1 with the application properties {@code level} and {@code $custom}. */
    private static RoutingMessage message() {
        return message("application/json", "utf-8", BODY);
    }

    private static RoutingMessage message(String contentType, String contentEncoding, String body) {
        Map<String, String> system = new HashMap<>();
        if (contentType != null) {
            system.put("contentType", contentType);
        }
        if (contentEncoding != null) {
            system.put("contentEncoding", contentEncoding);
        }
        system.put("connectionDeviceId", "d1");
        system.put("messageId", "m-7");
        return new RoutingMessage(system, Map.of("level", "critical", "count", "3", "$custom", "yes"),
                body.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean matches(String condition) throws Exception {
        return RouteCondition.parse(condition).matches(message());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "true", "TRUE", "", "  ",
        "level = 'critical'", "LEVEL = \"critical\"", "level != 'low'", "level <> 'low'",
        "$connectionDeviceId = 'd1'", "$CONNECTIONDEVICEID = 'd1'", "$messageId = 'm-7'",
        "$contentType = 'application/json' AND $contentEncoding = 'utf-8'",
        "$custom = 'yes'",
        "$body.temperature > 30", "$body.temperature >= 31.5", "$body.temperature < 0x20",
        "$body.unit = 'C'", "$body.alarm = true", "$body.note = null", "IS_NULL($body.note)",
        "$body.Weather.HistoricalData[0].Month = 'Feb'", "$body.Weather.HistoricalData[1].Month = 'Mar'",
        "NOT (level = 'low')", "level = 'low' OR $body.temperature > 30", "not false and true",
        "$body.temperature * 2 = 63", "$body.temperature - 1.5 = 30", "7 % 4 = 3", "-$body.temperature < 0",
        "1e2 = 100", "is_defined(level)", "NOT IS_DEFINED(missing)", "IS_STRING(level)", "IS_NUMBER($body.temperature)",
        "IS_BOOL($body.alarm)", "IS_OBJECT($body.Weather)", "IS_ARRAY($body.Weather.HistoricalData)",
        "IS_PRIMITIVE($body.unit)", "AS_NUMBER(count) = 3", "LENGTH(level) = 8", "UPPER(level) = 'CRITICAL'",
        "LOWER('ABC') = 'abc'", "CONCAT(level, '-', $body.unit) = 'critical-C'", "SUBSTRING(level, 0, 4) = 'crit'",
        "SUBSTRING(level, 4) = 'ical'", "INDEX_OF(level, 'tic') = 3", "STARTS_WITH(level, 'cri')",
        "ENDS_WITH(level, 'cal')", "CONTAINS(level, 'itic')", "ABS(-2) = 2", "POWER(2, 3) = 8", "SQRT(16) = 4",
        "FLOOR(1.7) = 1", "CEILING(1.2) = 2", "SIGN(-5) = -1", "SQUARE(3) = 9", "'it\\'s' = \"it's\"",
        "'\\u0041' = 'A'"
    })
    void aConditionThatHoldsMatches(String condition) throws Exception {
        assertTrue(matches(condition), condition);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "false", "level = 'low'", "level = 'CRITICAL'", "missing = 'x'", "missing != 'x'", "NOT (missing = 'x')",
        "count = 3", "$body.temperature = '31.5'", "$body.Weather = 1", "$body[0] = 'x'", "$body = 1",
        "$body.Weather.HistoricalData[5].Month = 'Feb'", "$body.unit.inner = 1", "$twin.tags.x = 1",
        "topic_matches('a/b')", "null", "undefined", "'true'", "1", "AS_NUMBER(level) = 0", "1 / 0 = 1",
        "SQRT(-1) = 0", "level > 1", "true > false", "missing = 'x' OR false", "IS_DEFINED($missing)"
    })
    void aConditionThatIsFalseOrUndefinedDoesNotMatch(String condition) throws Exception {
        assertFalse(matches(condition), condition);
    }

    @Test
    void undefinedIsResolvedByAndAndOrWhenTheOtherSideDecides() throws Exception {
        assertTrue(matches("missing = 'x' OR true"));
        assertFalse(matches("missing = 'x' AND true"));
        assertTrue(matches("NOT (missing = 'x' AND false)"));
    }

    @Test
    void theBodyIsQueriedOnlyWhenItIsJsonInAUtfEncoding() throws Exception {
        RouteCondition condition = RouteCondition.parse("$body.unit = 'C'");
        assertTrue(condition.matches(message("application/json; charset=utf-8", "UTF-8", BODY)));
        assertTrue(condition.matches(message("Application/JSON", "utf-8", BODY)));
        assertFalse(condition.matches(message(null, "utf-8", BODY)));
        assertFalse(condition.matches(message("application/json", null, BODY)));
        assertFalse(condition.matches(message("text/plain", "utf-8", BODY)));
        assertFalse(condition.matches(message("application/json", "iso-8859-1", BODY)));
        assertFalse(condition.matches(message("application/json", "utf-8", "not json")));
        // The rest of the condition is still evaluated.
        assertTrue(RouteCondition.parse("$body.unit = 'C' OR level = 'critical'")
                .matches(message("text/plain", "utf-8", BODY)));
    }

    @Test
    void aUtf16BodyIsDecodedAsUtf16() throws Exception {
        Map<String, String> system = Map.of("contentType", "application/json", "contentEncoding", "utf-16");
        RoutingMessage utf16 = new RoutingMessage(system, Map.of(),
                "{\"unit\": \"C\"}".getBytes(StandardCharsets.UTF_16));
        assertTrue(RouteCondition.parse("$body.unit = 'C'").matches(utf16));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "level =", "= 'x'", "level = 'x", "(level = 'x'", "level = 'x')", "level == 'x'", "level = 'x' AND",
        "NO_SUCH_FUNCTION(level)", "LENGTH()", "LENGTH(level, level)", "SUBSTRING(level)", "$", "$body.",
        "$body[x]", "level = 'x' level = 'y'", "0x", "1.2.3 = 1", "'\\q' = 'x'", "#"
    })
    void aConditionOutsideTheSyntaxIsRefused(String condition) {
        RouteCondition.InvalidCondition refused = assertThrows(RouteCondition.InvalidCondition.class,
                () -> RouteCondition.parse(condition));
        assertTrue(refused.getMessage().contains("is not valid routing query syntax"), refused.getMessage());
    }

    @Test
    void negativeZeroIsZero() throws Exception {
        assertTrue(matches("-0 = 0"));
        assertFalse(matches("-0 < 0"));
        assertTrue(matches("-0 >= 0"));
        RoutingMessage body = message("application/json", "utf-8", "{\"temp\": -0.0}");
        assertTrue(RouteCondition.parse("$body.temp = 0").matches(body));
    }

    @Test
    void aConditionTooDeepOrTooLargeIsRefusedRatherThanExhaustingTheStack() throws Exception {
        String deep = "(".repeat(RouteCondition.MAX_DEPTH) + "true" + ")".repeat(RouteCondition.MAX_DEPTH);
        assertThrows(RouteCondition.InvalidCondition.class, () -> RouteCondition.parse(deep));
        assertThrows(RouteCondition.InvalidCondition.class, () -> RouteCondition.parse("(".repeat(50_000)));
        assertThrows(RouteCondition.InvalidCondition.class, () -> RouteCondition.parse("NOT ".repeat(50_000) + "true"));
        assertThrows(RouteCondition.InvalidCondition.class, () -> RouteCondition.parse("-".repeat(50_000) + "1 = 1"));
        assertThrows(RouteCondition.InvalidCondition.class,
                () -> RouteCondition.parse(String.join(" AND ", Collections.nCopies(50_000, "true"))));
        // Just inside the limits, a condition parses and evaluates.
        String nested = "(".repeat(RouteCondition.MAX_DEPTH - 1) + "true" + ")".repeat(RouteCondition.MAX_DEPTH - 1);
        assertTrue(matches(nested));
        assertTrue(matches(String.join(" AND ", Collections.nCopies(RouteCondition.MAX_VALUES, "true"))));
    }

    @Test
    void stringFunctionsStopAtTheirBudgets() throws Exception {
        String big = "x".repeat(200 * 1024);
        RoutingMessage message = message("application/json", "utf-8", "{\"s\": \"" + big + "\"}");
        // One result may be at most 256 KB.
        assertFalse(RouteCondition.parse("IS_DEFINED(CONCAT($body.s, $body.s))").matches(message));
        assertTrue(RouteCondition.parse("LENGTH(CONCAT($body.s, 'y')) = " + (big.length() + 1)).matches(message));
        // Across every route, one message's functions may build STRING_BUDGET characters, then answer undefined.
        message = message("application/json", "utf-8", "{\"s\": \"" + big + "\"}");
        RouteCondition lower = RouteCondition.parse("IS_DEFINED(LOWER($body.s))");
        long fits = RoutingMessage.STRING_BUDGET / big.length();
        for (long i = 0; i < fits; i++) {
            assertTrue(lower.matches(message));
        }
        assertFalse(lower.matches(message), "the budget is spent");
        assertTrue(lower.matches(message("application/json", "utf-8", "{\"s\": \"" + big + "\"}")),
                "another message has its own budget");
    }

    @Test
    void everyStringFunctionKeepsItsResultWithinTheCap() throws Exception {
        String over = "x".repeat(RouteCondition.MAX_STRING + 1);
        RoutingMessage message = message("application/json", "utf-8", "{\"s\": \"" + over + "\"}");
        for (String function : List.of("LOWER($body.s)", "UPPER($body.s)", "SUBSTRING($body.s, 0)")) {
            assertFalse(RouteCondition.parse("IS_DEFINED(" + function + ")").matches(message), function);
        }
        // UPPER can lengthen a string: its result, not its input, is measured.
        String eszett = "ß".repeat(RouteCondition.MAX_STRING / 2 + 1);
        RoutingMessage german = message("application/json", "utf-8", "{\"s\": \"" + eszett + "\"}");
        assertFalse(RouteCondition.parse("IS_DEFINED(UPPER($body.s))").matches(german));
        assertTrue(RouteCondition.parse("IS_DEFINED(LOWER($body.s))").matches(german));
        // A condition cannot carry a string longer than the cap.
        assertThrows(RouteCondition.InvalidCondition.class, () -> RouteCondition.parse("LOWER('" + over + "') = 'x'"));
    }

    @Test
    void concatTakesTwoArgumentsOrMoreAndANumberMustBeFinite() throws Exception {
        assertThrows(RouteCondition.InvalidCondition.class, () -> RouteCondition.parse("CONCAT('a') = 'a'"));
        assertTrue(matches("CONCAT('a', 'b') = 'ab'"));
        assertThrows(RouteCondition.InvalidCondition.class, () -> RouteCondition.parse("1e999 > 1"));
        RoutingMessage huge = message("application/json", "utf-8", "{\"n\": 1e999}");
        assertFalse(RouteCondition.parse("IS_DEFINED($body.n)").matches(huge), "a body number past double is undefined");
    }

    @Test
    void aBodyWithAnythingAfterItsJsonIsNotQueried() throws Exception {
        RouteCondition condition = RouteCondition.parse("$body.t = 50");
        assertTrue(condition.matches(message("application/json", "utf-8", "{\"t\": 50}  ")));
        assertFalse(condition.matches(message("application/json", "utf-8", "{\"t\": 50} {}")));
    }

    @Test
    void theHubStampsTheDeviceGenerationAuthMethodAndCreationTime() throws Exception {
        IotHubRef hub = new IotHubRef("AzureCloud", "hub", 1);
        IotHubTelemetry telemetry = new IotHubTelemetry(hub, "d1", "638700000000000000", new byte[0],
                Map.of("ctime", "2026-12-03T10:00:00Z"), Map.of(), Instant.now(), "m1");
        RoutingMessage message = RoutingMessage.of(telemetry);
        assertTrue(RouteCondition.parse("$connectionDeviceGenerationId = '638700000000000000'").matches(message));
        assertTrue(RouteCondition.parse("STARTS_WITH($connectionAuthMethod, '{\"scope\":\"device\"')").matches(message));
        assertTrue(RouteCondition.parse("$creation-time-utc = '2026-12-03T10:00:00Z'").matches(message));
        assertFalse(RouteCondition.parse("IS_DEFINED($connectionDeviceGenerationId)")
                .matches(RoutingMessage.of(new IotHubTelemetry(hub, "d1", null, new byte[0], Map.of(), Map.of(),
                        Instant.now(), "m2"))), "a message whose generation is not known has none");
    }
}
