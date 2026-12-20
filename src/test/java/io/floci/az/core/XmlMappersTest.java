package io.floci.az.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/** Jackson 3 lowered the nesting limit to 500; floci-az's XML mapper keeps Jackson 2's 1000 like core's mappers. */
class XmlMappersTest {

    // Past Jackson 3's default of 500, within Jackson 2's 1000.
    private static final int DEPTH = 900;

    @Test
    void xmlMapperReadsJackson2NestingDepth() {
        StringBuilder xml = new StringBuilder();
        for (int i = 0; i < DEPTH; i++) {
            xml.append("<a>");
        }
        xml.append("x");
        for (int i = 0; i < DEPTH; i++) {
            xml.append("</a>");
        }
        assertDoesNotThrow(() -> XmlMappers.xmlMapperBuilder().build().readTree("<root>" + xml + "</root>"));
    }
}
