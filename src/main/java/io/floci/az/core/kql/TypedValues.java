package io.floci.az.core.kql;

import java.util.List;
import java.util.Map;

/** What a service needs to load its records into a {@link KqlTable}. */
public final class TypedValues {

    private TypedValues() {
    }

    /** {@code value}, as JSON holds it, as a value of {@code type}; null when it is none, except for a string. */
    public static Object convert(Object value, KqlType type) {
        return KqlText.convert(KqlValues.normalize(value), type);
    }

    /**
     * The type of a column from the values its rows hold: whole numbers are {@code long}, a column of several kinds is
     * {@code string}, and one of nulls alone is {@link KqlType#UNKNOWN}.
     */
    public static KqlType typeOf(List<Object> values) {
        KqlType type = KqlType.UNKNOWN;
        for (Object value : values) {
            KqlType own = switch (KqlValues.normalize(value)) {
                case null -> KqlType.UNKNOWN;
                case Boolean ignored -> KqlType.BOOL;
                case Long ignored -> KqlType.LONG;
                case Double ignored -> KqlType.REAL;
                case Map<?, ?> ignored -> KqlType.DYNAMIC;
                case List<?> ignored -> KqlType.DYNAMIC;
                default -> KqlType.STRING;
            };
            if (type == KqlType.UNKNOWN) {
                type = own;
            } else if (own != KqlType.UNKNOWN && own != type) {
                type = own.numeric() && type.numeric() ? KqlType.REAL : KqlType.STRING;
            }
        }
        return type;
    }
}
