package io.floci.az.core.kql;

import java.util.List;
import java.util.Map;

/**
 * A table with typed columns, the input of a {@link TypedKql} query. Every row holds a value of its column's type, or
 * null; a {@code string} is never null.
 *
 * @param open whether the table may have columns that are not listed here, because its schema was read from its rows
 */
public record KqlTable(List<Column> columns, List<Map<String, Object>> rows, boolean open) {

    /**
     * @param hidden   left out of a result unless the query names it, as Azure does with {@code _ResourceId}
     * @param inferred whether the type was read from the rows, in which case a query may use the column as another
     */
    public record Column(String name, KqlType type, boolean hidden, boolean inferred) {

        public Column(String name, KqlType type) {
            this(name, type, false, false);
        }

        Column as(String newName) {
            return new Column(newName, type, hidden, inferred);
        }
    }
}
