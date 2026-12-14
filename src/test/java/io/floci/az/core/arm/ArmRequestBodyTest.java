package io.floci.az.core.arm;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/** A rewrite replaces only the body's JSON value: whatever followed it is kept, once, however often it is rewritten. */
class ArmRequestBodyTest {

    @Test
    void aRewriteKeepsTheContentAfterTheValueOnceAcrossTwoRewrites() {
        ArmRequestBody body = body("{\"location\":\"East US\"} trailing");
        Map<String, Object> json = new LinkedHashMap<>(body.json());
        json.put("location", "eastus");
        body.replace(json);
        json.put("tags", Map.of());
        body.replace(json);

        assertThat(text(body), equalTo("{\"location\":\"eastus\",\"tags\":{}} trailing"));
    }

    @Test
    void aRewriteBeforeTheBodyWasReadStillKeepsTheContentAfterTheValue() {
        ArmRequestBody body = body("{\"location\":\"East US\"}{\"tags\":{}}");
        body.replace(Map.of("location", "eastus"));

        assertThat(text(body), equalTo("{\"location\":\"eastus\"}{\"tags\":{}}"));
    }

    @Test
    void aBodyWithNothingAfterItsValueIsRewrittenToTheValueAlone() {
        ArmRequestBody body = body("{\"location\":\"East US\"}");
        body.replace(Map.of("location", "eastus"));

        assertThat(text(body), equalTo("{\"location\":\"eastus\"}"));
    }

    @Test
    void theFirstValueIsTheBodysJsonWhateverFollowsIt() {
        assertThat(body("{\"location\":\"eastus\"} trailing").json(), equalTo(Map.of("location", "eastus")));
        assertThat(body("{\"location\":").json(), nullValue());
    }

    private static ArmRequestBody body(String text) {
        return ArmRequestBody.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String text(ArmRequestBody body) {
        return new String(body.bytes(), StandardCharsets.UTF_8);
    }
}
