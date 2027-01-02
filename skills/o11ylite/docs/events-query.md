# Events Query

Query spans, logs, and traces stored in o11ylite.

## Endpoints

| Method | Path                                      | Description                              |
|--------|-------------------------------------------|------------------------------------------|
| GET    | `/api/events/fields`                      | List all queryable fields with types      |
| GET    | `/api/services`                           | List discoverable services with cached type fields (excludes `unknown_service`, blank names) |
| GET    | `/api/services/summary`                   | Batch summary for all services in a time range |
| GET    | `/api/services/:service/overview`         | Service overview for a time range         |
| POST   | `/api/query/events`                       | Query events (table, time series, trace) |

All endpoints require `Authorization: Bearer <token>`.

`GET /api/services` excludes the OTel `unknown_service` placeholder and blank/whitespace-only names.

### Service overview

`GET /api/services/:service/overview?start=<epoch_ms>&end=<epoch_ms>&bucket_ms=<optional>`

Returns RED (Rate, Errors, Duration) signals grouped into **activities**
(work units) rather than assuming every workload is an HTTP request. Activity
kinds are ordered `http_server`, `rpc_server`, `messaging_consumer`,
`generic`. A service may have several activities (for example HTTP server
metrics plus Kafka consumer spans); **heterogeneous activity kinds are never
summed into one rate or error ratio**.

Each activity under `activities` contains:

- Metadata: `kind`, `label`, `unit`, `rate_label`, `latency_label`.
  - `http_server`: unit `requests`, labels `Request rate` / `Request latency`.
  - `rpc_server`: unit `requests`, labels `Request rate` / `Request latency`.
  - `messaging_consumer`: unit `messages`, labels `Message rate` /
    `Processing latency`.
  - `generic`: unit `operations`, labels `Operation rate` / `Operation latency`.
- `definitions`: `rate`, `error`, `latency` rules/exclusions for this activity.
- `provenance`: `source` (`metrics` or `spans`), `protocols`, `metrics`,
  `sampling` (`complete` or `sampled`), `approximate`, `latency_unit` (`s`),
  `source_latency_units`, and per-signal `rate_source` / `error_source` /
  `latency_source`.
- `coverage`: `status` (`ok`), `source` (`metrics` or `spans`),
  `operation_attrs` and `error_status` (`complete`, `partial`, or `missing`),
  and `issues` (`missing_operation_attrs`, `missing_error_status`).
- `summary`, `series` (per bucket), and `operations` with neutral
  `count`, `rate` (per second), `error_count`, `error_rate`, and
  `latency_p50` / `latency_p90` / `latency_p99` in seconds
  (`latency_unit: "s"`; source units such as `ms` are converted).
  `client_error_count` and `client_error_rate` are only populated for
  activities that classify client errors (HTTP); they are `null` for RPC,
  messaging, and generic activities. Values that cannot be derived are
  `null` (never fabricated zero); error fields are `null` when error-status
  coverage is partial/missing or there are no observations.

**Per-activity source selection** (first source with rows in the window):

- `http_server`: `http.server.request.duration`, else HTTP server spans
  (`span.kind = server` with HTTP method/route/status attributes).
- `rpc_server`: `rpc.server.call.duration` (or alias `rpc.server.duration`),
  else RPC server spans (RPC attributes/status, not HTTP/messaging).
- `messaging_consumer`: `messaging.process.duration`, else
  `messaging.client.operation.duration` rows with
  `messaging.operation.type = process`, else the same metric with
  `messaging.operation.type = receive`, else consumer spans
  (`span.kind = consumer`, or messaging operation type `process` / `receive`).
  Producer/send/publish/create/settle operations are excluded; sent messages
  are never mixed into consumer rate.
- `generic`: server spans without HTTP, RPC, or messaging attributes
  (`span.kind = server`, operation = span name).

Metrics for one activity kind are never combined with spans of the same kind
when the metric source exists. Span-fallback counts are observed from traces;
`provenance.sampling` is `sampled`, `provenance.approximate` is `true`, and
counts are not extrapolated.

**Messaging operation dimensions and errors:**

