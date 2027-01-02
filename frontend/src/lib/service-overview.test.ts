import { describe, expect, it } from "vitest"

import {
  activityCoverageTooltip,
  buildServiceActivityRows,
  buildServiceHref,
  DEFAULT_SERVICE_ACTIVITY_SORT,
  describeActivityCoverage,
  describeServiceCoverage,
  operationExploreFilters,
  operationLogFilters,
  operationTraceFilters,
  serviceCoverageTooltip,
  signalInfo,
  sortServiceActivityRows,
  summarizeActivityRate,
  summarizeError,
} from "./service-overview"
import type {
  ServiceActivity,
  ServiceActivityCoverage,
  ServiceOverviewCoverage,
  QueryFilter,
  ServiceOverviewOperation,
  ServiceOverviewSummary,
  ServiceProvenance,
  ServiceRedDefinitions,
  ServiceSummaryEntry,
} from "@/types"

function serviceCoverage(
  overrides: Partial<ServiceOverviewCoverage> = {},
): ServiceOverviewCoverage {
  return {
    status: "ok",
    traces: true,
    logs: true,
    has_metrics: true,
    last_activity_at: 1000,
    issues: [],
    ...overrides,
  }
}

function activityCoverage(
  overrides: Partial<ServiceActivityCoverage> = {},
): ServiceActivityCoverage {
  return {
    status: "ok",
    source: "metrics",
    operation_attrs: "complete",
    error_status: "complete",
    issues: [],
    ...overrides,
  }
}

function provenance(overrides: Partial<ServiceProvenance> = {}): ServiceProvenance {
  return {
    source: "metrics",
    protocols: ["http"],
    metrics: ["http.server.request.duration"],
    sampling: "complete",
    approximate: false,
    latency_unit: "s",
    source_latency_units: ["s"],
    rate_source: "http.server.request.duration",
    error_source: "http.response.status_code",
    latency_source: "http.server.request.duration",
    ...overrides,
  }
}

const definitions: ServiceRedDefinitions = {
  rate: {
    name: "Request rate",
    unit: "requests",
    definition: "One count per inbound HTTP server request.",
    source_priority: ["http.server.request.duration", "server_spans"],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed server requests. HTTP 5xx responses count as errors; HTTP 4xx responses are excluded.",
    rules: [],
    client_errors_classified: true,
    application_errors_included: false,
  },
  latency: {
    name: "Request latency",
    definition: "Server-side request latency from the same source as Request rate.",
    unit: "s",
    quantiles: ["p50", "p90", "p99"],
    source_priority: ["http.server.request.duration", "server_spans"],
  },
}

function summary(
  overrides: Partial<ServiceOverviewSummary> = {},
): ServiceOverviewSummary {
  return {
    count: 10,
    rate: 0.5,
    error_count: 2,
    error_rate: 0.2,
    client_error_count: 1,
    client_error_rate: 0.1,
    latency_p50: 0.01,
    latency_p90: 0.02,
    latency_p99: 0.03,
    latency_unit: "s",
    ...overrides,
  }
}

function activity(overrides: Partial<ServiceActivity> = {}): ServiceActivity {
  return {
    kind: "http_server",
    label: "HTTP server",
    unit: "requests",
    rate_label: "Request rate",
    latency_label: "Request latency",
    definitions,
    provenance: provenance(),
    coverage: activityCoverage(),
    summary: summary(),
    ...overrides,
  }
}

function operation(
  overrides: Partial<ServiceOverviewOperation> = {},
): ServiceOverviewOperation {
  return {
    operation: "GET /orders",
    http_method: "GET",
    http_route: "/orders",
    rpc_service: null,
    rpc_method: null,
    messaging_system: null,
    messaging_destination: null,
    messaging_subscription: null,
    messaging_consumer_group: null,
    messaging_operation_type: null,
    span_name: null,
    count: 10,
    rate: 0.5,
    error_count: 2,
    error_rate: 0.2,
    client_error_count: 1,
    client_error_rate: 0.1,
    latency_p50: 0.01,
    latency_p90: 0.02,
    latency_p99: 0.03,
    ...overrides,
  }
}

const excludedProcessOperations = [
  "receive",
  "create",
  "send",
  "send_batch",
  "publish",
  "settle",
  "create_batch",
]

