package io.floci.az.services.blob;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.xml.stream.XMLStreamException;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Accepted and rejected shapes follow a live probe of Set Blob Service Properties (2026-12-22). */
class BlobCorsRulesTest {

    private static final String ORIGINS = "<AllowedOrigins>*</AllowedOrigins>";
    private static final String METHODS = "<AllowedMethods>GET</AllowedMethods>";
    private static final String ALLOWED = "<AllowedHeaders>x-a</AllowedHeaders>";
    private static final String EXPOSED = "<ExposedHeaders>x-e</ExposedHeaders>";
    private static final String MAX_AGE = "<MaxAgeInSeconds>1</MaxAgeInSeconds>";
    private static final String FIELDS = ORIGINS + METHODS + ALLOWED + EXPOSED + MAX_AGE;
    private static final String RULE = "<CorsRule>" + FIELDS + "</CorsRule>";

    private static Optional<List<BlobCorsRules.CorsRule>> parse(String groups) throws XMLStreamException {
        return BlobCorsRules.parse("<StorageServiceProperties>" + groups + "</StorageServiceProperties>");
    }

    private static BlobCorsRules.CorsRule parseRule(String fields) throws XMLStreamException {
        return parse("<Cors><CorsRule>" + fields + "</CorsRule></Cors>").orElseThrow().get(0);
    }

    /** Azure answers these InvalidXmlDocument, and a bad value InvalidXmlNodeValue. */
    private static void assertInvalidDocument(String groups) {
        XMLStreamException e = assertThrows(XMLStreamException.class, () -> parse(groups));
        assertFalse(e instanceof BlobCorsRules.InvalidValueException, groups);
    }

    @Test
    void bodyWithoutCorsParsesAsAbsent() throws Exception {
        assertTrue(parse("<Logging><Version>1.0</Version></Logging>").isEmpty());
    }

    @Test
    void emptyCorsParsesAsNoRules() throws Exception {
        assertEquals(List.of(), parse("<Cors/>").orElseThrow());
    }

    @Test
    void theOtherServicePropertyGroupsAreAccepted() throws Exception {
        List<BlobCorsRules.CorsRule> rules = parse(
            "<Logging><Version>1.0</Version><RetentionPolicy><Enabled>false</Enabled></RetentionPolicy></Logging>"
            + "<Metrics/><HourMetrics/><MinuteMetrics/><Cors>" + RULE + "</Cors>"
            + "<DefaultServiceVersion>2021-12-02</DefaultServiceVersion>"
            + "<DeleteRetentionPolicy><Enabled>false</Enabled></DeleteRetentionPolicy>"
            + "<StaticWebsite><Enabled>false</Enabled></StaticWebsite>").orElseThrow();
        assertEquals(List.of(new BlobCorsRules.CorsRule("*", "GET", "x-a", "x-e", "1")), rules);
    }

    @Test
    void ruleFieldsAreReadVerbatim() throws Exception {
        assertEquals(
            new BlobCorsRules.CorsRule("http://a.test,http://b.test", "GET,PUT", "x-ms-*", "x-ms-meta-*", "500"),
            parseRule("<AllowedOrigins>http://a.test,http://b.test</AllowedOrigins>"
                + "<AllowedMethods>GET,PUT</AllowedMethods><AllowedHeaders>x-ms-*</AllowedHeaders>"
                + "<ExposedHeaders>x-ms-meta-*</ExposedHeaders><MaxAgeInSeconds>500</MaxAgeInSeconds>"));
    }

