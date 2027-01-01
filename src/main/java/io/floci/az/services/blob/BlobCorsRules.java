package io.floci.az.services.blob;

import io.floci.core.xml.XmlBuilder;
import io.floci.core.xml.XmlParser;
import io.quarkus.runtime.annotations.RegisterForReflection;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The {@code <Cors>} group of Blob Service Properties: parsed from a Set body and written back for Get. */
final class BlobCorsRules {

    private static final String SERVICE_PROPERTIES = "StorageServiceProperties";
    private static final String CORS = "Cors";
    private static final String CORS_RULE = "CorsRule";
    private static final String ALLOWED_ORIGINS = "AllowedOrigins";
    private static final String ALLOWED_METHODS = "AllowedMethods";
    private static final String ALLOWED_HEADERS = "AllowedHeaders";
    private static final String EXPOSED_HEADERS = "ExposedHeaders";
    private static final String MAX_AGE = "MaxAgeInSeconds";

    /** The groups a Set body may hold next to {@code <Cors>}; {@code Metrics} is the one from before 2013-08-15. */
    private static final Set<String> OTHER_GROUPS = Set.of("Logging", "Metrics", "HourMetrics", "MinuteMetrics",
        "DefaultServiceVersion", "DeleteRetentionPolicy", "StaticWebsite");
    private static final Set<String> RULE_FIELDS =
        Set.of(ALLOWED_ORIGINS, ALLOWED_METHODS, ALLOWED_HEADERS, EXPOSED_HEADERS, MAX_AGE);
    private static final Set<String> METHODS =
        Set.of("DELETE", "GET", "HEAD", "MERGE", "POST", "OPTIONS", "PUT", "PATCH");
    private static final int MAX_RULES = 5;

    private BlobCorsRules() {}

    /** A well-shaped rule holds a value Azure refuses: {@code InvalidXmlNodeValue}, not {@code InvalidXmlDocument}. */
    static final class InvalidValueException extends XMLStreamException {
        InvalidValueException(String message) {
            super(message);
        }
    }

    @RegisterForReflection
    record CorsRule(String allowedOrigins, String allowedMethods, String allowedHeaders,
                    String exposedHeaders, String maxAgeInSeconds) {}

    /**
     * Reads the {@code <Cors>} group out of a Set Blob Service Properties body.
     * Empty when the body has no {@code <Cors>} element; a list (maybe empty) when it has one.
     * As strict as Azure (live probe 2026-12-22): an unknown, misplaced, repeated or missing element is refused.
     */
    static Optional<List<CorsRule>> parse(String serviceProperties) throws XMLStreamException {
        XMLStreamReader r = XmlParser.newStreamReader(serviceProperties);
        try {
            r.nextTag();
            Optional<List<CorsRule>> rules = readGroups(r);
            while (r.hasNext()) {
                r.next();
            }
            return rules;
        } finally {
            r.close();
        }
    }

    /** Appends {@code <Cors>...</Cors>}, or a self-closing {@code <Cors/>} when there are no rules. */
    static void write(XmlBuilder xml, List<CorsRule> rules) {
        if (rules.isEmpty()) {
            xml.selfClose(CORS);
            return;
        }
        xml.start(CORS);
        for (CorsRule rule : rules) {
            xml.start(CORS_RULE)
               .elem(ALLOWED_METHODS, rule.allowedMethods())
               .elem(ALLOWED_ORIGINS, rule.allowedOrigins())
               .elem(ALLOWED_HEADERS, rule.allowedHeaders())
               .elem(EXPOSED_HEADERS, rule.exposedHeaders())
               .elem(MAX_AGE, rule.maxAgeInSeconds())
               .end(CORS_RULE);
        }
        xml.end(CORS);
    }

    /** The stored form: a standalone {@code <Cors>} document. */
    static String toXml(List<CorsRule> rules) {
        XmlBuilder xml = new XmlBuilder();
        write(xml, rules);
        return xml.build();
    }

