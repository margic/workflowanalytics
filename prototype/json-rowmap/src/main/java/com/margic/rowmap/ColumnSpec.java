package com.margic.rowmap;

/**
 * One column of a row and where its value comes from.
 *
 * @param name      the column name
 * @param type      the column type
 * @param from      JSON Pointer (RFC 6901) to the value in the document, for example {@code /variables/amount}.
 *                  A column without it is left null for the application to fill
 * @param required  true if the column can never be null
 * @param onMissing what to do when the document has no value; the default is {@code reject} for a required
 *                  column and {@code blank} for any other
 * @param onInvalid what to do when the value cannot be converted to the type; the default is {@code reject}
 */
public record ColumnSpec(String name, ColumnType type, String from, boolean required, Policy onMissing,
        Policy onInvalid) {

    public ColumnSpec {
        onMissing = onMissing != null ? onMissing : required ? Policy.REJECT : Policy.BLANK;
        onInvalid = onInvalid != null ? onInvalid : Policy.REJECT;
    }

    /** An optional column with no source. */
    public static ColumnSpec of(String name, ColumnType type) {
        return new ColumnSpec(name, type, null, false, null, null);
    }

    /** A JSON Pointer to a field, given the field names on the way to it. */
    public static String pointer(String... fields) {
        StringBuilder pointer = new StringBuilder();
        for (String field : fields) {
            pointer.append('/').append(field.replace("~", "~0").replace("/", "~1"));
        }
        return pointer.toString();
    }

    public ColumnSpec withFrom(String pointer) {
        return new ColumnSpec(name, type, pointer, required, onMissing, onInvalid);
    }

    public ColumnSpec withOnMissing(Policy policy) {
        return new ColumnSpec(name, type, from, required, policy, onInvalid);
    }

    public ColumnSpec withOnInvalid(Policy policy) {
        return new ColumnSpec(name, type, from, required, onMissing, policy);
    }
}
