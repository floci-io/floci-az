package io.floci.az.services.deployments;

import io.floci.az.core.JacksonConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("WhatIf: the template's properties compared with the current resource")
class WhatIfTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    private static ArrayNode diff(String current, String desired) throws Exception {
        ArrayNode delta = MAPPER.createArrayNode();
        WhatIf.diff("", json(current), json(desired), delta);
        return delta;
    }

    @Test
    void onlyTheTemplatesPropertiesAreCompared() throws Exception {
        ArrayNode delta = diff("""
            {"location": "eastus", "tags": {"a": "1"},
             "properties": {"provisioningState": "Succeeded", "addressSpace": {"addressPrefixes": ["10.0.0.0/16"]},
                            "count": 3}}
            """, """
            {"Location": "East US", "tags": {"a": "1", "b": "2"},
             "properties": {"addressSpace": {"addressPrefixes": ["10.1.0.0/16"]}, "count": 3.0}}
            """);

        assertEquals(2, delta.size(), delta.toString());
        assertEquals("tags.b", delta.get(0).path("path").asString());
        assertEquals("Create", delta.get(0).path("propertyChangeType").asString());
        assertEquals("properties.addressSpace.addressPrefixes", delta.get(1).path("path").asString());
        assertEquals("Modify", delta.get(1).path("propertyChangeType").asString());
        assertEquals("[\"10.0.0.0/16\"]", delta.get(1).path("before").toString());
    }

    @Test
    void anIdenticalResourceHasNoDelta() throws Exception {
        assertEquals(0, diff("{\"sku\": {\"name\": \"Standard_LRS\"}, \"x\": 1}", "{\"sku\": {\"name\": \"Standard_LRS\"}}").size());
    }

    @Test
    void afterIsTheCurrentResourceWithTheTemplateApplied() throws Exception {
        ObjectNode after = WhatIf.applied((ObjectNode) json("{\"id\": \"x\", \"Tags\": {\"a\": \"1\"}, \"properties\": {\"keep\": 1, \"set\": 1}}"),
            (ObjectNode) json("{\"tags\": {\"b\": \"2\"}, \"properties\": {\"set\": 2}}"));

        assertEquals("{\"id\":\"x\",\"Tags\":{\"b\":\"2\"},\"properties\":{\"keep\":1,\"set\":2}}", after.toString(),
            "a PUT replaces the tags as a whole, while other objects merge");
    }

    @Test
    void aTagTheTemplateLeavesOutIsADelete() throws Exception {
        ArrayNode delta = diff("{\"tags\": {\"a\": \"1\", \"b\": \"2\"}}", "{\"tags\": {\"a\": \"1\"}}");

        assertEquals(1, delta.size(), delta.toString());
        assertEquals("tags.b", delta.get(0).path("path").asString());
        assertEquals("Delete", delta.get(0).path("propertyChangeType").asString());
        assertEquals("\"2\"", delta.get(0).path("before").toString());
        assertEquals("{\"tags\":{\"a\":\"1\"}}", WhatIf.applied((ObjectNode) json("{\"tags\": {\"a\": \"1\", \"b\": \"2\"}}"),
            (ObjectNode) json("{\"tags\": {\"a\": \"1\"}}")).toString());
    }
}