- Attributes (new semconv, with legacy fallbacks): `messaging.system.name`
  (`messaging.system`), `messaging.destination.name`
  (`messaging.destination.template`, `messaging.destination`),
  `messaging.destination.subscription.name`,
  `messaging.consumer.group.name` (`messaging.kafka.consumer.group`).
- Messaging metric errors count observations with non-empty `error.type`;
  `error.type` is only set on failures. Error coverage is `missing` (error
  fields `null`) unless the metric metadata records the `attr.error.type`
  attribute. Consumer span errors use `error.type` or `span.status_code =
  ERROR`.
- HTTP metrics/spans classify 5xx as errors and report 4xx separately as
  `client_error_count` / `client_error_rate` (excluded from Error rate). RPC
  metrics/spans treat any non-OK RPC/gRPC status as an error; 4xx client-error
  classification does not apply. When `error_status` coverage is `partial` or
  `missing`, or there are no observations, error fields are `null`.
- Latency comes from the same selected source as count/rate (metric histogram
  buckets or observed span durations). Application errors from logs/exceptions
  are never mixed into Error rate.

**Service-level `coverage`** contains `status` (`ok`, `no_data`,
`missing_activity_source`, or `stale`), `traces`, `logs`, `has_metrics`,
`last_activity_at`, and `issues` (`missing_traces`, `missing_logs`, and the
status issue when not `ok`). `missing_activity_source` means telemetry exists
but no supported activity metric or span was found. Per-source operation/error
coverage is on each activity. Unknown services return 404 `service_not_found`.
Responses include `latest_trace` when spans exist, plus cached service type
fields (`type`, `type_label`, `type_source`, `type_confidence`), described
below.

**Operations** are grouped only by the applicable identity fields for the
activity kind (span names do not split HTTP, RPC, or messaging operations):

- HTTP: `http_method` + `http_route`, `operation` = `METHOD route`; falls back
  to span name when both identity fields are absent.
- RPC: `rpc_service` + `rpc_method`, `operation` = `service/method`; falls back
  to span name when both identity fields are absent.
- Messaging: `messaging_system`, `messaging_destination`,
  `messaging_subscription`, `messaging_consumer_group`,
  `messaging_operation_type` (`process` or `receive`); `operation` joins the
  non-empty identity fields with `/` (for example `kafka/orders/sub/group`).
  Falls back to span name when all messaging identity fields are absent.
- Generic: `span_name` = `operation`.
- All activity kinds include `span_name` (null unless fallback) and `operation`
  (null when identity is unknown).

### Observed dependencies

The service overview response includes top-level `observed_dependencies`:
outbound cross-service dependencies derived from trace span parent-child pairs.
An edge exists when a caller span (parent) on this service has a callee span
(child) on another service in the same trace (`child.parent_span_id =
parent.span_id`). Internal spans (for example OBI `in queue` / `processing`),
same-service parent-child pairs, non-span events, and spans without trace
context are excluded. Client metric attributes such as `server.address` are
not used as a dependency source, so reverse-proxy `Host` header rewriting
cannot create a false edge.

```json
{
  "provenance": {
    "source": "traces",
    "method": "span_parent_child",
    "sampling": "sampled",
    "approximate": true,
    "uses_client_metrics": false,
    "destination_source": "callee_span_service",
    "latency_source": "caller_span_duration",
    "error_source": "caller_callee_span_status",
    "latency_unit": "s"
  },
  "coverage": {
    "status": "ok",
    "traces": true,
    "spans_in_range": 10,
    "traces_in_range": 6,
    "cross_service_edges": 4,
    "issues": []
  },
  "empty_reason": null,
  "dependencies": [
    {
      "direction": "outbound",
      "source_service": "edge",
      "target_service": "api",
      "call_count": 4,
      "call_rate": 0.06666666666666667,
      "last_observed_at": 1798532643088,
      "error_status": "complete",
      "error_count": 0,
      "error_rate": 0.0,
      "latency_status": "complete",
      "latency_observed_count": 4,
      "latency_p50": 0.0001048525,
      "latency_p90": 0.0001168365,
      "latency_p99": 0.000120545,
      "latency_unit": "s",
      "source": "traces",
      "evidence": "span_parent_child"
    }
  ]
}
```