    @Test
    void indentedBodyAndAnyFieldOrderAreAccepted() throws Exception {
        assertEquals(new BlobCorsRules.CorsRule("*", "GET", "x-a", "x-e", "1"),
            parseRule("\n  " + MAX_AGE + "\n  " + EXPOSED + "\n  " + ALLOWED + "\n  " + METHODS + "\n  " + ORIGINS
                + "\n"));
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
    void noRulesWritesSelfClosingCors() throws Exception {
        assertEquals("<Cors/>", BlobCorsRules.toXml(List.of()));
        assertEquals(List.of(), BlobCorsRules.fromXml("<Cors/>"));
    }

    @Test
    void fiveRulesAreAcceptedAndSixAreNot() throws Exception {
        assertEquals(5, parse("<Cors>" + RULE.repeat(5) + "</Cors>").orElseThrow().size());
        assertInvalidDocument("<Cors>" + RULE.repeat(6) + "</Cors>");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<Cors/><Other>" + RULE + "</Other>",
        "<Cors/>" + RULE,
        "<Other><Cors>" + RULE + "</Cors></Other>",
        "<Logging><Version>1.0</Version><Cors/></Logging>",
        "<Logging><Version>1.0</Version>" + RULE + "</Logging>",
        "<Cors/><Other/>",
        "<Other/>",
        "<Cors><Other/>" + RULE + "</Cors>",
        "<Cors>" + RULE + "</Cors><Cors/>",
        "<Cors><CorsRule>" + FIELDS + RULE + "</CorsRule></Cors>",
        "<Cors><CorsRule>" + FIELDS + "<Other>1</Other></CorsRule></Cors>"
    })
    void misplacedOrUnknownElementsAreRejected(String groups) {
        assertInvalidDocument(groups);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        METHODS + ALLOWED + EXPOSED + MAX_AGE,
        ORIGINS + ALLOWED + EXPOSED + MAX_AGE,
        ORIGINS + METHODS + EXPOSED + MAX_AGE,
        ORIGINS + METHODS + ALLOWED + MAX_AGE,
        ORIGINS + METHODS + ALLOWED + EXPOSED
    })
    void aRuleMissingAFieldIsRejected(String fields) {
        assertInvalidDocument("<Cors><CorsRule>" + fields + "</CorsRule></Cors>");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        FIELDS + ORIGINS,
        FIELDS + MAX_AGE,
        "<AllowedOrigins><X>http://a.test</X></AllowedOrigins>" + METHODS + ALLOWED + EXPOSED + MAX_AGE,
        "<AllowedOrigins>http://a.test<X>y</X></AllowedOrigins>" + METHODS + ALLOWED + EXPOSED + MAX_AGE,
        ORIGINS + METHODS + ALLOWED + EXPOSED + "<MaxAgeInSeconds><X>5</X></MaxAgeInSeconds>"
    })
    void aRepeatedOrNestedFieldIsRejected(String fields) {
        assertInvalidDocument("<Cors><CorsRule>" + fields + "</CorsRule></Cors>");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<AllowedOrigins></AllowedOrigins>" + METHODS + MAX_AGE,
        ORIGINS + "<AllowedMethods/>" + MAX_AGE,
        ORIGINS + "<AllowedMethods>FOO</AllowedMethods>" + MAX_AGE,
        ORIGINS + "<AllowedMethods>GET,FOO</AllowedMethods>" + MAX_AGE,
        ORIGINS + METHODS + "<MaxAgeInSeconds>abc</MaxAgeInSeconds>",
        ORIGINS + METHODS + "<MaxAgeInSeconds></MaxAgeInSeconds>",
        ORIGINS + METHODS + "<MaxAgeInSeconds>2147483648</MaxAgeInSeconds>"
    })
    void aBadFieldValueIsRejectedAsAValue(String fields) {
        XMLStreamException e = assertThrows(XMLStreamException.class, () -> parseRule(fields + ALLOWED + EXPOSED));
        assertInstanceOf(BlobCorsRules.InvalidValueException.class, e);
    }

    @Test
    void everyDocumentedMethodIsAccepted() throws Exception {
        String methods = "DELETE,GET,HEAD,MERGE,POST,OPTIONS,PUT,PATCH";
        assertEquals(methods, parseRule(ORIGINS + "<AllowedMethods>" + methods + "</AllowedMethods>" + ALLOWED
            + EXPOSED + MAX_AGE).allowedMethods());
    }

    @Test
    void maxAgeIsStoredAsPlainDigits() throws Exception {
        assertEquals("500", maxAgeOf(" 500 "));
        assertEquals("7", maxAgeOf("+007"));
        assertEquals("-1", maxAgeOf("-1"));
    }

    private static String maxAgeOf(String text) throws XMLStreamException {
        return parseRule(ORIGINS + METHODS + ALLOWED + EXPOSED + "<MaxAgeInSeconds>" + text + "</MaxAgeInSeconds>")
            .maxAgeInSeconds();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<StorageServiceProperties><Cors>",
        "<StorageServiceProperties><Cors/>",
        "<StorageServiceProperties><Cors/></StorageServiceProperties><",
        "not xml"
    })
    void malformedBodyThrows(String body) {
        assertThrows(XMLStreamException.class, () -> BlobCorsRules.parse(body));
    }
}
