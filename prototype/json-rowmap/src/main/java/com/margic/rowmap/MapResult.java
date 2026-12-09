package com.margic.rowmap;

import java.util.List;
import java.util.Map;

/** The outcome of mapping one document: a row, or the reason there is none. */
public sealed interface MapResult {

    /**
     * A row. {@code values} has every column of the spec, in order. A column is null if the document had no
     * usable value for it, or if the spec gives it no source.
     * {@code flags} lists what was wrong with the document but did not stop the row.
     */
    record Row(RowSpec spec, Map<String, Object> values, List<String> flags) implements MapResult {

        public Object get(String column) {
            return values.get(column);
        }
    }

    /** The document was not turned into a row because of this column. */
    record Rejected(String column, String reason) implements MapResult {

        public String message() {
            return "column '" + column + "': " + reason;
        }
    }
}