function processPredicate(fields: string[]): QueryFilter {
  return {
    or: [
      {
        and: [
          { field: "span.kind", op: "=", value: "consumer" },
          ...fields.map((field) => ({
            field,
            op: "not-in" as const,
            value: excludedProcessOperations,
          })),
        ],
      },
      {
        and: [
          { field: "span.kind", op: "!=", value: "consumer" },
          fields.length === 1
            ? { field: fields[0], op: "=", value: "process" }
            : {
                or: fields.map((field) => ({
                  field,
                  op: "=",
                  value: "process",
                })),
              },
        ],
      },
    ],
  }
}

function matchesFilter(
  span: Record<string, unknown>,
  filter: QueryFilter,
): boolean {
  if ("and" in filter) {
    return filter.and.every((child) => matchesFilter(span, child))
  }
  if ("or" in filter) {
    return filter.or.some((child) => matchesFilter(span, child))
  }
  const value = span[filter.field]
  if (filter.op === "not-in") {
    if (value == null || value === "") return true
    const excluded = Array.isArray(filter.value)
      ? filter.value
      : [filter.value]
    return !excluded.includes(value as string | number | boolean)
  }
  if (filter.op === "=") return value === filter.value
  if (filter.op === "!=") return value != null && value !== filter.value
  return false
}

function matchesAllFilters(
  span: Record<string, unknown>,
  filters: QueryFilter[],
): boolean {
  return filters.every((filter) => matchesFilter(span, filter))
}

describe("describeServiceCoverage", () => {
  it("labels missing activity sources by the telemetry that is present", () => {
    expect(
      describeServiceCoverage(
        serviceCoverage({
          status: "missing_activity_source",
          traces: true,
          logs: false,
          has_metrics: false,
        }),
      ),
    ).toEqual({
      label: "Traces only",
      detail: "No supported activity metric or span",
      tone: "warning",
    })
    expect(
      describeServiceCoverage(
        serviceCoverage({
          status: "missing_activity_source",
          traces: false,
          logs: true,
          has_metrics: false,
        }),
      ).label,
    ).toBe("Logs only")
    const base = serviceCoverage({
      status: "missing_activity_source",
      has_metrics: false,
    })
    expect(
      describeServiceCoverage({ ...base, traces: true, logs: false, has_metrics: true })
        .label,
    ).toBe("Traces + metrics")
    expect(
      describeServiceCoverage({ ...base, traces: false, logs: true, has_metrics: true })
        .label,
    ).toBe("Logs + metrics")
    expect(
      describeServiceCoverage({ ...base, traces: true, logs: true, has_metrics: true })
        .label,
    ).toBe("Traces + logs + metrics")
    expect(
      describeServiceCoverage({ ...base, traces: true, logs: true }).label,
    ).toBe("Traces + logs")
    expect(
      describeServiceCoverage({
        ...base,
        traces: false,
        logs: false,
        has_metrics: true,
      }).label,
    ).toBe("Other metrics")
    expect(
      describeServiceCoverage({ ...base, traces: false, logs: false }).label,
    ).toBe("No activity source")
  })

  it("labels stale and no_data states", () => {
    expect(
      describeServiceCoverage(
        serviceCoverage({ status: "stale", traces: false, logs: false }),
      ),
    ).toEqual({ label: "Stale", detail: "No telemetry in range", tone: "warning" })
    expect(
      describeServiceCoverage(
        serviceCoverage({ status: "no_data", traces: false, logs: false }),
      ),
    ).toEqual({ label: "No data", detail: "No telemetry in range", tone: "muted" })
  })
})

