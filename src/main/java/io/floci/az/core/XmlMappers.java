package io.floci.az.core;

import io.floci.core.json.CoreJackson;
import tools.jackson.dataformat.xml.XmlFactory;
import tools.jackson.dataformat.xml.XmlMapper;

/**
 * floci-az's XML mappers. The JSON and CBOR mappers come from floci-core ({@link CoreJackson}); XML stays here because
 * floci-az is the only emulator that answers in XML through Jackson.
 */
public final class XmlMappers {

    private XmlMappers() {
    }

    /** An XML mapper with Jackson 2 defaults (no {@code xsi:nil}, no root unwrapping, no xsi type detection). */
    public static XmlMapper.Builder xmlMapperBuilder() {
        XmlFactory factory = XmlFactory.builderWithJackson2Defaults()
                .streamReadConstraints(CoreJackson.jackson2ReadConstraints().build())
                .streamWriteConstraints(CoreJackson.jackson2WriteConstraints())
                .build();
        return XmlMapper.builder(factory).configureForJackson2();
    }
}
