import { describe, expect, it } from "vitest"

import {
  describeServiceCoverage,
  operationExploreFilters,
  operationTraceFilters,
  signalInfo,
  summarizeError,
  summarizeRequestRate,
} from "./service-overview"
import type {
  ServiceOverviewCoverage,
  ServiceOverviewOperation,
  ServiceOverviewSummary,
  ServiceProvenance,
  ServiceRedDefinitions,
} from "@/types"

function coverage(overrides: Partial<ServiceOverviewCoverage> = {}): ServiceOverviewCoverage {
  return {
    status: "ok",
    source: "metrics",
    traces: true,
    logs: true,
    has_metrics: true,
    operation_attrs: "complete",
    error_status: "complete",
    last_activity_at: 1000,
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
    request_source: "http.server.request.duration",
    error_source: "http.response.status_code",
    latency_source: "http.server.request.duration",
    ...overrides,
  }
}

const definitions: ServiceRedDefinitions = {
  request: {
    name: "Request rate",
    definition: "One count per inbound server request or operation.",
    source_priority: ["protocol_server_metrics", "server_spans"],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed server requests. HTTP 5xx responses and non-OK RPC statuses count as errors; HTTP 4xx responses are excluded.",
    rules: [],
    span_fallback_rule:
      "HTTP/RPC server spans use their protocol status attribute when present; otherwise span.status_code = ERROR counts as a failed request.",
    client_errors_excluded: true,
    application_errors_included: false,
  },
  latency: {
    name: "Request latency",
    definition: "Server-side request latency from the same source as request rate.",
    unit: "s",
    quantiles: ["p50", "p90", "p99"],
    source_priority: ["protocol_server_metrics", "server_spans"],
  },
}

