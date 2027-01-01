package io.floci.az.core.kql;

import java.util.Locale;

/** The scalar types of a Log Analytics column. {@code guid} is a {@code string}: Log Analytics stores it as one. */
public enum KqlType {

    BOOL, DATETIME, DYNAMIC, INT, LONG, REAL, STRING, TIMESPAN,

    /** A column no ingested row has filled yet and no schema describes: always null, and accepted as any type. */
    UNKNOWN;

    /** The name the query API answers in a column's {@code type}. */
    public String label() {
        return this == UNKNOWN ? STRING.label() : name().toLowerCase(Locale.ROOT);
    }

    boolean numeric() {
        return this == INT || this == LONG || this == REAL;
    }

    /** The type a declaration names, as data collection rules and tables spell them. */
    public static KqlType named(String name) {
        return switch (name == null ? "" : name.toLowerCase(Locale.ROOT)) {
            case "bool", "boolean" -> BOOL;
            case "datetime", "date" -> DATETIME;
            case "dynamic" -> DYNAMIC;
            case "int" -> INT;
            case "long" -> LONG;
            case "real", "double", "decimal" -> REAL;
            case "timespan", "time" -> TIMESPAN;
            default -> STRING;
        };
    }
}
