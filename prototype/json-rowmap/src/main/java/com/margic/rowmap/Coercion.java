package com.margic.rowmap;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Gives a JSON value its column's type without changing what it says. A value of another JSON type is not
 * parsed or rounded to make it fit: it is an {@link IllegalArgumentException}.
 */
final class Coercion {

    private Coercion() {
    }

    /** Types a JSON value that is present and not null. */
    static Object fromJson(JsonNode value, ColumnType type) {
        if (!value.isValueNode()) {
            throw new IllegalArgumentException("not a scalar");
        }
        try {
            return switch (type.kind()) {
                case STRING -> string(value);
                case LONG -> toLong(value);
                case INT -> Math.toIntExact(toLong(value));
                case DOUBLE -> toDouble(value);
                case BOOLEAN -> {
                    if (!value.isBoolean()) {
                        throw mismatch(value, "true or false");
                    }
                    yield value.booleanValue();
                }
                case TIMESTAMP -> value.isIntegralNumber() ? Instant.ofEpochMilli(toLong(value))
                        : Instant.parse(string(value));
                case DATE -> LocalDate.parse(string(value));
                case DECIMAL -> toDecimal(value, type);
            };
        } catch (NumberFormatException | ArithmeticException | DateTimeParseException e) {
            throw new IllegalArgumentException("not a " + type + ": " + value.asText(), e);
        }
    }

    private static String string(JsonNode value) {
        if (!value.isTextual()) {
            throw mismatch(value, "a string");
        }
        return value.textValue();
    }

    private static long toLong(JsonNode value) {
        if (!value.isIntegralNumber()) {
            throw mismatch(value, "a whole number");
        }
        if (!value.canConvertToLong()) {
            throw new ArithmeticException("out of range");
        }
        return value.longValue();
    }

    private static double toDouble(JsonNode value) {
        if (!value.isNumber()) {
            throw mismatch(value, "a number");
        }
        double number = value.doubleValue();
        if (value.isIntegralNumber() && (!value.canConvertToLong() || (long) number != value.longValue())) {
            throw new ArithmeticException("a double cannot hold it exactly");
        }
        return number;
    }

    /** The value must fit the scale exactly; it is never rounded. */
    private static BigDecimal toDecimal(JsonNode value, ColumnType type) {
        if (!value.isNumber() && !value.isTextual()) {
            throw mismatch(value, "a number");
        }
        BigDecimal number = value.isNumber() ? value.decimalValue() : new BigDecimal(value.textValue());
        number = number.setScale(type.scale(), RoundingMode.UNNECESSARY);
        if (number.precision() > type.precision()) {
            throw new ArithmeticException("more than " + type.precision() + " digits");
        }
        return number;
    }

    private static IllegalArgumentException mismatch(JsonNode value, String wanted) {
        return new IllegalArgumentException("not " + wanted + ": " + value);
    }
}
