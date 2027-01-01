package io.floci.az.core.kql;

/** A query the engine cannot parse or run; {@link #code()} tells the two apart, as Resource Graph's detail code. */
public final class KqlException extends RuntimeException {

    private final String code;

    public KqlException(String code, String message) {
        super(message);
        this.code = code;
    }

    public static KqlException parse(String message) {
        return new KqlException("ParserFailure", message);
    }

    public static KqlException semantic(String message) {
        return new KqlException("SemanticError", message);
    }

    public String code() {
        return code;
    }

    /** Whether the query parses but means nothing: an unknown name or values of types that do not fit. */
    public boolean isSemantic() {
        return "SemanticError".equals(code);
    }
}