function summary(overrides: Partial<ServiceOverviewSummary> = {}): ServiceOverviewSummary {
  return {
    requests: 10,
    request_rate: 0.5,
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

function operation(overrides: Partial<ServiceOverviewOperation> = {}): ServiceOverviewOperation {
  return {
    protocol: "http",
    operation: "GET /orders",
    http_method: "GET",
    http_route: "/orders",
    rpc_service: null,
    rpc_method: null,
    span_name: null,
    requests: 10,
    request_rate: 0.5,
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

describe("describeServiceCoverage", () => {
  it("labels request metrics and sampled server spans distinctly", () => {
    expect(describeServiceCoverage(coverage())).toMatchObject({
      label: "Request metrics",
      tone: "ok",
    })
    expect(
      describeServiceCoverage(
        coverage({ source: "spans" }),
        provenance({
          source: "spans",
          metrics: [],
          sampling: "sampled",
          approximate: true,
          source_latency_units: ["ms"],
        }),
      ),
    ).toMatchObject({
      label: "Server spans (sampled)",
      detail: "sampled · approximate",
      tone: "warning",
    })
  })

  it("surfaces partial operation and error status coverage warnings", () => {
    const result = describeServiceCoverage(
      coverage({ operation_attrs: "partial", error_status: "partial" }),
    )
    expect(result.detail).toContain("operation attrs partial")
    expect(result.detail).toContain("error status partial")
    expect(result.tone).toBe("warning")
  })

  it("uses exclusive labels when only traces or logs are present", () => {
    expect(
      describeServiceCoverage(
        coverage({
          status: "missing_server_metric",
          source: null,
          traces: true,
          logs: false,
          has_metrics: false,
          operation_attrs: null,
          error_status: null,
        }),
      ),
    ).toEqual({
      label: "Traces only",
      detail: "No request metric or server span",
      tone: "warning",
    })
    expect(
      describeServiceCoverage(
        coverage({
          status: "missing_server_metric",
          source: null,
          traces: false,
          logs: true,
          has_metrics: false,
          operation_attrs: null,
          error_status: null,
        }),
      ).label,
    ).toBe("Logs only")
  })

  it("does not mislabel mixed telemetry as traces/logs only", () => {
    const base = coverage({
      status: "missing_server_metric",
      source: null,
      has_metrics: false,
      operation_attrs: null,
      error_status: null,
    })
    expect(describeServiceCoverage({ ...base, traces: true, logs: false, has_metrics: true }).label).toBe(
      "Traces + metrics",
    )
    expect(describeServiceCoverage({ ...base, traces: false, logs: true, has_metrics: true }).label).toBe(
      "Logs + metrics",
    )
    expect(
      describeServiceCoverage({ ...base, traces: true, logs: true, has_metrics: true }).label,
    ).toBe("Traces + logs + metrics")
    expect(describeServiceCoverage({ ...base, traces: true, logs: true }).label).toBe(
      "Traces + logs",
    )
  })

  it("labels non-trace/log metrics as Other metrics", () => {
    expect(
      describeServiceCoverage(
        coverage({
          status: "missing_server_metric",
          source: null,
          traces: false,
          logs: false,
          has_metrics: true,
          operation_attrs: null,
          error_status: null,
        }),
      ).label,
    ).toBe("Other metrics")
  })
})

describe("RED summaries", () => {
  it("formats error rate with failed request count and separated client errors", () => {
    expect(summarizeError(summary(), coverage())).toEqual({
      value: "20.00%",
      detail: "2 failed requests",
      secondary: "1 client error excluded",
    })
    expect(
      summarizeError(summary({ client_error_count: null, client_error_rate: null }), coverage()),
    ).toEqual({
      value: "20.00%",
      detail: "2 failed requests",
      secondary: undefined,
    })
  })

  it("hides error values when status coverage is incomplete or unavailable", () => {
    expect(summarizeError(summary(), coverage({ error_status: "partial" }))).toEqual({
      value: "—",
      detail: "Error status coverage incomplete",
    })
    expect(summarizeError(summary(), coverage({ error_status: "missing" }))).toEqual({
      value: "—",
      detail: "Error status unavailable",
    })
    expect(
      summarizeError(
        summary({ requests: 0, error_count: null, error_rate: null }),
        coverage(),
      ),
    ).toEqual({
      value: "—",
      detail: "No requests in range",
    })
  })

  it("marks sampled request counts and caches sampled source details", () => {
    const sampled = provenance({
      source: "spans",
      protocols: ["http"],
      metrics: [],
      sampling: "sampled",
      approximate: true,
      source_latency_units: ["ms"],
    })
    expect(
      summarizeRequestRate(
        summary({ requests: 3, request_rate: 0.05 }),
        coverage({ source: "spans" }),
        sampled,
      ),
    ).toEqual({
      value: "0.05 req/s",
      detail: "3 requests (sampled)",
    })
  })

  it("describes source, rules, and partial coverage in signal tooltips", () => {
    const errorInfo = signalInfo(
      {
        definitions,
        provenance: provenance(),
        coverage: coverage({ error_status: "partial" }),
      },
      "error",
    )
    expect(errorInfo.title).toBe("Error rate")
    expect(errorInfo.definition).toContain("HTTP 4xx responses are excluded")
    expect(errorInfo.details.join(" ")).toContain("HTTP server metrics")
    expect(errorInfo.details.join(" ")).toContain("Error status coverage is partial")
    expect(errorInfo.details.join(" ")).toContain("Application error logs and exceptions are not included")

    const spanInfo = signalInfo(
      {
        definitions,
        provenance: provenance({
          source: "spans",
          protocols: ["http"],
          metrics: [],
          sampling: "sampled",
          approximate: true,
          source_latency_units: ["ms"],
        }),
        coverage: coverage({ source: "spans" }),
      },
      "request",
    )
    expect(spanInfo.details.join(" ")).toContain("Server spans (sampled, approximate")
  })
})

describe("operationExploreFilters", () => {
  it("builds HTTP, RPC, and span-name filters", () => {
    expect(operationExploreFilters(operation())).toEqual([
      { field: "attr.http.request.method", op: "=", value: "GET" },
      { field: "attr.http.route", op: "=", value: "/orders" },
    ])
    expect(
      operationExploreFilters(
        operation({
          protocol: "rpc",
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
        operation({
          protocol: "span",
          operation: "background-job",
          http_method: null,
          http_route: null,
          span_name: "background-job",
        }),
      ),
    ).toEqual([{ field: "name", op: "=", value: "background-job" }])
  })

  it("returns null when operation identity is incomplete", () => {
    expect(
      operationExploreFilters(operation({ http_route: null })),
    ).toBeNull()
    expect(
      operationExploreFilters(
        operation({
          protocol: "rpc",
          rpc_service: "orders.OrderService",
          rpc_method: null,
          http_method: null,
          http_route: null,
        }),
      ),
    ).toBeNull()
  })

  it("adds the server span kind to operation trace filters", () => {
    expect(operationTraceFilters(operation())).toEqual([
      { field: "span.kind", op: "=", value: "server" },
      { field: "attr.http.request.method", op: "=", value: "GET" },
      { field: "attr.http.route", op: "=", value: "/orders" },
    ])
    expect(
      operationTraceFilters(
        operation({
          protocol: "rpc",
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
})