- Dependencies are service-level, outbound only (`source_service` ->
  `target_service`), sorted by `call_count` descending then target name.
- Trace evidence is observed: counts and rates are observed span pairs, not
  extrapolated request totals, and `provenance.sampling` is `sampled` /
  `approximate` is `true`. `call_rate` is observed calls per second over the
  requested window. Incomplete trace pairs (missing parent or child span) are
  not guessed.
- `latency_*` quantiles are computed from caller (parent) span durations in
  seconds. `latency_status` is `complete`, `partial`, or `missing`, and
  `latency_observed_count` reports how many edge observations had a duration.
- `error_*` counts failed observed calls when `error_status` is `complete`:
  either span reports HTTP 5xx, a non-OK RPC/gRPC status, `error.type`, or
  `span.status_code = ERROR`. Failure signals are evaluated independently, so
  a span with HTTP 200 plus a non-OK `rpc.grpc.status_code` still counts as
  failed; HTTP 4xx is excluded from the span-status fallback so client errors
  are not counted as dependency errors, and an `error.type` that only repeats
  the span's HTTP 4xx status is excluded as well. Outcome coverage requires an
  explicit HTTP/RPC status, `error.type`, or `ok`/`error` span status; `unset`
  alone is unknown. `error_count` and `error_rate` are `null` when
  `error_status` is `partial` or `missing`.
- `coverage` counts non-internal spans and distinct traces for this service in
  the range, plus the observed cross-service edge count. `coverage.status` is
  `ok` when at least one dependency exists, otherwise `empty` with
  `empty_reason`:
  - `missing_traces`: no trace span rows for this service in the range
    (`span_event` and log rows alone do not count as trace span evidence).
  - `no_cross_service_edges`: traces exist, but no matched cross-service
    parent-child span pairs were observed (a leaf service, or trace context
    was not propagated across services). `coverage.issues` mirrors the reason.

### Batch service summary

`GET /api/services/summary?start=<epoch_ms>&end=<epoch_ms>`

Returns one response for all discoverable services over the range:
`{"window": {"start_ms", "end_ms"}, "services": [{"name", "activities", "coverage", "last_telemetry_at"}]}`.
Each activity has the same metadata, `definitions`, `provenance`, `coverage`,
and `summary` fields/units as the detail overview but omits `series` and
`operations`. Activity kinds are selected independently per service (metric
adapters first, then span fallback) and never summed. Services without an
activity source have an empty `activities` array and `coverage.status` of
`missing_activity_source`, `stale`, or `no_data`; `last_telemetry_at` is the
latest stored metric/event timestamp for the service (or `null`).
Entries also include the cached service type fields (`type`, `type_label`,
`type_source`, `type_confidence`).

### Service types

`/api/services` entries, summary entries, and service overviews include:

```json
{"type": "nginx", "type_label": "nginx", "type_source": "k8s", "type_confidence": "high"}
```

- `type`: stable id — runtime (`go`, `java`, `python`, `nodejs`, `dotnet`, `ruby`, `php`, `rust`),
  component/database (`nginx`, `traefik`, `envoy`, `kafka`, `mysql`, `postgresql`, `mongodb`, `redis`),
  or `generic` fallback.
- `type_label`: human label for UI display.
- `type_source`: strongest evidence used — `otel_sdk`, `process_runtime`, `db_attributes`,
  `db_server_metrics`, `k8s`, `heuristic`, or `unknown`.
- `type_confidence`: `high`, `medium`, or `low`.

Types are derived asynchronously by the telemetry catalog from ingested evidence
(OTel/SDK attributes > DB/protocol attributes > Kubernetes/workload metadata >
executable/service-name heuristic), persist across requests, and never affect service
grouping or identity. Missing or unknown evidence returns `generic` with source `unknown`.

---

## GET /api/events/fields

Returns all fields the query engine knows about.

**Response:**
```json
[
  {"name": "service", "type": "string"},
  {"name": "span.duration_ms", "type": "float"},
  {"name": "span.status_code", "type": "string"},
  {"name": "timestamp", "type": "instant"},
  {"name": "trace_id", "type": "string"}
]
```