describe("describeActivityCoverage", () => {
  it("labels HTTP, RPC, and messaging metric activities distinctly", () => {
    expect(describeActivityCoverage(activity(), serviceCoverage())).toEqual({
      label: "Request metrics",
      detail: "",
      tone: "ok",
    })
    expect(
      describeActivityCoverage(
        activity({ kind: "rpc_server", label: "RPC/gRPC server" }),
        serviceCoverage(),
      ).label,
    ).toBe("RPC metrics")
    expect(
      describeActivityCoverage(
        activity({
          kind: "messaging_consumer",
          label: "Messaging consumer",
          unit: "messages",
          rate_label: "Message rate",
          latency_label: "Processing latency",
          provenance: provenance({
            protocols: ["messaging"],
            metrics: ["messaging.process.duration"],
            rate_source: "messaging.process.duration",
            error_source: "error.type",
            latency_source: "messaging.process.duration",
          }),
        }),
        serviceCoverage(),
      ).label,
    ).toBe("Messaging metrics")
  })

  it("labels trace-based server and consumer activity and surfaces warnings", () => {
    const sampled = {
      source: "spans" as const,
      protocols: ["http"],
      metrics: [],
      sampling: "sampled" as const,
      approximate: true,
      latency_unit: "s",
      source_latency_units: ["ms"],
      rate_source: "server_spans",
      error_source: "http.response.status_code/span.status_code",
      latency_source: "server_spans",
    }
    expect(
      describeActivityCoverage(
        activity({
          provenance: sampled,
          coverage: activityCoverage({ source: "spans" }),
        }),
        serviceCoverage(),
      ),
    ).toMatchObject({
      label: "Server traces",
      detail: "approximate · not extrapolated",
      tone: "warning",
    })
    expect(
      describeActivityCoverage(
        activity({
          kind: "messaging_consumer",
          unit: "messages",
          provenance: { ...sampled, protocols: ["messaging"], rate_source: "consumer_spans" },
          coverage: activityCoverage({ source: "spans" }),
        }),
        serviceCoverage(),
      ),
    ).toMatchObject({
      label: "Consumer traces",
      detail: "approximate · not extrapolated",
      tone: "warning",
    })
  })

  it("surfaces partial operation and error status coverage warnings", () => {
    const result = describeActivityCoverage(
      activity({
        coverage: activityCoverage({
          operation_attrs: "partial",
          error_status: "partial",
        }),
      }),
      serviceCoverage({ logs: false }),
    )
    expect(result.detail).toContain("operation attrs partial")
    expect(result.detail).toContain("error status partial")
    expect(result.detail).toContain("no logs")
    expect(result.tone).toBe("warning")
  })
})

describe("coverage tooltips", () => {
  it("keeps activity source, metric name, provenance, and signal availability", () => {
    expect(activityCoverageTooltip(activity(), serviceCoverage())).toBe(
      "Request metrics · complete · Source: HTTP server metrics (http.server.request.duration) · Traces: Available · Logs: Available",
    )
    expect(
      activityCoverageTooltip(
        activity({
          coverage: activityCoverage({ error_status: "partial" }),
        }),
        serviceCoverage({ traces: false, logs: false, has_metrics: true }),
      ),
    ).toBe(
      "Request metrics · error status partial · no traces/logs · Source: HTTP server metrics (http.server.request.duration) · Traces: Missing · Logs: Missing",
    )
    expect(
      activityCoverageTooltip(
        activity({
          provenance: provenance({
            source: "spans",
            protocols: ["http"],
            metrics: [],
            sampling: "sampled",
            approximate: true,
            source_latency_units: ["ms"],
            rate_source: "server_spans",
            latency_source: "server_spans",
          }),
          coverage: activityCoverage({ source: "spans" }),
        }),
        serviceCoverage({ logs: false }),
      ),
    ).toContain(
      "Server traces · approximate · not extrapolated · no logs · Source: Server traces (observed; approximate, counts are not extrapolated)",
    )
  })

  it("keeps no-activity status and present telemetry in service tooltips", () => {
    expect(
      serviceCoverageTooltip(
        serviceCoverage({
          status: "missing_activity_source",
          traces: true,
          logs: false,
          has_metrics: false,
        }),
      ),
    ).toBe(
      "Traces only · No supported activity metric or span · Traces: Available · Logs: Missing",
    )
    expect(
      serviceCoverageTooltip(
        serviceCoverage({ status: "no_data", traces: false, logs: false }),
      ),
    ).toBe(
      "No data · No telemetry in range · Traces: Missing · Logs: Missing",
    )
  })
})

