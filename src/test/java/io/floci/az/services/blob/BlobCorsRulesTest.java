package io.floci.az.services.blob;

import org.junit.jupiter.api.Test;

import javax.xml.stream.XMLStreamException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlobCorsRulesTest {

    @Test
    void bodyWithoutCorsParsesAsAbsent() throws Exception {
        assertTrue(BlobCorsRules.parse(
            "<StorageServiceProperties><Logging><Version>1.0</Version></Logging></StorageServiceProperties>").isEmpty());
    }

    @Test
    void emptyCorsParsesAsNoRules() throws Exception {
        assertEquals(List.of(),
            BlobCorsRules.parse("<StorageServiceProperties><Cors/></StorageServiceProperties>").orElseThrow());
    }

    @Test
    void ruleFieldsAreReadVerbatim() throws Exception {
        List<BlobCorsRules.CorsRule> rules = BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>http://a.test,http://b.test</AllowedOrigins>"
            + "<AllowedMethods>GET,PUT</AllowedMethods><AllowedHeaders>x-ms-*</AllowedHeaders>"
            + "<ExposedHeaders>x-ms-meta-*</ExposedHeaders><MaxAgeInSeconds>500</MaxAgeInSeconds></CorsRule></Cors>"
            + "</StorageServiceProperties>").orElseThrow();
        assertEquals(List.of(new BlobCorsRules.CorsRule(
            "http://a.test,http://b.test", "GET,PUT", "x-ms-*", "x-ms-meta-*", "500")), rules);
    }

    @Test
    void emptyHeaderListsRoundTrip() throws Exception {
        List<BlobCorsRules.CorsRule> rules = List.of(new BlobCorsRules.CorsRule("*", "GET", "", "", "0"));
        assertEquals(rules, BlobCorsRules.fromXml(BlobCorsRules.toXml(rules)));
    }

    @Test
    void corsValuesWithXmlCharactersRoundTrip() throws Exception {
        List<BlobCorsRules.CorsRule> rules =
            List.of(new BlobCorsRules.CorsRule("*", "GET", "x-ms-meta-a&b", "<x>", "1"));
        assertEquals(rules, BlobCorsRules.fromXml(BlobCorsRules.toXml(rules)));
    }

    @Test
    void noRulesWritesSelfClosingCors() {
        assertEquals("<Cors/>", BlobCorsRules.toXml(List.of()));
    }

    @Test
    void aRuleWithoutMaxAgeIsRejected() {
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>*</AllowedOrigins>"
            + "<AllowedMethods>GET</AllowedMethods></CorsRule></Cors></StorageServiceProperties>"));
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>*</AllowedOrigins>"
            + "<AllowedMethods>GET</AllowedMethods><MaxAgeInSeconds></MaxAgeInSeconds></CorsRule></Cors>"
            + "</StorageServiceProperties>"));
    }

    @Test
    void aRuleWithANonNumericMaxAgeIsRejected() {
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>*</AllowedOrigins>"
            + "<AllowedMethods>GET</AllowedMethods><MaxAgeInSeconds>abc</MaxAgeInSeconds></CorsRule></Cors>"
            + "</StorageServiceProperties>"));
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>*</AllowedOrigins>"
            + "<AllowedMethods>GET</AllowedMethods><MaxAgeInSeconds>-1</MaxAgeInSeconds></CorsRule></Cors>"
            + "</StorageServiceProperties>"));
    }

    @Test
    void aMaxAgeAboveIntRangeIsRejected() {
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>*</AllowedOrigins>"
            + "<AllowedMethods>GET</AllowedMethods><MaxAgeInSeconds>2147483648</MaxAgeInSeconds></CorsRule></Cors>"
            + "</StorageServiceProperties>"));
    }

    @Test
    void aMaxAgeWithSurroundingWhitespaceIsAccepted() throws Exception {
        List<BlobCorsRules.CorsRule> rules = BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>*</AllowedOrigins>"
            + "<AllowedMethods>GET</AllowedMethods><MaxAgeInSeconds> 500 </MaxAgeInSeconds></CorsRule></Cors>"
            + "</StorageServiceProperties>").orElseThrow();
        assertEquals("500", rules.get(0).maxAgeInSeconds());
    }

    @Test
    void aSignedOrPaddedMaxAgeIsStoredAsPlainDigits() throws Exception {
        List<BlobCorsRules.CorsRule> rules = BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><AllowedOrigins>*</AllowedOrigins>"
            + "<AllowedMethods>GET</AllowedMethods><MaxAgeInSeconds>+007</MaxAgeInSeconds></CorsRule></Cors>"
            + "</StorageServiceProperties>").orElseThrow();
        assertEquals("7", rules.get(0).maxAgeInSeconds());
    }

    @Test
    void aNestedCorsRuleIsRejected() {
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse(
            "<StorageServiceProperties><Cors><CorsRule><CorsRule><MaxAgeInSeconds>1</MaxAgeInSeconds></CorsRule>"
            + "</CorsRule></Cors></StorageServiceProperties>"));
    }

    @Test
    void malformedBodyThrows() {
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse("<StorageServiceProperties><Cors>"));
    }
}
