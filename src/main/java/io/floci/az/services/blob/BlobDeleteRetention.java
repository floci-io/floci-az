package io.floci.az.services.blob;

import io.floci.core.xml.XmlBuilder;
import io.floci.core.xml.XmlParser;

import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * An account's blob soft delete setting: {@code deleteRetentionPolicy} of the ARM {@code blobServices/default} and
 * {@code <DeleteRetentionPolicy>} of Set Blob Service Properties, one setting that either sets.
 *
 * @param days                 how long a deleted blob is kept, 1 to 365; not read when the policy is off
 * @param allowPermanentDelete whether Delete Blob takes {@code deletetype=permanent}
 */
public record BlobDeleteRetention(boolean enabled, int days, boolean allowPermanentDelete) {

    private static final String ELEMENT = "DeleteRetentionPolicy";
    private static final String ENABLED = "Enabled";
    private static final String DAYS = "Days";
    private static final String ALLOW_PERMANENT_DELETE = "AllowPermanentDelete";
    private static final Set<String> FIELDS = Set.of(ENABLED, DAYS, ALLOW_PERMANENT_DELETE);
    private static final int MAX_DAYS = 365;

    /** @throws IllegalArgumentException when the policy is on and {@code days} is out of range */
    public BlobDeleteRetention {
        if (enabled && (days < 1 || days > MAX_DAYS)) {
            throw new IllegalArgumentException("The days of the delete retention policy must be from 1 to 365.");
        }
    }

    /**
     * The policy in a Set Blob Service Properties body; empty when the body does not name one. As strict as
     * {@link BlobCorsRules#parse}, so that a malformed body never turns a policy off.
     *
     * @throws XMLStreamException       when the element is misplaced or repeated, or holds other fields than its own
     * @throws IllegalArgumentException when a field has a value it does not take
     */
    static Optional<BlobDeleteRetention> fromXml(String serviceProperties) throws XMLStreamException {
        XMLStreamReader r = XmlParser.newStreamReader(serviceProperties);
        try {
            r.nextTag();
            BlobDeleteRetention policy = null;
            while (BlobCorsRules.nextChild(r)) {
                if (!ELEMENT.equals(r.getLocalName())) {
                    skipOtherGroup(r);
                } else if (policy == null) {
                    policy = fromFields(readFields(r));
                } else {
                    throw BlobCorsRules.notAllowedHere(ELEMENT);
                }
            }
            return Optional.ofNullable(policy);
        } finally {
            r.close();
        }
    }

    private static void skipOtherGroup(XMLStreamReader r) throws XMLStreamException {
        while (BlobCorsRules.nextChild(r)) {
            if (ELEMENT.equals(r.getLocalName())) {
                throw BlobCorsRules.notAllowedHere(ELEMENT);
            }
            skipOtherGroup(r);
        }
    }

    private static Map<String, String> readFields(XMLStreamReader r) throws XMLStreamException {
        Map<String, String> fields = new HashMap<>();
        while (BlobCorsRules.nextChild(r)) {
            String name = r.getLocalName();
            if (!FIELDS.contains(name) || fields.containsKey(name)) {
                throw BlobCorsRules.notAllowedHere(name);
            }
            String text = XmlParser.readLeafText(r);
            if (text == null) {
                throw new XMLStreamException(name + " holds text only");
            }
            fields.put(name, text.trim());
        }
        if (!fields.containsKey(ENABLED)) {
            throw new XMLStreamException(ELEMENT + " needs " + ENABLED);
        }
        return fields;
    }

    static BlobDeleteRetention fromFields(Map<String, String> fields) {
        boolean enabled = requireBoolean(fields.get(ENABLED));
        return new BlobDeleteRetention(enabled, enabled ? Integer.parseInt(fields.getOrDefault(DAYS, "0")) : 0,
                requireBoolean(fields.getOrDefault(ALLOW_PERMANENT_DELETE, "false")));
    }

    private static boolean requireBoolean(String value) {
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("A flag of the delete retention policy must be true or false.");
        }
        return Boolean.parseBoolean(value);
    }

    Map<String, String> toFields() {
        return Map.of(ENABLED, String.valueOf(enabled), DAYS, String.valueOf(days),
                ALLOW_PERMANENT_DELETE, String.valueOf(allowPermanentDelete));
    }

    void write(XmlBuilder xml) {
        xml.start(ELEMENT).elem(ENABLED, enabled);
        if (enabled) {
            xml.elem(DAYS, days).elem(ALLOW_PERMANENT_DELETE, allowPermanentDelete);
        }
        xml.end(ELEMENT);
    }
}
