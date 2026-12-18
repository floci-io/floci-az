package io.floci.az.services.blob;

import io.floci.az.core.XmlBuilder;
import io.floci.az.core.XmlParser;
import io.quarkus.runtime.annotations.RegisterForReflection;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The {@code <Cors>} group of Blob Service Properties: parsed from a Set body and written back for Get. */
final class BlobCorsRules {

    private static final String CORS = "Cors";
    private static final String CORS_RULE = "CorsRule";
    private static final String ALLOWED_ORIGINS = "AllowedOrigins";
    private static final String ALLOWED_METHODS = "AllowedMethods";
    private static final String ALLOWED_HEADERS = "AllowedHeaders";
    private static final String EXPOSED_HEADERS = "ExposedHeaders";
    private static final String MAX_AGE = "MaxAgeInSeconds";

    private BlobCorsRules() {}

    @RegisterForReflection
    record CorsRule(String allowedOrigins, String allowedMethods, String allowedHeaders,
                    String exposedHeaders, String maxAgeInSeconds) {}

    /**
     * Reads the {@code <Cors>} group out of a Set Blob Service Properties body.
     * Empty when the body has no {@code <Cors>} element; a list (maybe empty) when it has one.
     */
    static Optional<List<CorsRule>> parse(String serviceProperties) throws XMLStreamException {
        ParseState state = new ParseState();
        XMLStreamReader r = XmlParser.newStreamReader(serviceProperties);
        try {
            while (r.hasNext()) {
                int event = r.next();
                state.accept(r, event);
            }
        } finally {
            r.close();
        }
        return state.seenCors ? Optional.of(state.rules) : Optional.empty();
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
               .elem(ALLOWED_ORIGINS, rule.allowedOrigins())
               .elem(ALLOWED_METHODS, rule.allowedMethods())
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
        return parse(corsXml).orElse(List.of());
    }

    private static final class ParseState {
        private final List<CorsRule> rules = new ArrayList<>();
        private Map<String, String> current;
        private boolean seenCors;

        void accept(XMLStreamReader r, int event) throws XMLStreamException {
            if (event == XMLStreamConstants.START_ELEMENT) {
                start(r);
                return;
            }
            if (event == XMLStreamConstants.END_ELEMENT && CORS_RULE.equals(r.getLocalName())) {
                finishRule();
            }
        }

        private void start(XMLStreamReader r) throws XMLStreamException {
            String name = r.getLocalName();
            if (CORS.equals(name)) {
                seenCors = true;
                return;
            }
            if (CORS_RULE.equals(name)) {
                current = new HashMap<>();
                return;
            }
            if (current == null) {
                return;
            }
            String text = XmlParser.readLeafText(r);
            current.put(name, text == null ? "" : text);
        }

        private void finishRule() throws XMLStreamException {
            if (current == null) {
                throw new XMLStreamException("CorsRule is not allowed here");
            }
            String maxAge = current.getOrDefault(MAX_AGE, "").trim();
            // An empty or non-numeric max age would be stored and make every SDK fail to parse Get's reply.
            if (!isNonNegativeInt(maxAge)) {
                throw new XMLStreamException("MaxAgeInSeconds must be a non-negative integer");
            }
            rules.add(new CorsRule(
                current.getOrDefault(ALLOWED_ORIGINS, ""),
                current.getOrDefault(ALLOWED_METHODS, ""),
                current.getOrDefault(ALLOWED_HEADERS, ""),
                current.getOrDefault(EXPOSED_HEADERS, ""),
                String.valueOf(Integer.parseInt(maxAge))));
            current = null;
        }

        private static boolean isNonNegativeInt(String text) {
            try {
                return Integer.parseInt(text) >= 0;
            } catch (NumberFormatException expected) {
                return false;
            }
        }
    }
}
