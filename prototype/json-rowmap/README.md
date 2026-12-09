# json-rowmap

Copies values from a JSON document into one typed row, as a metadata spec describes, and writes rows to Parquet.

The spec says which columns a row has, each column's type, where in the document its value is copied from, and
what to do when the value is missing or wrong. Nothing else in the document reaches the row.

The mapper does not change values. It does not compute, combine, default or replace them, and it does not
parse a value out of another JSON type. This makes it suitable for audit records, where a changed value is a
control issue.

## Example

```yaml
name: OrderRow
namespace: shop.orders
columns:
  - { name: orderId,  type: string,          from: /id,            required: true }
  - { name: customer, type: string,          from: /customer/name }
  - { name: placedAt, type: timestamp,       from: /placedAt,      required: true }
  - { name: total,    type: "decimal(10,2)", from: /total,         onInvalid: { flag: BAD_TOTAL } }
  - { name: state,    type: string,          from: /address/state }
```

`state` is optional with the default `onMissing: blank`. A document written before the address is resolved has
no `/address/state`, so its row has a null `state`; a later document that holds the value gets it copied.

```java
RowSpec spec = RowSpec.read(yaml);
RowMapper mapper = new RowMapper(spec);
Schema schema = AvroRows.schema(spec);

List<GenericRecord> records = new ArrayList<>();
switch (mapper.map(jsonNode)) {
    case MapResult.Row row -> records.add(AvroRows.record(schema, row));
    case MapResult.Rejected rejected -> log.warn(rejected.message());
}
byte[] parquetFile = ParquetBytes.write(schema, records, "ZSTD");
```

## The spec

| Key | Meaning |
| :--- | :--- |
| `name`, `namespace` | The record name in the Parquet file's schema. |
| `columns` | The columns, in file order. |

Each column:

| Key | Meaning |
| :--- | :--- |
| `name` | Column name: letters, digits and underscores. |
| `type` | `string`, `int`, `long`, `double`, `boolean`, `timestamp`, `date` or `decimal(precision,scale)`. |
| `from` | [JSON Pointer](https://datatracker.ietf.org/doc/html/rfc6901) to the value, such as `/customer/name` or `/lines/0/sku`. |
| `required` | `true` if the column can never be null. The default is `false`. |
| `onMissing` | What to do when there is no value. The default is `reject` for a required column, `blank` for others. |
| `onInvalid` | What to do when the value does not fit the type. The default is `reject`. |

A column without `from` is in the schema but the mapper leaves it null. The application can fill it on the
record that `AvroRows.record` returns.

A policy (`onMissing`, `onInvalid`) is one of:

| Policy | Effect |
| :--- | :--- |
| `reject` | The document does not become a row. `map` returns `Rejected` with the column and the reason. |
| `blank` | The column is null. |
| `{ flag: X }` | The column is null and `X` is added to the row's flags. |

A required column must use `reject` for both. The flags are returned in `Row.flags()`; the mapper does not
write them to a column.

## Types

| Type | Accepted JSON | Value in `Row` | Parquet |
| :--- | :--- | :--- | :--- |
| `string` | String | `String` | `STRING` |
| `int`, `long` | Whole number in range | `Integer`, `Long` | `INT32`, `INT64` |
| `double` | Number that a double holds exactly | `Double` | `DOUBLE` |
| `boolean` | `true` or `false` | `Boolean` | `BOOLEAN` |
| `timestamp` | String with an ISO-8601 instant such as `2026-12-04T09:12:06Z`, or whole milliseconds since 1970 | `Instant` | `TIMESTAMP(MILLIS, UTC)` |
| `date` | String with an ISO-8601 date such as `2026-12-04` | `LocalDate` | `DATE` |
| `decimal(p,s)` | Number, or string that holds one, with at most `s` decimal places and `p` digits | `BigDecimal` | `DECIMAL(p,s)` |

A value of any other JSON type is invalid: the string `"42"` is not a `long`, and the number `42` is not a
`string`. An object or array is never a valid value. A decimal is never rounded.

Two things to know:

- A timestamp is stored to the millisecond and in UTC. Digits finer than a millisecond are dropped, and an
  offset such as `+01:00` is converted to UTC.
- To keep decimals exact, parse the document with Jackson's `USE_BIG_DECIMAL_FOR_FLOATS`.

## Building specs in layers

A spec is an immutable value. `spec.plus(columns)` adds columns at the end, and
`spec.with("total", c -> c.withFrom("/amount"))` changes one column. An application can therefore keep the
shared columns in one YAML file and add the columns and sources that vary at runtime.

`spec.problems()` lists what is wrong with a spec. `new RowMapper(spec)` fails if that list is not empty.

## Limits

- One document gives one row. Arrays cannot be expanded into several rows.
- Parquet is written through `parquet-avro` to a byte array in memory, which brings the Hadoop client jars.

## Build

Java 21 and Maven:

```bash
mvn test
```
