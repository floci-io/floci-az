package io.floci.az.services.servicebus;

import io.floci.az.core.AmqpManagementReply;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.apache.qpid.proton.amqp.DescribedType;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.messaging.AmqpValue;
import org.apache.qpid.proton.amqp.messaging.ApplicationProperties;
import org.apache.qpid.proton.message.Message;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The AMQP rule operations read and write the rules the management plane keeps: what one adds,
 * the other lists, and the replies decode as the Azure SDKs decode them.
 */
@QuarkusTest
class ServiceBusRuleOperationsTest {

    private static final String API = "?api-version=2024-01-01";
    private static final String NS = "/subscriptions/17800000-0000-4000-8000-000000000001/resourceGroups/rg"
            + "/providers/Microsoft.ServiceBus/namespaces/sbns-rules";
    private static final String RULES = NS + "/topics/orders/subscriptions/audit/rules";
    private static final String NODE = "orders/Subscriptions/audit/$management";

    @Inject
    ServiceBusRuleOperations operations;

    @BeforeEach
    void createSubscription() {
        given().post("/_floci/state/reset").then().statusCode(200);
        put(NS, "{\"location\": \"eastus\", \"sku\": {\"name\": \"Standard\"}}").then().statusCode(201);
        put(NS + "/topics/orders", "{\"properties\": {}}").then().statusCode(200);
        put(NS + "/topics/orders/subscriptions/audit", "{\"properties\": {}}").then().statusCode(200);
    }

    @Test
    void aNewSubscriptionListsItsDefaultRuleAsATrueFilter() {
        Message reply = send(ServiceBusRuleOperations.ENUMERATE_RULES, NODE, Map.of("top", 100, "skip", 0));

        assertEquals(200, status(reply));
        List<DescribedType> rules = rules(reply);
        assertEquals(1, rules.size());
        List<?> rule = fields(rules.getFirst(), ServiceBusRuleOperations.RULE_DESCRIPTION);
        fields(rule.get(0), ServiceBusRuleOperations.TRUE_FILTER);
        fields(rule.get(1), ServiceBusRuleOperations.EMPTY_RULE_ACTION);
        assertEquals("$Default", rule.get(2));
        assertInstanceOf(Date.class, rule.get(3));
    }

    @Test
    void rulesAddedOverAmqpAreTheRulesTheManagementPlaneServes() {
        Map<String, Object> correlation = new HashMap<>();
        correlation.put("correlation-id", "c-1");
        correlation.put("label", "created");
        correlation.put("message-id", null);
        correlation.put("properties", Map.of("region", "eu", "priority", 5, "urgent", true));
        assertEquals(200, status(send(ServiceBusRuleOperations.ADD_RULE, NODE, Map.of("rule-name", "by-correlation",
                "rule-description", Map.of("correlation-filter", correlation)))));
        Map<String, Object> sql = new HashMap<>();
        sql.put("sql-filter", Map.of("expression", "amount > 10"));
        sql.put("sql-rule-action", Map.of("expression", "SET flagged = TRUE"));
        assertEquals(200, status(send(ServiceBusRuleOperations.ADD_RULE, NODE,
                Map.of("rule-name", "by-sql", "rule-description", sql))));

        given().get(RULES + API).then().statusCode(200)
                .body("value.name", containsInAnyOrder("$Default", "by-correlation", "by-sql"));
        given().get(RULES + "/by-sql" + API).then().statusCode(200)
                .body("properties.sqlFilter.sqlExpression", equalTo("amount > 10"));

        List<DescribedType> rules = rules(send(ServiceBusRuleOperations.ENUMERATE_RULES, NODE, Map.of("top", 100)));
        assertEquals(3, rules.size());
        List<?> correlationRule = fields(rules.get(1), ServiceBusRuleOperations.RULE_DESCRIPTION);
        assertEquals("by-correlation", correlationRule.get(2));
        List<?> filter = fields(correlationRule.get(0), ServiceBusRuleOperations.CORRELATION_FILTER);
        assertEquals("c-1", filter.get(0));
        assertNull(filter.get(1));
        assertEquals("created", filter.get(4));
        assertEquals(Map.of("region", "eu", "priority", 5, "urgent", true), filter.get(8));
        List<?> sqlRule = fields(rules.get(2), ServiceBusRuleOperations.RULE_DESCRIPTION);
        assertEquals(List.of("amount > 10", 20), fields(sqlRule.get(0), ServiceBusRuleOperations.SQL_FILTER));
        assertEquals(List.of("SET flagged = TRUE", 20), fields(sqlRule.get(1), ServiceBusRuleOperations.SQL_RULE_ACTION));
    }

