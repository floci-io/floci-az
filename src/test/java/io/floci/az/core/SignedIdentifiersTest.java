package io.floci.az.core;

import io.floci.az.core.SignedIdentifiers.SignedIdentifier;
import org.junit.jupiter.api.Test;

import javax.xml.stream.XMLStreamException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SignedIdentifiersTest {

    /** An XML parser reads a carriage return that is written as is back as a line feed. */
    @Test
    void aCarriageReturnReadsBackUnchanged() throws XMLStreamException {
        List<SignedIdentifier> identifiers = List.of(new SignedIdentifier("first\rsecond\r\nthird", null));

        String xml = SignedIdentifiers.toXml(identifiers);

        assertTrue(xml.contains("<Id>first&#13;second&#13;\nthird</Id>"), xml);
        assertEquals(identifiers, SignedIdentifiers.parse(xml));
    }
}
