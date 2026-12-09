package com.margic.rowmap;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * The type of a column. In a spec it is written as {@code string}, {@code int}, {@code long}, {@code double},
 * {@code boolean}, {@code timestamp}, {@code date} or {@code decimal(precision,scale)}.
 *
 * A mapped row holds a column's value as, in the same order: {@code String}, {@code Integer}, {@code Long},
 * {@code Double}, {@code Boolean}, {@code java.time.Instant}, {@code java.time.LocalDate}, {@code BigDecimal}.
 */
public record ColumnType(Kind kind, int precision, int scale) {

    public enum Kind {
        STRING, INT, LONG, DOUBLE, BOOLEAN, TIMESTAMP, DATE, DECIMAL
    }

    public static final ColumnType STRING = new ColumnType(Kind.STRING, 0, 0);
    public static final ColumnType INT = new ColumnType(Kind.INT, 0, 0);
    public static final ColumnType LONG = new ColumnType(Kind.LONG, 0, 0);
    public static final ColumnType DOUBLE = new ColumnType(Kind.DOUBLE, 0, 0);
    public static final ColumnType BOOLEAN = new ColumnType(Kind.BOOLEAN, 0, 0);
    public static final ColumnType TIMESTAMP = new ColumnType(Kind.TIMESTAMP, 0, 0);
    public static final ColumnType DATE = new ColumnType(Kind.DATE, 0, 0);

    private static final Pattern DECIMAL = Pattern.compile("decimal\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

    public ColumnType {
        if (kind == null) {
            throw new IllegalArgumentException("a column type needs a kind");
        }
        if (kind == Kind.DECIMAL && (precision < 1 || scale < 0 || scale > precision)) {
            throw new IllegalArgumentException("decimal needs precision >= 1 and 0 <= scale <= precision");
        }
    }

    public static ColumnType decimal(int precision, int scale) {
        return new ColumnType(Kind.DECIMAL, precision, scale);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ColumnType parse(String text) {
        String name = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        Matcher decimal = DECIMAL.matcher(name);
        if (decimal.matches()) {
            return decimal(Integer.parseInt(decimal.group(1)), Integer.parseInt(decimal.group(2)));
        }
        return switch (name) {
            case "string" -> STRING;
            case "int" -> INT;
            case "long" -> LONG;
            case "double" -> DOUBLE;
            case "boolean" -> BOOLEAN;
            case "timestamp" -> TIMESTAMP;
            case "date" -> DATE;
            default -> throw new IllegalArgumentException("unknown column type '" + text
                    + "': use string, int, long, double, boolean, timestamp, date or decimal(precision,scale)");
        };
    }

    /** The type as it is written in a spec. */
    @JsonValue
    public String text() {
        return kind == Kind.DECIMAL ? "decimal(" + precision + "," + scale + ")" : kind.name().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return text();
    }
}
