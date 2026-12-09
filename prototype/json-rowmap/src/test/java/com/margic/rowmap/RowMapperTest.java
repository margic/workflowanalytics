package com.margic.rowmap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class RowMapperTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String ORDER_SPEC = """
            name: OrderRow
            namespace: test.orders
            columns:
              - { name: orderId,   type: string,          from: /id, required: true }
              - { name: customer,  type: string,          from: /customer/name }
              - { name: quantity,  type: int,             from: /lines/0/quantity }
              - { name: weight,    type: double,          from: /weight }
              - { name: gift,      type: boolean,         from: /gift }
              - { name: placedAt,  type: timestamp,       from: /placedAt, required: true }
              - { name: shipOn,    type: date,            from: /shipOn }
              - { name: total,     type: "decimal(10,2)", from: /total, onInvalid: { flag: BAD_TOTAL } }
              - { name: region,    type: string,          from: "/a~1b", onMissing: { flag: NO_REGION } }
              - { name: loadedBy,  type: string }
            """;

    private final RowMapper mapper = new RowMapper(RowSpec.read(ORDER_SPEC));

    @Test
    void copiesEveryTypeFromNestedPathsInColumnOrder() throws Exception {
        MapResult.Row row = row("""
                { "id": "o-1", "customer": { "name": "Ada" }, "lines": [ { "quantity": 3 } ], "weight": 1.5,
                  "gift": true, "placedAt": "2026-12-04T09:12:06Z", "shipOn": "2026-12-06", "total": "19.90",
                  "a/b": "north", "loadedBy": "not copied", "ignored": { "secret": true } }
                """);

        assertThat(row.values().keySet()).containsExactlyElementsOf(mapper.spec().columnNames());
        assertThat(row.get("orderId")).isEqualTo("o-1");
        assertThat(row.get("customer")).isEqualTo("Ada");
        assertThat(row.get("quantity")).isEqualTo(3);
        assertThat(row.get("weight")).isEqualTo(1.5);
        assertThat(row.get("gift")).isEqualTo(true);
        assertThat(row.get("placedAt")).isEqualTo(Instant.parse("2026-12-04T09:12:06Z"));
        assertThat(row.get("shipOn")).isEqualTo(LocalDate.of(2026, 12, 6));
        assertThat(row.get("total")).isEqualTo(new BigDecimal("19.90"));
        assertThat(row.get("region")).isEqualTo("north");
        // A column without 'from' is left for the application, even if the document has a field of that name.
        assertThat(row.get("loadedBy")).isNull();
        assertThat(row.flags()).isEmpty();
    }

    @Test
    void appliesEachColumnsPolicyAndCollectsTheFlags() throws Exception {
        MapResult.Row row = row("""
                { "id": "o-2", "placedAt": 1796375526000, "total": 19.999, "customer": null }
                """);

        assertThat(row.get("customer")).isNull();
        assertThat(row.get("placedAt")).isEqualTo(Instant.ofEpochMilli(1796375526000L));
        assertThat(row.get("total")).isNull();
        assertThat(row.get("region")).isNull();
        assertThat(row.flags()).containsExactly("BAD_TOTAL", "NO_REGION");
    }

    @Test
    void rejectsADocumentThatBreaksARejectPolicy() throws Exception {
        assertThat(mapper.map(JSON.readTree("{ \"placedAt\": \"2026-12-04T09:12:06Z\" }")))
                .isEqualTo(new MapResult.Rejected("orderId", "missing field '/id'"));

        MapResult badTime = mapper.map(JSON.readTree("{ \"id\": \"o-4\", \"placedAt\": \"yesterday\" }"));
        assertThat(badTime).isInstanceOf(MapResult.Rejected.class);
        assertThat(((MapResult.Rejected) badTime).message()).startsWith("column 'placedAt': not a timestamp");

        // Invalid values reject unless the column says otherwise.
        MapResult badQuantity = mapper.map(JSON.readTree(
                "{ \"id\": \"o-5\", \"placedAt\": \"2026-12-04T09:12:06Z\", \"lines\": [ { \"quantity\": 2.5 } ] }"));
        assertThat(badQuantity).isInstanceOf(MapResult.Rejected.class);

        MapResult notScalar = mapper.map(JSON.readTree("{ \"id\": { \"x\": 1 }, \"placedAt\": 0 }"));
        assertThat(notScalar).isEqualTo(new MapResult.Rejected("orderId", "not a scalar"));
    }

    @Test
    void neverParsesAValueOutOfAnotherJsonType() throws Exception {
        RowSpec lenient = RowSpec.read("""
                name: Typed
                columns:
                  - { name: text,   type: string,  from: /text,   onInvalid: { flag: TEXT } }
                  - { name: count,  type: long,    from: /count,  onInvalid: { flag: COUNT } }
                  - { name: ratio,  type: double,  from: /ratio,  onInvalid: { flag: RATIO } }
                  - { name: active, type: boolean, from: /active, onInvalid: { flag: ACTIVE } }
                  - { name: day,    type: date,    from: /day,    onInvalid: { flag: DAY } }
                """);

        MapResult.Row row = (MapResult.Row) new RowMapper(lenient).map(JSON.readTree(
                "{ \"text\": 42, \"count\": \"42\", \"ratio\": \"0.5\", \"active\": \"true\", \"day\": 20261204 }"));

        assertThat(row.values().values()).containsOnlyNulls();
        assertThat(row.flags()).containsExactly("TEXT", "COUNT", "RATIO", "ACTIVE", "DAY");
    }

    @Test
    void specsCanBeBuiltInLayers() throws Exception {
        RowSpec spec = mapper.spec()
                .plus(java.util.List.of(ColumnSpec.of("channel", ColumnType.STRING)))
                .with("channel", c -> c.withFrom(ColumnSpec.pointer("meta", "sales/channel"))
                        .withOnMissing(Policy.flag("NO_CHANNEL")));

        MapResult.Row row = (MapResult.Row) new RowMapper(spec).map(JSON.readTree(
                "{ \"id\": \"o-6\", \"placedAt\": 0, \"a/b\": \"east\", \"meta\": { \"sales/channel\": \"WEB\" } }"));

        assertThat(spec.column("channel").orElseThrow().from()).isEqualTo("/meta/sales~1channel");
        assertThat(row.get("channel")).isEqualTo("WEB");
    }

    @Test
    void refusesASpecThatCannotWork() {
        RowSpec spec = RowSpec.read("""
                name: Bad
                columns:
                  - { name: a, type: string, from: no-slash }
                  - { name: a, type: long, from: /a }
                  - { name: b, type: long, from: /b, required: true, onInvalid: { flag: X } }
                """);

        assertThat(spec.problems()).hasSize(3)
                .anyMatch(p -> p.contains("not a JSON Pointer"))
                .anyMatch(p -> p.contains("more than once"))
                .anyMatch(p -> p.contains("'b' is required, so onMissing and onInvalid must be reject"));
        assertThatThrownBy(() -> new RowMapper(spec)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> RowSpec.read("{ name: X, colums: [] }")).hasMessageContaining("colums");
        assertThatThrownBy(() -> RowSpec.read("{ name: X, columns: [ { name: a, type: text } ] }"))
                .hasMessageContaining("unknown column type 'text'");
        assertThatThrownBy(() -> RowSpec.read("{ name: X, columns: [ { name: a, type: long, derive: f } ] }"))
                .hasMessageContaining("derive");
        assertThatThrownBy(() -> RowSpec.read(
                "{ name: X, columns: [ { name: a, type: long, from: /a, onInvalid: { use: 0 } } ] }"))
                .hasMessageContaining("a policy is reject, blank or { flag: NAME }");
    }

    private MapResult.Row row(String json) throws Exception {
        MapResult result = mapper.map(JSON.readTree(json));
        assertThat(result).isInstanceOf(MapResult.Row.class);
        return (MapResult.Row) result;
    }
}
