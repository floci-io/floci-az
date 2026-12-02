package io.floci.az.core;

import io.quarkus.jackson.JsonFactoryBuilderCustomizer;
import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import jakarta.inject.Singleton;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.cbor.CBORFactory;
import tools.jackson.dataformat.cbor.CBORMapper;
import tools.jackson.dataformat.xml.XmlFactory;
import tools.jackson.dataformat.xml.XmlMapper;

/**
 * Every Jackson mapper floci-az uses, and the customizers for the one Quarkus manages.
 *
 * <p>Jackson 3 changed many defaults (property order, enum names through {@code toString()}, failing on
 * trailing tokens and on null primitives, ISO dates, XML nulls as {@code xsi:nil}). floci-az reproduces Azure
 * wire contracts that were written and tested against the Jackson 2 behaviour, so every mapper starts from
 * Jackson's own {@code configureForJackson2()} settings and differs from them only where the call site says so.
 */
public final class JacksonConfig {

    // Azure Storage allows PutBlob up to 5000 MiB; Functions ZIPs can reach several hundred MB.
    private static final int MAX_STRING_LENGTH = 512 * 1024 * 1024; // 512 MB
    // Jackson 2's read and write nesting limit; Jackson 3 lowered both defaults to 500, and its
    // builderWithJackson2Defaults() / configureForJackson2() leave them at 500.
    private static final int JACKSON2_MAX_NESTING_DEPTH = 1000;

    private JacksonConfig() {
    }

    /** A JSON mapper builder with Jackson 2 defaults, including Jackson 2's nesting limit. */
    public static JsonMapper.Builder jsonMapperBuilder() {
        JsonFactory factory = JsonFactory.builderWithJackson2Defaults()
            .streamReadConstraints(jackson2ReadConstraints().build())
            .streamWriteConstraints(jackson2WriteConstraints())
            .build();
        return jackson2MapperBuilder(factory);
    }

    /** A JSON mapper with Jackson 2 defaults. */
    public static JsonMapper jsonMapper() {
        return jsonMapperBuilder().build();
    }

    /**
     * Jackson 2 defaults with {@code java.time} values as ISO-8601 strings: what {@code JavaTimeModule} plus
     * {@code disable(WRITE_DATES_AS_TIMESTAMPS)} gave in Jackson 2.
     */
    public static JsonMapper.Builder isoDateMapperBuilder() {
        return jsonMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /** See {@link #isoDateMapperBuilder()}. */
    public static JsonMapper isoDateMapper() {
        return isoDateMapperBuilder().build();
    }

    /**
     * Jackson 2 defaults and the large-payload string limit, for a handler that reads bodies real Azure accepts
     * beyond Jackson's 20 MB default.
     */
    public static JsonMapper.Builder largePayloadMapperBuilder() {
        JsonFactory factory = JsonFactory.builderWithJackson2Defaults()
            .streamReadConstraints(largePayloadConstraints())
            .streamWriteConstraints(jackson2WriteConstraints())
            .build();
        return jackson2MapperBuilder(factory);
    }

    /** An XML mapper with Jackson 2 defaults (no {@code xsi:nil}, no root unwrapping, no xsi type detection). */
    public static XmlMapper.Builder xmlMapperBuilder() {
        XmlFactory factory = XmlFactory.builderWithJackson2Defaults()
            .streamReadConstraints(jackson2ReadConstraints().build())
            .streamWriteConstraints(jackson2WriteConstraints())
            .build();
        return XmlMapper.builder(factory).configureForJackson2();
    }

    /** A CBOR mapper builder with Jackson 2 defaults. */
    public static CBORMapper.Builder cborMapperBuilder() {
        CBORFactory factory = CBORFactory.builder()
            .configureForJackson2()
            .streamReadConstraints(jackson2ReadConstraints().build())
            .streamWriteConstraints(jackson2WriteConstraints())
            .build();
        CBORMapper.Builder builder = CBORMapper.builder(factory);
        builder.configureForJackson2();
        return builder;
    }

    /** The Quarkus-managed mapper (Quarkus REST bodies): Jackson 2 stream defaults and the large-payload limit. */
    @Singleton
    public static class FactoryCustomizer implements JsonFactoryBuilderCustomizer {

        @Override
        public void customize(JsonFactoryBuilder builder) {
            builder.configureForJackson2()
                .streamReadConstraints(largePayloadConstraints())
                .streamWriteConstraints(jackson2WriteConstraints());
        }
    }

    /**
     * The Quarkus-managed mapper: the Jackson 2 defaults Quarkus has no {@code quarkus.jackson.*} setting for. The
     * ones it does have are set in {@code application.yml}, because Quarkus applies its own configuration to them.
     */
    @Singleton
    public static class MapperCustomizer implements JsonMapperBuilderCustomizer {

        @Override
        public void customize(JsonMapper.Builder builder) {
            builder.disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .disable(MapperFeature.DETECT_PARAMETER_NAMES)
                .disable(MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX)
                .disable(EnumFeature.READ_ENUMS_USING_TO_STRING)
                .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING)
                .enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                .disable(DateTimeFeature.ONE_BASED_MONTHS)
                .enable(DateTimeFeature.WRITE_UTC_AS_OFFSET);
        }
    }

    private static JsonMapper.Builder jackson2MapperBuilder(JsonFactory factory) {
        JsonMapper.Builder builder = JsonMapper.builder(factory);
        // configureForJackson2() returns the generic MapperBuilder, so it is not chained.
        builder.configureForJackson2();
        return builder;
    }

    private static StreamReadConstraints.Builder jackson2ReadConstraints() {
        return StreamReadConstraints.builder().maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH);
    }

    private static StreamWriteConstraints jackson2WriteConstraints() {
        return StreamWriteConstraints.builder().maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH).build();
    }

    private static StreamReadConstraints largePayloadConstraints() {
        return jackson2ReadConstraints().maxStringLength(MAX_STRING_LENGTH).build();
    }
}
