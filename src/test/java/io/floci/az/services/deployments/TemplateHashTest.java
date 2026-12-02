package io.floci.az.services.deployments;

import io.floci.az.core.JacksonConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TemplateHash: one hash for a template, whatever its whitespace or casing")
class TemplateHashTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void theMinifiedTemplateIsCompactAndUppercase() throws Exception {
        assertEquals("{\"CONTENTVERSION\":\"1.0.0.0\",\"RESOURCES\":[]}",
            TemplateHash.minified(MAPPER.readTree("{ \"contentVersion\" : \"1.0.0.0\",\n  \"resources\": [] }")));
    }

    @Test
    void whitespaceAndCasingDoNotChangeTheHashButContentDoes() throws Exception {
        String hash = TemplateHash.of(MAPPER.readTree("{\"contentVersion\": \"1.0.0.0\", \"resources\": []}"));

        assertTrue(hash.matches("\\d{1,20}"), hash);
        assertEquals(hash, TemplateHash.of(MAPPER.readTree("{\n \"CONTENTVERSION\":\"1.0.0.0\",\"resources\":[ ]}")));
        assertNotEquals(hash, TemplateHash.of(MAPPER.readTree("{\"contentVersion\": \"1.0.0.1\", \"resources\": []}")));
    }
}