describe("activity RED summaries", () => {
  it("formats error rate with failed unit counts and separated client errors", () => {
    expect(summarizeError(activity())).toEqual({
      value: "20.00%",
      detail: "2 failed requests",
      secondary: "1 client error excluded",
    })
    expect(
      summarizeError(
        activity({
          unit: "messages",
          summary: summary({ client_error_count: null, client_error_rate: null }),
        }),
      ),
    ).toEqual({
      value: "20.00%",
      detail: "2 failed messages",
      secondary: undefined,
    })
    expect(
      summarizeError(
        activity({
          unit: "operations",
          summary: summary({ count: 1, error_count: 1, error_rate: 1 }),
        }),
      ).detail,
    ).toBe("1 failed operation")
  })

  it("hides error values when status coverage is incomplete or unavailable", () => {
    expect(
      summarizeError(
        activity({ coverage: activityCoverage({ error_status: "partial" }) }),
      ),
    ).toEqual({
      value: "—",
      detail: "Error status incomplete",
    })
    expect(
      summarizeError(
        activity({ coverage: activityCoverage({ error_status: "missing" }) }),
      ),
    ).toEqual({
      value: "—",
      detail: "Error status unavailable",
    })
    expect(
      summarizeError(
        activity({
          unit: "messages",
          summary: summary({ count: 0, error_count: null, error_rate: null }),
        }),
      ),
    ).toEqual({
      value: "—",
      detail: "No messages in range",
    })
  })

  it("formats rates and counts with the activity unit and trace fallback marker", () => {
    expect(summarizeActivityRate(activity())).toEqual({
      value: "0.5 requests/s",
      detail: "10 requests",
    })
    expect(
      summarizeActivityRate(
        activity({
          unit: "messages",
          summary: summary({ count: 1, rate: 0.02 }),
        }),
      ),
    ).toEqual({
      value: "0.02 messages/s",
      detail: "1 message",
    })
    const sampled = provenance({
      source: "spans",
      protocols: ["http"],
      metrics: [],
      sampling: "sampled",
      approximate: true,
      source_latency_units: ["ms"],
    })
    expect(
      summarizeActivityRate(
        activity({
          provenance: sampled,
          coverage: activityCoverage({ source: "spans" }),
          summary: summary({ count: 3, rate: 0.05 }),
        }),
      ),
    ).toEqual({
      value: "0.05 requests/s",
      detail: "3 requests (from traces)",
    })
  })

  it("describes source, rules, and partial coverage in signal tooltips", () => {
    const errorInfo = signalInfo(
      activity({ coverage: activityCoverage({ error_status: "partial" }) }),
      "error",
    )
    expect(errorInfo.title).toBe("Error rate")
    expect(errorInfo.definition).toContain("HTTP 4xx responses are excluded")
    expect(errorInfo.details.join(" ")).toContain("HTTP server metrics")
    expect(errorInfo.details.join(" ")).toContain("Error status is partial")
    expect(errorInfo.details.join(" ")).toContain(
      "Application error logs and exceptions are not included",
    )

    const spanInfo = signalInfo(
      activity({
        kind: "messaging_consumer",
        provenance: provenance({
          source: "spans",
          protocols: ["messaging"],
          metrics: [],
          sampling: "sampled",
          approximate: true,
          source_latency_units: ["ms"],
        }),
        coverage: activityCoverage({ source: "spans" }),
      }),
      "rate",
    )
    expect(spanInfo.details.join(" ")).toContain(
      "Consumer traces (observed; approximate",
    )
  })
})

describe("operationExploreFilters", () => {
  it("builds HTTP, RPC, messaging, and span-name filters", () => {
    expect(operationExploreFilters("http_server", operation())).toEqual([
      { field: "attr.http.request.method", op: "=", value: "GET" },
      { field: "attr.http.route", op: "=", value: "/orders" },
    ])
    expect(
      operationExploreFilters(
        "rpc_server",
        operation({
          operation: "orders.OrderService/GetOrder",
          http_method: null,
          http_route: null,
          rpc_service: "orders.OrderService",
          rpc_method: "GetOrder",
        }),
      ),
    ).toEqual([
      { field: "attr.rpc.service", op: "=", value: "orders.OrderService" },
      { field: "attr.rpc.method", op: "=", value: "GetOrder" },
    ])
    expect(
      operationExploreFilters(
        "messaging_consumer",
        operation({
          operation: "kafka/orders/orders-sub/orders-cg",
          http_method: null,
          http_route: null,
          messaging_system: "kafka",
          messaging_destination: "orders",
          messaging_subscription: "orders-sub",
          messaging_consumer_group: "orders-cg",
          messaging_operation_type: "process",
        }),
      ),
    ).toEqual([
      { field: "attr.messaging.system.name", op: "=", value: "kafka" },
      { field: "attr.messaging.destination.name", op: "=", value: "orders" },
      {
        field: "attr.messaging.destination.subscription.name",
        op: "=",
        value: "orders-sub",
      },
      {
        field: "attr.messaging.consumer.group.name",
        op: "=",
        value: "orders-cg",
      },
    ])
    expect(
      operationExploreFilters(
        "generic",
        operation({
          operation: "background-job",
          http_method: null,
          http_route: null,
          span_name: "background-job",
        }),
      ),
    ).toEqual([{ field: "name", op: "=", value: "background-job" }])
  })

  it("falls back to span name for status-only HTTP/RPC spans", () => {
    expect(
      operationExploreFilters(
        "http_server",
        operation({
          operation: "status-only-http-error",
          http_method: null,
          http_route: null,
          span_name: "status-only-http-error",
        }),
      ),
    ).toEqual([{ field: "name", op: "=", value: "status-only-http-error" }])
    expect(
      operationExploreFilters(
        "rpc_server",
        operation({
          operation: "status-only-rpc-error",
          http_method: null,
          http_route: null,
          rpc_service: null,
          rpc_method: null,
          span_name: "status-only-rpc-error",
        }),
      ),
    ).toEqual([{ field: "name", op: "=", value: "status-only-rpc-error" }])
  })

  it("returns null when operation identity is incomplete", () => {
    expect(operationExploreFilters("http_server", operation({ http_route: null }))).toBeNull()
    expect(
      operationExploreFilters(
        "rpc_server",
        operation({
          rpc_service: "orders.OrderService",
          rpc_method: null,
          http_method: null,
          http_route: null,
        }),
      ),
    ).toBeNull()
    expect(
      operationExploreFilters(
        "messaging_consumer",
        operation({
          messaging_system: "kafka",
          messaging_destination: null,
        }),
      ),
    ).toBeNull()
  })
})