Field types: `string`, `integer`, `float`, `boolean`, `instant`.

---

## POST /api/query/events

The main query endpoint. Send a JSON body describing what to query.

### Request body

```json
{
  "time_range": {"start": 1700000000000, "end": 1700003600000},
  "visualization": {"type": "table"},
  "filter": { ... },
  "aggregations": [ ... ],
  "group_by": ["service"],
  "having": { ... },
  "limit": 100,
  "cursor": null
}
```

| Field           | Required | Description                                              |
|-----------------|----------|----------------------------------------------------------|
| `time_range`    | Yes      | `{start, end}` — Unix epoch milliseconds                |
| `visualization` | Yes      | `{type: "table" | "time_series" | "trace", ...}`        |
| `filter`        | No       | Filter expression (see below)                            |
| `aggregations`  | No       | Array of aggregation specs                               |
| `group_by`      | No       | Array of field names to group by                         |
| `having`        | No       | Filter on aggregation results (requires `aggregations`)  |
| `limit`         | No       | 1–10000, default 100                                     |
| `cursor`        | No       | Pagination cursor (table without aggregations only)      |

### Filter expression

Filters are recursive. Combine with `and`/`or`.

**Simple filter:**
```json
{"field": "service", "op": "=", "value": "api-gateway"}
```

**Compound filter:**
```json
{
  "and": [
    {"field": "service", "op": "=", "value": "api-gateway"},
    {"field": "span.duration_ms", "op": ">", "value": 1000}
  ]
}
```

**Operators by field type:**

| Type      | Operators                                        |
|-----------|--------------------------------------------------|
| `string`  | `=`, `!=`, `contains`, `exists`, `starts-with`, `not-in` |
| `integer` | `=`, `!=`, `>`, `<`, `>=`, `<=`, `exists`, `not-in`      |
| `float`   | `=`, `!=`, `>`, `<`, `>=`, `<=`, `exists`, `not-in`      |
| `boolean` | `=`, `!=`, `exists`, `not-in`                            |
| `instant` | `=`, `!=`, `>`, `<`, `>=`, `<=`, `exists`, `not-in`      |

The `exists` operator takes no `value` — it checks if the field is present.
`not-in` takes a non-empty list of values and matches rows where the field is
missing/null/empty or is not equal to any listed value.

### Aggregations

```json
{
  "aggregations": [
    {"id": "A", "function": "count", "field": "*"},
    {"id": "B", "function": "p99", "field": "span.duration_ms"}
  ]
}
```

- `id` — single uppercase letter A–Z (unique within the query)
- `function` — `count`, `sum`, `avg`, `min`, `max`, `p50`, `p90`, `p99`
- `field` — field name, or `"*"` for `count(*)`

### Having expression

Filter on aggregation results. Only valid when `aggregations` is present.

```json
{"ref": "A", "op": ">", "value": 100}
```

- `ref` — references an aggregation `id`
- `op` — `>`, `<`, `>=`, `<=`, `=`, `!=`
- `value` — number

Compound having uses `and`/`or` just like filters.

---

## Visualization types

### table

Raw rows or aggregated results.

**Request:**
```json
{
  "visualization": {
    "type": "table",
    "sort": {"field": "span.duration_ms", "order": "desc"},
    "displayed_fields": ["service", "name", "span.duration_ms"]
  }
}
```

Sort can reference a field (`{"field": ..., "order": ...}`) or an aggregation (`{"ref": "A", "order": "desc"}`).

**Response:**
```json
{
  "data": {
    "rows": [
      {"service": "api-gateway", "name": "HTTP GET /users", "span.duration_ms": 1234.5}
    ],
    "total_count": 42,
    "has_more": true,
    "next_cursor": "eyJzIj...",
    "columns": [{"ref": "A", "key": "count(*)"}]
  },
  "metadata": {"query_time_ms": 15, "has_more": true}
}
```

- `columns` — only present when aggregations are used
- `next_cursor` — pass as `cursor` in the next request to paginate (only without aggregations)

### time_series

Bucketed time series. Requires at least one aggregation.