    @Test
    void enumerateRulesPagesWithSkipAndTop() {
        add("second", "a = 1");

        List<DescribedType> page = rules(send(ServiceBusRuleOperations.ENUMERATE_RULES, NODE, Map.of("skip", 1, "top", 1)));

        assertEquals(1, page.size());
        assertEquals("second", fields(page.getFirst(), ServiceBusRuleOperations.RULE_DESCRIPTION).get(2));
        assertEquals(204, status(send(ServiceBusRuleOperations.ENUMERATE_RULES, NODE, Map.of("skip", 2, "top", 1))));
    }

    @Test
    void removingARuleDropsItFromTheManagementPlane() {
        assertEquals(200, status(send(ServiceBusRuleOperations.REMOVE_RULE, NODE, Map.of("rule-name", "$default"))));

        given().get(RULES + API).then().statusCode(200).body("value.size()", equalTo(0));
        assertEquals(204, status(send(ServiceBusRuleOperations.ENUMERATE_RULES, NODE, Map.of("top", 100))));
    }

    /** The name check and the write run as one step, so of two racing adds of one name, in any case, one fails. */
    @Test
    void concurrentAddsOfOneNameLetOnlyOneSucceed() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                String name = "racing-" + attempt;
                List<Integer> statuses = new ArrayList<>();
                for (Future<Message> reply : executor.invokeAll(List.<Callable<Message>>of(
                        () -> add(name, "a = 1"), () -> add(name.toUpperCase(Locale.ROOT), "a = 2")))) {
                    statuses.add(status(reply.get()));
                }
                assertEquals(List.of(200, 409), statuses.stream().sorted().toList());
            }
        } finally {
            executor.shutdownNow();
        }
        given().get(RULES + API).then().statusCode(200).body("value.size()", equalTo(6));
    }

    @Test
    void errorsCarryTheConditionsTheSdksMapToExceptions() {
        Message duplicate = add("$Default", "1=1");
        assertEquals(409, status(duplicate));
        assertEquals(Symbol.valueOf("com.microsoft:entity-already-exists"), condition(duplicate));

        Message missing = send(ServiceBusRuleOperations.REMOVE_RULE, NODE, Map.of("rule-name", "missing"));
        assertEquals(404, status(missing));
        assertEquals(Symbol.valueOf("amqp:not-found"), condition(missing));

        Message noSubscription = send(ServiceBusRuleOperations.ENUMERATE_RULES, "orders/Subscriptions/none/$management",
                Map.of("top", 100));
        assertEquals(404, status(noSubscription));

        Message unsupported = send(ServiceBusRuleOperations.ADD_RULE, NODE, Map.of("rule-name", "by-to",
                "rule-description", Map.of("correlation-filter", Map.of("to", "somewhere"))));
        assertEquals(400, status(unsupported));
        assertEquals(Symbol.valueOf("com.microsoft:argument-error"), condition(unsupported));

        Message longName = add("r".repeat(51), "1=1");
        assertEquals(400, status(longName));
        assertEquals(Symbol.valueOf("com.microsoft:argument-error"), condition(longName));
        given().get(RULES + API).then().statusCode(200).body("value.name", containsInAnyOrder("$Default"));
    }

    private Message add(String name, String expression) {
        return send(ServiceBusRuleOperations.ADD_RULE, NODE, Map.of("rule-name", name,
                "rule-description", Map.of("sql-filter", Map.of("expression", expression))));
    }

    /** Sends a request as the plugin forwards it, and decodes the reply from its encoded form. */
    private Message send(String operation, String node, Map<String, Object> body) {
        Message request = Message.Factory.create();
        request.setMessageId("request-1");
        request.setApplicationProperties(new ApplicationProperties(Map.of("operation", operation,
                ServiceBusRuleResponder.REPLY_ADDRESS_PROPERTY, node, "floci_connection_id", "connection-1")));
        request.setBody(new AmqpValue(body));

        byte[] encoded = AmqpManagementReply.encode(operations.replyTo("sbns-rules", request));
        Message reply = Message.Factory.create();
        reply.decode(encoded, 0, encoded.length);
        assertEquals("request-1", reply.getCorrelationId());
        assertEquals("connection-1", reply.getApplicationProperties().getValue().get("floci_connection_id"));
        return reply;
    }

    private static int status(Message reply) {
        return (Integer) reply.getApplicationProperties().getValue().get("statusCode");
    }

    private static Object condition(Message reply) {
        return reply.getApplicationProperties().getValue().get("errorCondition");
    }

    @SuppressWarnings("unchecked")
    private static List<DescribedType> rules(Message reply) {
        List<Map<String, Object>> rules = (List<Map<String, Object>>) ((Map<String, Object>)
                ((AmqpValue) reply.getBody()).getValue()).get("rules");
        return rules.stream().map(rule -> (DescribedType) rule.get("rule-description")).toList();
    }

    private static List<?> fields(Object described, Object descriptor) {
        DescribedType type = assertInstanceOf(DescribedType.class, described);
        assertEquals(descriptor, type.getDescriptor());
        return (List<?>) type.getDescribed();
    }

    private static Response put(String path, String body) {
        return given().contentType("application/json").body(body).when().put(path + API);
    }
}