describe("operationTraceFilters", () => {
  it("adds the server span kind for HTTP, RPC, and generic operations", () => {
    expect(operationTraceFilters("http_server", operation())).toEqual([
      { field: "span.kind", op: "=", value: "server" },
      { field: "attr.http.request.method", op: "=", value: "GET" },
      { field: "attr.http.route", op: "=", value: "/orders" },
    ])
    expect(
      operationTraceFilters(
        "rpc_server",
        operation({
          rpc_service: "orders.OrderService",
          rpc_method: "GetOrder",
          http_method: null,
          http_route: null,
        }),
      ),
    ).toEqual([
      { field: "span.kind", op: "=", value: "server" },
      { field: "attr.rpc.service", op: "=", value: "orders.OrderService" },
      { field: "attr.rpc.method", op: "=", value: "GetOrder" },
    ])
  })

  it("scopes process drilldowns to consumer spans so client send/settle/receive spans sharing a destination are excluded", () => {
    const messaging = operation({
      http_method: null,
      http_route: null,
      messaging_system: "kafka",
      messaging_destination: "orders",
      messaging_subscription: null,
      messaging_consumer_group: null,
      messaging_operation_type: "process",
    })
    expect(operationTraceFilters("messaging_consumer", messaging)).toEqual([
      { field: "attr.messaging.system.name", op: "=", value: "kafka" },
      { field: "attr.messaging.destination.name", op: "=", value: "orders" },
      { field: "span.kind", op: "!=", value: "producer" },
      processPredicate(["attr.messaging.operation.type"]),
    ])
    expect(
      operationTraceFilters("messaging_consumer", {
        ...messaging,
        messaging_operation_type: "receive",
      }),
    ).toEqual([
      { field: "attr.messaging.system.name", op: "=", value: "kafka" },
      { field: "attr.messaging.destination.name", op: "=", value: "orders" },
      { field: "span.kind", op: "!=", value: "producer" },
      { field: "attr.messaging.operation.type", op: "=", value: "receive" },
    ])
  })

  it("matches process consumer spans while excluding receive/settle and client-send spans sharing a destination", () => {
    const messaging = operation({
      http_method: null,
      http_route: null,
      messaging_system: "kafka",
      messaging_destination: "orders",
      messaging_subscription: null,
      messaging_consumer_group: null,
      messaging_operation_type: "process",
    })
    const filters = operationTraceFilters("messaging_consumer", messaging)!
    const baseSpan = {
      "attr.messaging.system.name": "kafka",
      "attr.messaging.destination.name": "orders",
    }
    expect(
      matchesAllFilters({ ...baseSpan, "span.kind": "consumer" }, filters),
    ).toBe(true)
    expect(
      matchesAllFilters(
        {
          ...baseSpan,
          "span.kind": "consumer",
          "attr.messaging.operation.type": "receive",
        },
        filters,
      ),
    ).toBe(false)
    expect(
      matchesAllFilters(
        {
          ...baseSpan,
          "span.kind": "consumer",
          "attr.messaging.operation.type": "settle",
        },
        filters,
      ),
    ).toBe(false)
    expect(
      matchesAllFilters(
        {
          ...baseSpan,
          "span.kind": "client",
          "attr.messaging.operation.type": "send",
        },
        filters,
      ),
    ).toBe(false)
    expect(
      matchesAllFilters(
        {
          ...baseSpan,
          "span.kind": "client",
          "attr.messaging.operation.type": "process",
        },
        filters,
      ),
    ).toBe(true)
    expect(
      matchesAllFilters(
        {
          ...baseSpan,
          "span.kind": "producer",
          "attr.messaging.operation.type": "process",
        },
        filters,
      ),
    ).toBe(false)
  })

  it("uses available legacy messaging attribute aliases and skips missing columns", () => {
    const legacyFields = [
      "attr.messaging.system",
      "attr.messaging.destination",
      "attr.messaging.operation",
    ]
    const messaging = operation({
      http_method: null,
      http_route: null,
      messaging_system: "kafka",
      messaging_destination: "orders",
      messaging_subscription: "orders-sub",
      messaging_consumer_group: "orders-cg",
      messaging_operation_type: "process",
    })
    expect(
      operationExploreFilters("messaging_consumer", messaging, legacyFields),
    ).toEqual([
      { field: "attr.messaging.system", op: "=", value: "kafka" },
      { field: "attr.messaging.destination", op: "=", value: "orders" },
    ])
    expect(
      operationTraceFilters("messaging_consumer", messaging, legacyFields),
    ).toEqual([
      { field: "attr.messaging.system", op: "=", value: "kafka" },
      { field: "attr.messaging.destination", op: "=", value: "orders" },
      { field: "span.kind", op: "!=", value: "producer" },
      processPredicate(["attr.messaging.operation"]),
    ])
    expect(
      operationTraceFilters(
        "messaging_consumer",
        { ...messaging, messaging_operation_type: "receive" },
        legacyFields,
      ),
    ).toEqual([
      { field: "attr.messaging.system", op: "=", value: "kafka" },
      { field: "attr.messaging.destination", op: "=", value: "orders" },
      { field: "span.kind", op: "!=", value: "producer" },
      { field: "attr.messaging.operation", op: "=", value: "receive" },
    ])
    expect(
      operationExploreFilters("messaging_consumer", messaging, [
        "attr.messaging.system",
      ]),
    ).toBeNull()
    expect(
      operationTraceFilters(
        "messaging_consumer",
        { ...messaging, messaging_operation_type: "receive" },
        ["attr.messaging.system", "attr.messaging.destination"],
      ),
    ).toBeNull()
  })

  it("combines new and legacy aliases when both column families exist", () => {
    const allFields = [
      "attr.messaging.system.name",
      "attr.messaging.system",
      "attr.messaging.destination.name",
      "attr.messaging.destination.template",
      "attr.messaging.destination",
      "attr.messaging.destination.subscription.name",
      "attr.messaging.consumer.group.name",
      "attr.messaging.kafka.consumer.group",
      "attr.messaging.operation.type",
      "attr.messaging.operation",
    ]
    const messaging = operation({
      http_method: null,
      http_route: null,
      messaging_system: "kafka",
      messaging_destination: "orders",
      messaging_subscription: "orders-sub",
      messaging_consumer_group: "orders-cg",
      messaging_operation_type: "process",
    })
    expect(
      operationExploreFilters("messaging_consumer", messaging, allFields),
    ).toEqual([
      {
        or: [
          { field: "attr.messaging.system.name", op: "=", value: "kafka" },
          { field: "attr.messaging.system", op: "=", value: "kafka" },
        ],
      },
      {
        or: [
          { field: "attr.messaging.destination.name", op: "=", value: "orders" },
          {
            field: "attr.messaging.destination.template",
            op: "=",
            value: "orders",
          },
          { field: "attr.messaging.destination", op: "=", value: "orders" },
        ],
      },
      {
        field: "attr.messaging.destination.subscription.name",
        op: "=",
        value: "orders-sub",
      },
      {
        or: [
          {
            field: "attr.messaging.consumer.group.name",
            op: "=",
            value: "orders-cg",
          },
          {
            field: "attr.messaging.kafka.consumer.group",
            op: "=",
            value: "orders-cg",
          },
        ],
      },
    ])
    expect(
      operationTraceFilters("messaging_consumer", messaging, allFields),
    ).toEqual([
      {
        or: [
          { field: "attr.messaging.system.name", op: "=", value: "kafka" },
          { field: "attr.messaging.system", op: "=", value: "kafka" },
        ],
      },
      {
        or: [
          { field: "attr.messaging.destination.name", op: "=", value: "orders" },
          {
            field: "attr.messaging.destination.template",
            op: "=",
            value: "orders",
          },
          { field: "attr.messaging.destination", op: "=", value: "orders" },
        ],
      },
      {
        field: "attr.messaging.destination.subscription.name",
        op: "=",
        value: "orders-sub",
      },
      {
        or: [
          {
            field: "attr.messaging.consumer.group.name",
            op: "=",
            value: "orders-cg",
          },
          {
            field: "attr.messaging.kafka.consumer.group",
            op: "=",
            value: "orders-cg",
          },
        ],
      },
      { field: "span.kind", op: "!=", value: "producer" },
      processPredicate([
        "attr.messaging.operation.type",
        "attr.messaging.operation",
      ]),
    ])
    expect(
      operationTraceFilters(
        "messaging_consumer",
        { ...messaging, messaging_operation_type: "receive" },
        allFields,
      ),
    ).toEqual([
      {
        or: [
          { field: "attr.messaging.system.name", op: "=", value: "kafka" },
          { field: "attr.messaging.system", op: "=", value: "kafka" },
        ],
      },
      {
        or: [
          { field: "attr.messaging.destination.name", op: "=", value: "orders" },
          {
            field: "attr.messaging.destination.template",
            op: "=",
            value: "orders",
          },
          { field: "attr.messaging.destination", op: "=", value: "orders" },
        ],
      },
      {
        field: "attr.messaging.destination.subscription.name",
        op: "=",
        value: "orders-sub",
      },
      {
        or: [
          {
            field: "attr.messaging.consumer.group.name",
            op: "=",
            value: "orders-cg",
          },
          {
            field: "attr.messaging.kafka.consumer.group",
            op: "=",
            value: "orders-cg",
          },
        ],
      },
      { field: "span.kind", op: "!=", value: "producer" },
      {
        or: [
          {
            field: "attr.messaging.operation.type",
            op: "=",
            value: "receive",
          },
          { field: "attr.messaging.operation", op: "=", value: "receive" },
        ],
      },
    ])
  })
})

