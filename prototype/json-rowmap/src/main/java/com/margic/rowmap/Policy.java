package com.margic.rowmap;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * What to do when a column's value is missing or invalid: reject the whole document, or keep the row with the
 * column null and, if {@code flag} is set, that flag on the row.
 *
 * In a spec it is written as {@code reject}, {@code blank}, or {@code { flag: BAD_TOTAL }}.
 */
public record Policy(boolean reject, String flag) {

    /** The document is not turned into a row. */
    public static final Policy REJECT = new Policy(true, null);

    /** The column is left null and nothing is flagged. */
    public static final Policy BLANK = new Policy(false, null);

    /** The column is left null and the row is flagged. */
    public static Policy flag(String flag) {
        return new Policy(false, flag);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static Policy parse(JsonNode node) {
        if (node.isTextual() && node.asText().equals("reject")) {
            return REJECT;
        }
        if (node.isTextual() && node.asText().equals("blank")) {
            return BLANK;
        }
        if (node.isObject() && node.size() == 1 && node.path("flag").isTextual()) {
            return flag(node.get("flag").asText());
        }
        throw new IllegalArgumentException("a policy is reject, blank or { flag: NAME }, not " + node);
    }
}
