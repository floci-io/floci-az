package io.floci.az.core.arm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.endsWith;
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

    @ParameterizedTest
    @CsvSource({"UTF-16BE, ''", "UTF-16LE, ''", "UTF-16BE, FEFF", "UTF-16LE, FFFE", "UTF-32BE, ''", "UTF-32LE, ''",
        "UTF-32BE, 0000FEFF", "UTF-32LE, FFFE0000"})
    void aUtf16OrUtf32BodyKeepsItsContentAfterTheValue(String encoding, String bom) {
        ArmRequestBody body = ArmRequestBody.read(new ByteArrayInputStream(
            concat(HexFormat.of().parseHex(bom), "{\"location\":\"East US\",\"tags\":{\"k\":\"\uD83D\uDE00\"}} trailing"
                .getBytes(Charset.forName(encoding)))));
        Map<String, Object> json = new LinkedHashMap<>(body.json());
        assertThat(json.get("location"), equalTo("East US"));
        json.put("location", "eastus");
        body.replace(json);
        body.replace(json);

        // The shared mapper writes a character outside the BMP as an escaped surrogate pair, so it is compared parsed.
        assertThat(text(body), endsWith("}} trailing"));
        assertThat(text(body).indexOf("trailing"), equalTo(text(body).lastIndexOf("trailing")));
        assertThat(body(text(body)).json(), equalTo(Map.of("location", "eastus", "tags", Map.of("k", "\uD83D\uDE00"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-16BE", "UTF-16LE", "UTF-32BE", "UTF-32LE"})
    void aUtf16OrUtf32BodyWithNothingAfterItsValueIsRewrittenToTheValueAlone(String encoding) {
        ArmRequestBody body = ArmRequestBody.read(new ByteArrayInputStream(
            "{\"location\":\"East US\"}".getBytes(Charset.forName(encoding))));
        body.replace(Map.of("location", "eastus"));

        assertThat(text(body), equalTo("{\"location\":\"eastus\"}"));
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    private static ArmRequestBody body(String text) {
        return ArmRequestBody.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String text(ArmRequestBody body) {
        return new String(body.bytes(), StandardCharsets.UTF_8);
    }
}