describe("operationLogFilters", () => {
  it("only exposes protocol-attribute log filters for HTTP and RPC", () => {
    expect(operationLogFilters("http_server", operation())).toEqual([
      { field: "attr.http.request.method", op: "=", value: "GET" },
      { field: "attr.http.route", op: "=", value: "/orders" },
    ])
    expect(
      operationLogFilters(
        "rpc_server",
        operation({
          rpc_service: "orders.OrderService",
          rpc_method: "GetOrder",
          http_method: null,
          http_route: null,
        }),
      ),
    ).toEqual([
      { field: "attr.rpc.service", op: "=", value: "orders.OrderService" },
      { field: "attr.rpc.method", op: "=", value: "GetOrder" },
    ])
    expect(
      operationLogFilters(
        "http_server",
        operation({
          operation: "status-only",
          http_method: null,
          http_route: null,
          span_name: "status-only",
        }),
      ),
    ).toBeNull()
    expect(
      operationLogFilters(
        "messaging_consumer",
        operation({
          messaging_destination: "orders",
          http_method: null,
          http_route: null,
        }),
      ),
    ).toBeNull()
    expect(
      operationLogFilters(
        "generic",
        operation({
          operation: "background-job",
          span_name: "background-job",
          http_method: null,
          http_route: null,
        }),
      ),
    ).toBeNull()
  })
})

