# OBI Kubernetes capture fixture

Compact, real-data fixture used by the OTLP ingestion integration tests.

## Provenance

Captured from OpenTelemetry eBPF Instrumentation (OBI) `v1.0.1`
(Helm chart `opentelemetry-ebpf-instrumentation-0.16.8`) on a single-node
kind cluster (`obi-demo`, Kubernetes `v1.34.0`):

- Application: `edge` nginx reverse proxy -> `api` nginx, all requests HTTP 200
- Collector: OTLP Collector with file exporter (JSONL)
- Source archive: `tmp/obi-capture-fixture` branch, commit
  `2ad9424aca0805a70f484e352b59a79c5129657d`,
  `.tmp-capture/obi-sample-kubernetes.zip`
  (SHA-256 `4c5cb3e0eebd284726bc49dd802ad856565e8343ed37450fc1666f36b6158c54`)
- Source files:
  - `obi-metrics-otlp.jsonl` (SHA-256 `b170926a4e85b3b9ed122ac031911a4bf603f2e173f8ed81901d4ca435887d29`)
  - `obi-traces-otlp.jsonl` (SHA-256 `a9895de42739f4f30b7ea30d769d05c2fd0daaaa420bd1ea95e1ca3d70c8e51e`)

The full capture has 3009 spans in 531 traces (services `edge` and `api`),
six cumulative explicit-bucket histogram metrics plus `target.info`, and no
logs. Metrics carry exemplars; resource attributes include `k8s.namespace.name`,
`k8s.deployment.name`, `k8s.pod.name`, `k8s.node.name`, `k8s.container.name`,
`k8s.replicaset.name`, `k8s.pod.uid`, `service.namespace`, and an empty
`k8s.cluster.name`.

## Committed subset

- `metrics.jsonl` — the original lines 0-2 of `obi-metrics-otlp.jsonl` verbatim:
  one cumulative histogram snapshot, one `target.info` snapshot, and a second
  cumulative histogram snapshot one minute later. The two snapshots cover all
  six histogram metric names (`http.server.*`, `http.client.*`); the first
  initializes cumulative-to-delta state and the second produces delta rows.
  `target.info` resources omit `service.name`, so current ingestion attributes
  them to `unknown_service`.
- `traces.jsonl` — derived from line 0 of `obi-traces-otlp.jsonl` by keeping
  all spans for two complete traces of each root endpoint (`GET /`,
  `GET /api/items`, `GET /api/users/*`). Resource, scope, and span objects are
  preserved unchanged. Subset: 34 spans, 6 traces, 22 `edge` spans and 12
  `api` spans, including 20 OBI internal spans (`in queue`, `processing`).
  Selected trace IDs:
  `0860c0a8f404c3591b5b3da6cab62da5`,
  `1bc34302061d500b618613f28f211792`,
  `01e2d810db7bcdf3f45486d1d2bdf869`,
  `0cf3384673bd18cc1c602dcaebb09540`,
  `266d074b27e90df025a566aa8bbacd16`,
  `48d0b38fb24fef51d4e70189dadb5be6`.

Tests avoid asserting raw trace/span ID strings so this fixture exercises
ingestion independently of ID encoding fixes.
