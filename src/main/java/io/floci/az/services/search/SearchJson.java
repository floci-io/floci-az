package io.floci.az.services.search;

import io.floci.az.services.search.SearchErrors.Refused;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reading the JSON objects the service keeps as maps: a sent body, a stored index definition, a skill's output.
 * Jackson reads every JSON object as a {@code Map<String, Object>}, so the casts here are safe.
 */
final class SearchJson {

    private SearchJson() {
    }

    /** A JSON object read as a map with unknown key types, as the map it is. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    /** {@code value} when it is a JSON object, else an empty map. */
    static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? cast(map) : Map.of();
    }

    /** The {@code fields} of an index definition or of a complex field, or none. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> fields(Map<String, Object> holder) {
        return holder.get("fields") instanceof List<?> fields ? (List<Map<String, Object>>) fields : List.of();
    }

    /** The name of the key field among {@code fields}, or an empty string when none is the key. */
    static String keyField(List<Map<String, Object>> fields) {
        return fields.stream().filter(field -> Boolean.TRUE.equals(field.get("key")))
                .map(field -> (String) field.get("name")).findFirst().orElse("");
    }

    /**
     * Whether {@code value} is a JSON integer from {@code min} to {@code max}. Jackson reads a JSON integer as an
     * {@code Integer} or a {@code Long}, one beyond a long as a {@code BigInteger}, and a number with a fraction or
     * an exponent as a {@code Double}, which no whole-number type takes.
     */
    static boolean whole(Object value, long min, long max) {
        return (value instanceof Integer || value instanceof Long)
                && ((Number) value).longValue() >= min && ((Number) value).longValue() <= max;
    }

    /**
     * {@code value} as an {@code Edm.Int32}, or empty when it is not a JSON integer in its range: how a document's
     * values, a query's parameters and analysis options are read.
     */
    static Optional<Integer> int32(Object value) {
        return whole(value, Integer.MIN_VALUE, Integer.MAX_VALUE) ? Optional.of(((Number) value).intValue())
                : Optional.empty();
    }

    /**
     * {@code value} as an {@code Edm.Int32} when it is any JSON number whose value is a whole number in its range,
     * {@code 5.0} and {@code 1e2} included, or empty: how the parameters of indexers and skills are read.
     */
    static Optional<Integer> wholeInt32(Object value) {
        if (value instanceof Number number) {
            try {
                return Optional.of(new BigDecimal(number.toString()).intValueExact());
            } catch (ArithmeticException | NumberFormatException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** A sent string property, or null when it is absent; any other JSON type is refused. */
    static String string(Map<String, Object> sent, String property) {
        Object value = sent.get(property);
        if (value != null && !(value instanceof String)) {
            throw Refused.cannotConvert(value, "Edm.String");
        }
        return (String) value;
    }

    /** A copy of a sent object property, or null when it is absent; any other JSON type is refused. */
    static Map<String, Object> object(Map<String, Object> sent, String property) {
        Object value = sent.get(property);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?>)) {
            throw Refused.invalid("'" + property + "' must be an object.");
        }
        return new LinkedHashMap<>(map(value));
    }
}