describe("buildServiceHref", () => {
  it("adds the selected activity kind and live flag to detail links", () => {
    expect(buildServiceHref("edge", "now-1h", "now")).toBe(
      "/services/edge?from=now-1h&to=now",
    )
    expect(
      buildServiceHref("mixed", "now-1h", "now", true, "messaging_consumer"),
    ).toBe(
      "/services/mixed?from=now-1h&to=now&live=true&activity=messaging_consumer",
    )
    expect(
      buildServiceHref("mixed", "now-1h", "now", false, "messaging_consumer"),
    ).toBe(
      "/services/mixed?from=now-1h&to=now&live=false&activity=messaging_consumer",
    )
  })
})

function serviceEntry(
  name: string,
  overrides: Partial<ServiceSummaryEntry> = {},
): ServiceSummaryEntry {
  return {
    name,
    activities: [activity()],
    coverage: serviceCoverage(),
    last_telemetry_at: 1000,
    type: "generic",
    type_label: "Service",
    type_source: "unknown",
    type_confidence: "low",
    ...overrides,
  }
}

function sortedRowNames(
  services: ServiceSummaryEntry[],
  sort = DEFAULT_SERVICE_ACTIVITY_SORT,
): string[] {
  return sortServiceActivityRows(buildServiceActivityRows(services), sort).map(
    (row) => `${row.service.name}:${row.activity?.kind ?? "none"}`,
  )
}