**Request:**
```json
{
  "visualization": {"type": "time_series", "bucket_ms": 60000},
  "aggregations": [{"id": "A", "function": "count", "field": "*"}],
  "group_by": ["service"]
}
```

`bucket_ms` is optional — auto-selected based on time range if omitted.

Optional visualization fields:
- `overlay` (boolean, default `false`) — draw all series in a single chart instead of one chart per aggregation.
- `render_as` (`"line"` | `"stacked_area"` | `"bar"`, default `"line"`) — draw each series as a line, as a filled region stacked on top of the others, or as a stacked bar per bucket. Stacked area and bar treat missing buckets as 0 so the stack has no holes; pick either for part-of-whole views (e.g. request count by status code).

**Response:**
```json
{
  "data": {
    "bucket_ms": 60000,
    "start_ms": 1700000000000,
    "end_ms": 1700003600000,
    "series": [
      {
        "labels": {"service": "api-gateway"},
        "name": "count(*)",
        "data": [
          {"timestamp": 1700000000000, "value": 42},
          {"timestamp": 1700000060000, "value": 38}
        ]
      }
    ]
  },
  "metadata": {"query_time_ms": 25, "has_more": false}
}
```

One series per `(labels, aggregation)` combination.

### trace

Waterfall view for a single trace. Requires a `trace_id` filter.

**Request:**
```json
{
  "time_range": {"start": 1700000000000, "end": 1700003600000},
  "visualization": {"type": "trace"},
  "filter": {"field": "trace_id", "op": "=", "value": "abc123def456"}
}
```

**Response:**
```json
{
  "data": {
    "spans": [
      {
        "span_id": "span_001",
        "parent_span_id": null,
        "name": "HTTP GET /users",
        "service": "api-gateway",
        "meta.signal_type": "span",
        "span.status_code": "OK",
        "span.duration_ms": 45.2,
        "timestamp": 1700000000123.456
      },
      {
        "span_id": "span_002",
        "parent_span_id": "span_001",
        "name": "SELECT users",
        "service": "user-service",
        "meta.signal_type": "span",
        "span.status_code": "OK",
        "span.duration_ms": 12.1,
        "timestamp": 1700000000130.0
      }
    ],
    "total_count": 2
  },
  "metadata": {"query_time_ms": 8, "has_more": false}
}
```

Spans are ordered by timestamp. `meta.signal_type` is `"span"` or `"span_event"`. Hard limit of 1000 spans per trace.

---

## Examples

### Find slow spans in the last hour

```json
{
  "time_range": {"start": 1700000000000, "end": 1700003600000},
  "visualization": {
    "type": "table",
    "sort": {"field": "span.duration_ms", "order": "desc"}
  },
  "filter": {"field": "span.duration_ms", "op": ">", "value": 1000},
  "limit": 20
}
```

### Error rate by service over time

```json
{
  "time_range": {"start": 1700000000000, "end": 1700003600000},
  "visualization": {"type": "time_series"},
  "filter": {"field": "span.status_code", "op": "=", "value": "ERROR"},
  "aggregations": [{"id": "A", "function": "count", "field": "*"}],
  "group_by": ["service"]
}
```

### Top endpoints by request count

```json
{
  "time_range": {"start": 1700000000000, "end": 1700003600000},
  "visualization": {
    "type": "table",
    "sort": {"ref": "A", "order": "desc"}
  },
  "aggregations": [{"id": "A", "function": "count", "field": "*"}],
  "group_by": ["name"],
  "limit": 10
}
```

### Look up a specific trace

```json
{
  "time_range": {"start": 1700000000000, "end": 1700003600000},
  "visualization": {"type": "trace"},
  "filter": {"field": "trace_id", "op": "=", "value": "abc123def456"}
}
```

---

## Errors

| Status | Error                  | Cause                                         |
|--------|------------------------|-----------------------------------------------|
| 400    | `invalid_request`      | Schema validation failed (missing/invalid fields) |
| 400    | `invalid_filter`       | Operator not valid for field type              |
| 400    | `Field 'X' does not exist` | Query references a column not present in the events schema (deleted, GC'd, never observed, or typo'd) |
| 401    | `unauthorized`         | Missing or invalid Bearer token                |
