package io.floci.az.core;

import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.xml.XmlMapper;
import tools.jackson.dataformat.xml.XmlWriteFeature;

public class XmlUtils {
    private static final XmlMapper mapper = JacksonConfig.xmlMapperBuilder()
        .configure(XmlWriteFeature.WRITE_XML_DECLARATION, true)
        .build();

    public static String toXml(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (JacksonException e) {
            throw new RuntimeException("Failed to serialize to XML", e);
        }
    }
}