describe("service activity default sorting", () => {
  it("orders active rows by observed count, then recency, with no-activity rows last", () => {
    const services = [
      serviceEntry("new-inactive", {
        activities: [],
        last_telemetry_at: 100_000,
      }),
      serviceEntry("small-new", {
        activities: [activity({ summary: summary({ count: 5 }) })],
        last_telemetry_at: 9000,
      }),
      serviceEntry("big-old", {
        activities: [activity({ summary: summary({ count: 50 }) })],
        last_telemetry_at: 1000,
      }),
      serviceEntry("mid-old", {
        activities: [activity({ summary: summary({ count: 10 }) })],
        last_telemetry_at: 2000,
      }),
      serviceEntry("mid-new", {
        activities: [activity({ summary: summary({ count: 10 }) })],
        last_telemetry_at: 5000,
      }),
      serviceEntry("zero-count", {
        activities: [activity({ summary: summary({ count: 0 }) })],
        last_telemetry_at: 9999,
      }),
      serviceEntry("stale", {
        activities: [],
        last_telemetry_at: 500,
      }),
      serviceEntry("no-data", {
        activities: [],
        last_telemetry_at: null,
      }),
    ]

    expect(sortedRowNames(services)).toEqual([
      "big-old:http_server",
      "mid-new:http_server",
      "mid-old:http_server",
      "small-new:http_server",
      "new-inactive:none",
      "zero-count:http_server",
      "stale:none",
      "no-data:none",
    ])
  })

  it("breaks ties deterministically by service name and activity kind", () => {
    const services = [
      serviceEntry("zeta", {
        activities: [activity({ summary: summary({ count: 20 }) })],
        last_telemetry_at: 3000,
      }),
      serviceEntry("dup", {
        activities: [
          activity({
            kind: "messaging_consumer",
            summary: summary({ count: 20 }),
          }),
          activity({ summary: summary({ count: 20 }) }),
        ],
        last_telemetry_at: 3000,
      }),
      serviceEntry("alpha", {
        activities: [activity({ summary: summary({ count: 20 }) })],
        last_telemetry_at: 3000,
      }),
    ]

    const expected = [
      "alpha:http_server",
      "dup:http_server",
      "dup:messaging_consumer",
      "zeta:http_server",
    ]
    expect(sortedRowNames(services)).toEqual(expected)
    expect(sortedRowNames([...services].reverse())).toEqual(expected)
  })

  it("keeps nulls last for explicit column sorts", () => {
    const services = [
      serviceEntry("older", {
        last_telemetry_at: 1000,
        activities: [
          activity({ summary: summary({ count: 10, rate: 1 }) }),
        ],
      }),
      serviceEntry("missing", {
        last_telemetry_at: null,
        activities: [],
      }),
      serviceEntry("newer", {
        last_telemetry_at: 2000,
        activities: [
          activity({ summary: summary({ count: 20, rate: 2 }) }),
        ],
      }),
    ]

    expect(
      sortedRowNames(services, { key: "last_telemetry_at", direction: "asc" }),
    ).toEqual(["older:http_server", "newer:http_server", "missing:none"])
    expect(
      sortedRowNames(services, { key: "last_telemetry_at", direction: "desc" }),
    ).toEqual(["newer:http_server", "older:http_server", "missing:none"])
    expect(
      sortedRowNames(services, { key: "rate", direction: "desc" }),
    ).toEqual([
      "newer:http_server",
      "older:http_server",
      "missing:none",
    ])
  })
})