    static List<CorsRule> fromXml(String corsXml) throws XMLStreamException {
        return parse("<" + SERVICE_PROPERTIES + ">" + corsXml + "</" + SERVICE_PROPERTIES + ">").orElse(List.of());
    }

    private static Optional<List<CorsRule>> readGroups(XMLStreamReader r) throws XMLStreamException {
        List<CorsRule> rules = null;
        while (nextChild(r)) {
            String name = r.getLocalName();
            if (OTHER_GROUPS.contains(name)) {
                skipOtherGroup(r);
                continue;
            }
            if (!CORS.equals(name) || rules != null) {
                throw notAllowedHere(name);
            }
            rules = readRules(r);
        }
        return Optional.ofNullable(rules);
    }

    /** The other groups are not kept, so their content goes unchecked, except that no CORS element belongs there. */
    private static void skipOtherGroup(XMLStreamReader r) throws XMLStreamException {
        while (nextChild(r)) {
            String name = r.getLocalName();
            if (CORS.equals(name) || CORS_RULE.equals(name)) {
                throw notAllowedHere(name);
            }
            skipOtherGroup(r);
        }
    }

    private static List<CorsRule> readRules(XMLStreamReader r) throws XMLStreamException {
        List<CorsRule> rules = new ArrayList<>();
        while (nextChild(r)) {
            String name = r.getLocalName();
            if (!CORS_RULE.equals(name) || rules.size() == MAX_RULES) {
                throw notAllowedHere(name);
            }
            rules.add(readRule(r));
        }
        return rules;
    }

    private static CorsRule readRule(XMLStreamReader r) throws XMLStreamException {
        Map<String, String> fields = new HashMap<>();
        while (nextChild(r)) {
            String name = r.getLocalName();
            if (!RULE_FIELDS.contains(name) || fields.containsKey(name)) {
                throw notAllowedHere(name);
            }
            String text = XmlParser.readLeafText(r);
            if (text == null) {
                throw new XMLStreamException(name + " holds text only");
            }
            fields.put(name, text);
        }
        if (fields.size() < RULE_FIELDS.size()) {
            throw new XMLStreamException("CorsRule needs all of " + RULE_FIELDS);
        }
        return new CorsRule(
            requireOrigins(fields.get(ALLOWED_ORIGINS)),
            requireMethods(fields.get(ALLOWED_METHODS)),
            fields.get(ALLOWED_HEADERS),
            fields.get(EXPOSED_HEADERS),
            requireMaxAge(fields.get(MAX_AGE)));
    }

    /** Moves to the next child of the open element; false once that element ends. */
    private static boolean nextChild(XMLStreamReader r) throws XMLStreamException {
        while (r.hasNext()) {
            int event = r.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                return true;
            }
            if (event == XMLStreamConstants.END_ELEMENT) {
                return false;
            }
        }
        return false;
    }

    private static String requireOrigins(String origins) throws InvalidValueException {
        if (origins.isBlank()) {
            throw new InvalidValueException("AllowedOrigins must not be empty");
        }
        return origins;
    }

    private static String requireMethods(String methods) throws InvalidValueException {
        for (String method : methods.split(",", -1)) {
            if (!METHODS.contains(method.trim().toUpperCase(Locale.ROOT))) {
                throw new InvalidValueException("AllowedMethods holds an unknown method");
            }
        }
        return methods;
    }

    /** Azure takes any integer, a negative one included, and stores it as plain digits. */
    private static String requireMaxAge(String maxAge) throws InvalidValueException {
        try {
            return String.valueOf(Integer.parseInt(maxAge.trim()));
        } catch (NumberFormatException e) {
            throw new InvalidValueException("MaxAgeInSeconds must be an integer");
        }
    }

    private static XMLStreamException notAllowedHere(String name) {
        return new XMLStreamException(name + " is not allowed here");
    }
}
