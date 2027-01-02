import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { http, HttpResponse } from "msw"
import { setupServer } from "msw/node"
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest"
import * as React from "react"

import { urlSafeDecode } from "@/lib/url-codec"
import {
  advanceTimers,
  flushPromises,
  flushUntil,
  settleQuery,
} from "@/test/timers"
import type {
  QueryBuilderState,
  ServiceActivityDetail,
  ServiceDependency,
  ServiceOverview,
  ServiceOverviewOperation,
  ServiceOverviewSummary,
  ServiceObservedDependencies,
  QueryFilter,
  ServiceProvenance,
  ServiceRedDefinitions,
} from "@/types"

const FIXED_FROM = "2024-01-01T00:00:00.000Z"
const FIXED_TO = "2024-01-01T01:00:00.000Z"
const WINDOW_START = Date.parse(FIXED_FROM)
const WINDOW_END = Date.parse(FIXED_TO)

const httpDefinitions: ServiceRedDefinitions = {
  rate: {
    name: "Request rate",
    unit: "requests",
    definition:
      "One count per inbound HTTP server request. Client requests and other activity kinds are excluded; activity kinds are never summed.",
    source_priority: ["http.server.request.duration", "server_spans"],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed server requests. HTTP 5xx responses count as errors; HTTP 4xx responses are client errors and are excluded from Error rate. Application errors from logs or exceptions are not included.",
    rules: [],
    client_errors_classified: true,
    application_errors_included: false,
  },
  latency: {
    name: "Request latency",
    definition:
      "Server-side HTTP request latency from the same source as Request rate. Client latency is excluded.",
    unit: "s",
    quantiles: ["p50", "p90", "p99"],
    source_priority: ["http.server.request.duration", "server_spans"],
  },
}

const rpcDefinitions: ServiceRedDefinitions = {
  rate: {
    name: "Request rate",
    unit: "requests",
    definition:
      "One count per inbound RPC/gRPC server call. Client calls and other activity kinds are excluded; activity kinds are never summed.",
    source_priority: ["rpc.server.call.duration", "server_spans"],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed server requests. Any non-OK RPC/gRPC status counts as an error. HTTP 4xx client-error classification does not apply. Application errors from logs or exceptions are not included.",
    rules: [],
    client_errors_classified: false,
    application_errors_included: false,
  },
  latency: {
    name: "Request latency",
    definition:
      "Server-side RPC/gRPC request latency from the same source as Request rate.",
    unit: "s",
    quantiles: ["p50", "p90", "p99"],
    source_priority: ["rpc.server.call.duration", "server_spans"],
  },
}

const messagingDefinitions: ServiceRedDefinitions = {
  rate: {
    name: "Message rate",
    unit: "messages",
    definition:
      "One count per consumed/processed message operation. Producer/sent messages are excluded; activity kinds are never summed.",
    source_priority: ["messaging.process.duration", "consumer_spans"],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed consumer processing operations: error.type is set on the messaging metric or a consumer span has error.type or span.status_code = ERROR. Producer/sent messages are excluded.",
    rules: [],
    client_errors_classified: false,
    application_errors_included: false,
  },
  latency: {
    name: "Processing latency",
    definition:
      "Consumer-side message processing latency from the same source as Message rate.",
    unit: "s",
    quantiles: ["p50", "p90", "p99"],
    source_priority: ["messaging.process.duration", "consumer_spans"],
  },
}

const genericDefinitions: ServiceRedDefinitions = {
  rate: {
    name: "Operation rate",
    unit: "operations",
    definition:
      "One count per server span operation without HTTP, RPC, or messaging activity classification. Activity kinds are never summed.",
    source_priority: ["server_spans"],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed server spans: span.status_code = ERROR. Application errors from logs or exceptions are not included.",
    rules: [],
    client_errors_classified: false,
    application_errors_included: false,
  },
  latency: {
    name: "Operation latency",
    definition: "Server span duration from the same source as Operation rate.",
    unit: "s",
    quantiles: ["p50", "p90", "p99"],
    source_priority: ["server_spans"],
  },
}

const httpProvenance: ServiceProvenance = {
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
}

const httpSpansProvenance: ServiceProvenance = {
  source: "spans",
  protocols: ["http"],
  metrics: [],
  sampling: "sampled",
  approximate: true,
  latency_unit: "s",
  source_latency_units: ["ms"],
  rate_source: "server_spans",
  error_source: "http.response.status_code/span.status_code",
  latency_source: "server_spans",
}

const rpcSpansProvenance: ServiceProvenance = {
  source: "spans",
  protocols: ["rpc"],
  metrics: [],
  sampling: "sampled",
  approximate: true,
  latency_unit: "s",
  source_latency_units: ["ms"],
  rate_source: "server_spans",
  error_source: "rpc.status/span.status_code",
  latency_source: "server_spans",
}

const messagingProvenance: ServiceProvenance = {
  source: "metrics",
  protocols: ["messaging"],
  metrics: ["messaging.process.duration"],
  sampling: "complete",
  approximate: false,
  latency_unit: "s",
  source_latency_units: ["s"],
  rate_source: "messaging.process.duration",
  error_source: "error.type",
  latency_source: "messaging.process.duration",
}

const genericSpansProvenance: ServiceProvenance = {
  source: "spans",
  protocols: ["span"],
  metrics: [],
  sampling: "sampled",
  approximate: true,
  latency_unit: "s",
  source_latency_units: ["ms"],
  rate_source: "server_spans",
  error_source: "span.status_code",
  latency_source: "server_spans",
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

function operation(
  overrides: Partial<ServiceOverviewOperation> = {},
): ServiceOverviewOperation {
  return {
    operation: null,
    http_method: null,
    http_route: null,
    rpc_service: null,
    rpc_method: null,
    messaging_system: null,
    messaging_destination: null,
    messaging_subscription: null,
    messaging_consumer_group: null,
    messaging_operation_type: null,
    span_name: null,
    count: 0,
    rate: 0,
    error_count: null,
    error_rate: null,
    client_error_count: null,
    client_error_rate: null,
    latency_p50: null,
    latency_p90: null,
    latency_p99: null,
    ...overrides,
  }
}

function httpOperation(
  overrides: Partial<ServiceOverviewOperation> = {},
): ServiceOverviewOperation {
  return operation({
    operation: "GET /api/items",
    http_method: "GET",
    http_route: "/api/items",
    count: 29,
    rate: 0.48,
    error_count: 0,
    error_rate: 0,
    client_error_count: 0,
    client_error_rate: 0,
    latency_p50: 0.0025,
    latency_p90: 0.0045,
    latency_p99: 0.00495,
    ...overrides,
  })
}

const baseSummary: ServiceOverviewSummary = {
  count: 87,
  rate: 1.45,
  error_count: 0,
  error_rate: 0,
  client_error_count: 0,
  client_error_rate: 0,
  latency_p50: 0.0025,
  latency_p90: 0.0045,
  latency_p99: 0.00495,
  latency_unit: "s",
}

const baseSeries = {
  timestamp: WINDOW_START,
  count: 87,
  rate: 1.45,
  error_count: 0,
  error_rate: 0,
  client_error_count: 0,
  client_error_rate: 0,
  latency_p50: 0.0025,
  latency_p90: 0.0045,
  latency_p99: 0.00495,
}

function httpActivity(
  overrides: Partial<ServiceActivityDetail> = {},
): ServiceActivityDetail {
  return {
    kind: "http_server",
    label: "HTTP server",
    unit: "requests",
    rate_label: "Request rate",
    latency_label: "Request latency",
    definitions: httpDefinitions,
    provenance: httpProvenance,
    coverage: {
      status: "ok",
      source: "metrics",
      operation_attrs: "complete",
      error_status: "complete",
      issues: [],
    },
    summary: baseSummary,
    series: [baseSeries],
    operations: [httpOperation()],
    ...overrides,
  }
}

const okOverview: ServiceOverview = {
  service: "edge",
  type: "nginx",
  type_label: "nginx",
  type_source: "k8s",
  type_confidence: "high",
  window: {
    start_ms: WINDOW_START,
    end_ms: WINDOW_END,
    bucket_ms: 60000,
  },
  coverage: {
    status: "ok",
    traces: true,
    logs: true,
    has_metrics: true,
    last_activity_at: WINDOW_END - 1000,
    issues: [],
  },
  activities: [httpActivity()],
  observed_dependencies: {
    provenance: {
      source: "traces",
      method: "span_parent_child",
      sampling: "sampled",
      approximate: true,
      uses_client_metrics: false,
      destination_source: "callee_span_service",
      latency_source: "caller_span_duration",
      error_source: "caller_callee_span_status",
      latency_unit: "s",
    },
    coverage: {
      status: "ok",
      traces: true,
      spans_in_range: 10,
      traces_in_range: 6,
      cross_service_edges: 4,
      issues: [],
    },
    empty_reason: null,
    dependencies: [
      {
        direction: "outbound",
        source_service: "edge",
        target_service: "api",
        call_count: 4,
        call_rate: 4 / 60,
        last_observed_at: WINDOW_END - 5000,
        error_status: "complete",
        error_count: 0,
        error_rate: 0,
        latency_status: "complete",
        latency_observed_count: 4,
        latency_p50: 0.012,
        latency_p90: 0.024,
        latency_p99: 0.03,
        latency_unit: "s",
        source: "traces",
        evidence: "span_parent_child",
      },
    ],
  },
  latest_trace: {
    trace_id: "abcdef123456",
    timestamp: WINDOW_END - 2000,
  },
}

function dependency(
  overrides: Partial<ServiceDependency> = {},
): ServiceDependency {
  return {
    direction: "outbound",
    source_service: "edge",
    target_service: "api",
    call_count: 4,
    call_rate: 4 / 60,
    last_observed_at: WINDOW_END - 5000,
    error_status: "complete",
    error_count: 0,
    error_rate: 0,
    latency_status: "complete",
    latency_observed_count: 4,
    latency_p50: 0.012,
    latency_p90: 0.024,
    latency_p99: 0.03,
    latency_unit: "s",
    source: "traces",
    evidence: "span_parent_child",
    ...overrides,
  }
}

function observedDependencies(
  overrides: Partial<ServiceObservedDependencies> = {},
): ServiceObservedDependencies {
  return {
    provenance: {
      source: "traces",
      method: "span_parent_child",
      sampling: "sampled",
      approximate: true,
      uses_client_metrics: false,
      destination_source: "callee_span_service",
      latency_source: "caller_span_duration",
      error_source: "caller_callee_span_status",
      latency_unit: "s",
    },
    coverage: {
      status: "ok",
      traces: true,
      spans_in_range: 10,
      traces_in_range: 6,
      cross_service_edges: 4,
      issues: [],
    },
    empty_reason: null,
    dependencies: [dependency()],
    ...overrides,
  }
}

function rpcActivity(): ServiceActivityDetail {
  return {
    kind: "rpc_server",
    label: "RPC/gRPC server",
    unit: "requests",
    rate_label: "Request rate",
    latency_label: "Request latency",
    definitions: rpcDefinitions,
    provenance: rpcSpansProvenance,
    coverage: {
      status: "ok",
      source: "spans",
      operation_attrs: "complete",
      error_status: "complete",
      issues: [],
    },
    summary: {
      count: 2,
      rate: 2 / 60,
      error_count: 1,
      error_rate: 0.5,
      client_error_count: null,
      client_error_rate: null,
      latency_p50: 0.045,
      latency_p90: 0.049,
      latency_p99: 0.0499,
      latency_unit: "s",
    },
    series: [
      {
        timestamp: WINDOW_START,
        count: 2,
        rate: 2 / 60,
        error_count: 1,
        error_rate: 0.5,
        client_error_count: null,
        client_error_rate: null,
        latency_p50: 0.045,
        latency_p90: 0.049,
        latency_p99: 0.0499,
      },
    ],
    operations: [
      operation({
        operation: "orders.OrderService/GetOrder",
        rpc_service: "orders.OrderService",
        rpc_method: "GetOrder",
        count: 2,
        rate: 2 / 60,
        error_count: 1,
        error_rate: 0.5,
        latency_p50: 0.045,
        latency_p90: 0.049,
        latency_p99: 0.0499,
      }),
    ],
  }
}

function messagingActivity(
  overrides: Partial<ServiceActivityDetail> = {},
): ServiceActivityDetail {
  return {
    kind: "messaging_consumer",
    label: "Messaging consumer",
    unit: "messages",
    rate_label: "Message rate",
    latency_label: "Processing latency",
    definitions: messagingDefinitions,
    provenance: messagingProvenance,
    coverage: {
      status: "ok",
      source: "metrics",
      operation_attrs: "complete",
      error_status: "complete",
      issues: [],
    },
    summary: {
      count: 8,
      rate: 8 / 60,
      error_count: 2,
      error_rate: 0.25,
      client_error_count: null,
      client_error_rate: null,
      latency_p50: 0.0166666667,
      latency_p90: 0.026,
      latency_p99: 0.0296,
      latency_unit: "s",
    },
    series: [
      {
        timestamp: WINDOW_START,
        count: 8,
        rate: 8 / 60,
        error_count: 2,
        error_rate: 0.25,
        client_error_count: null,
        client_error_rate: null,
        latency_p50: 0.0166666667,
        latency_p90: 0.026,
        latency_p99: 0.0296,
      },
    ],
    operations: [
      operation({
        operation: "kafka/orders/orders-sub/orders-cg",
        messaging_system: "kafka",
        messaging_destination: "orders",
        messaging_subscription: "orders-sub",
        messaging_consumer_group: "orders-cg",
        messaging_operation_type: "process",
        count: 8,
        rate: 8 / 60,
        error_count: 2,
        error_rate: 0.25,
        latency_p50: 0.02,
        latency_p90: 0.03,
        latency_p99: 0.03,
      }),
    ],
    ...overrides,
  }
}

function genericActivity(): ServiceActivityDetail {
  return {
    kind: "generic",
    label: "Other server spans",
    unit: "operations",
    rate_label: "Operation rate",
    latency_label: "Operation latency",
    definitions: genericDefinitions,
    provenance: genericSpansProvenance,
    coverage: {
      status: "ok",
      source: "spans",
      operation_attrs: "complete",
      error_status: "complete",
      issues: [],
    },
    summary: {
      count: 1,
      rate: 1 / 60,
      error_count: 1,
      error_rate: 1,
      client_error_count: null,
      client_error_rate: null,
      latency_p50: 0.06,
      latency_p90: 0.06,
      latency_p99: 0.06,
      latency_unit: "s",
    },
    series: [
      {
        timestamp: WINDOW_START,
        count: 1,
        rate: 1 / 60,
        error_count: 1,
        error_rate: 1,
        client_error_count: null,
        client_error_rate: null,
        latency_p50: 0.06,
        latency_p90: 0.06,
        latency_p99: 0.06,
      },
    ],
    operations: [
      operation({
        operation: "background-job",
        span_name: "background-job",
        count: 1,
        rate: 1 / 60,
        error_count: 1,
        error_rate: 1,
        latency_p50: 0.06,
        latency_p90: 0.06,
        latency_p99: 0.06,
      }),
    ],
  }
}

const defaultEventFields = [
  "meta.signal_type",
  "name",
  "span.kind",
  "attr.http.request.method",
  "attr.http.route",
  "attr.rpc.service",
  "attr.rpc.method",
  "attr.messaging.system.name",
  "attr.messaging.destination.name",
  "attr.messaging.destination.subscription.name",
  "attr.messaging.consumer.group.name",
  "attr.messaging.operation.type",
].map((name) => ({ name, type: "string" as const }))

const server = setupServer(
  http.get("/api/services/:service/overview", () =>
    HttpResponse.json(okOverview),
  ),
  http.get("/api/events/fields", () => HttpResponse.json(defaultEventFields)),
)

const inertiaState = {
  url: `https://localhost/services/edge?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}`,
  serviceName: "edge",
}

const routerMock = vi.hoisted(() => ({
  visit: vi.fn(),
  push: vi.fn(),
  on: vi.fn(),
}))

beforeAll(() => server.listen())
afterEach(() => {
  cleanup()
  vi.useRealTimers()
  server.resetHandlers()
  window.localStorage.clear()
  vi.clearAllMocks()
  inertiaState.url = `https://localhost/services/edge?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}`
  inertiaState.serviceName = "edge"
})
afterAll(() => server.close())

vi.mock("@inertiajs/react", () => ({
  usePage: () => ({
    url: inertiaState.url,
    props: { service_name: inertiaState.serviceName },
  }),
  router: routerMock,
  Link: ({ children, href }: { children: React.ReactNode; href: string }) =>
    React.createElement("a", { href }, children),
}))

const { default: ServiceDetail } = await import("./ServiceDetail")

function renderServiceDetail() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, staleTime: 0, refetchOnWindowFocus: false },
    },
  })
  const result = render(
    <QueryClientProvider client={queryClient}>
      <ServiceDetail />
    </QueryClientProvider>,
  )
  return { ...result, queryClient }
}

function decodeExploreHref(href: string): QueryBuilderState {
  const url = new URL(href, "https://localhost")
  expect(url.pathname).toBe("/explore")
  expect(url.searchParams.get("from")).toBe(FIXED_FROM)
  expect(url.searchParams.get("to")).toBe(FIXED_TO)
  return urlSafeDecode<QueryBuilderState>(url.searchParams.get("q") ?? "")
}

describe("ServiceDetail page", () => {
  it("renders HTTP activity KPIs, operations, definitions, and drilldown links", async () => {
    const user = userEvent.setup()
    let requestedUrl: URL | null = null
    server.use(
      http.get("/api/services/:service/overview", ({ request }) => {
        requestedUrl = new URL(request.url)
        return HttpResponse.json(okOverview)
      }),
    )

    renderServiceDetail()

    expect(await screen.findByText("1.45 requests/s")).toBeInTheDocument()
    expect(screen.getByText("87 requests")).toBeInTheDocument()
    expect(screen.getByText("0 failed requests")).toBeInTheDocument()
    expect(screen.getByText("0 client errors excluded")).toBeInTheDocument()
    expect(screen.getAllByText("0.00%").length).toBeGreaterThan(0)
    expect(screen.getAllByText("2.5 ms").length).toBeGreaterThan(0)
    expect(screen.getAllByText("Latency p50").length).toBeGreaterThan(0)
    expect(screen.getAllByText("Latency p90").length).toBeGreaterThan(0)
    expect(screen.getAllByText("Latency p99").length).toBeGreaterThan(0)
    expect(screen.getByRole("heading", { name: "edge" })).toBeInTheDocument()
    const typeBadge = screen.getByRole("img", { name: "nginx" })
    expect(typeBadge).toHaveTextContent("nginx")
    expect(typeBadge).toHaveAttribute("data-service-type", "nginx")
    expect(typeBadge).toHaveAttribute(
      "title",
      "Service type: nginx · Detected from Kubernetes metadata (high confidence)",
    )
    expect(screen.getByText("Request rate over time")).toBeInTheDocument()
    expect(screen.getByText("Request latency quantiles over time")).toBeInTheDocument()
    expect(screen.queryByText("Request metrics")).not.toBeInTheDocument()
    expect(screen.queryByTitle("Traces: Available")).not.toBeInTheDocument()
    expect(screen.queryByTitle("Logs: Available")).not.toBeInTheDocument()
    const coverageToggle = screen.getByRole("button", {
      name: "Coverage details",
    })
    expect(coverageToggle).toHaveAttribute("aria-expanded", "false")
    expect(
      screen.queryByRole("region", { name: "Telemetry coverage details" }),
    ).not.toBeInTheDocument()
    expect(
      screen.queryByText(/Source: HTTP server metrics/i),
    ).not.toBeInTheDocument()

    await user.click(coverageToggle)
    expect(coverageToggle).toHaveAttribute("aria-expanded", "true")
    const coverageDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(coverageDetails).getByText("Telemetry coverage"),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).getByText("Activity available"),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).queryByText("Complete"),
    ).not.toBeInTheDocument()
    expect(
      within(coverageDetails).getByText("Request metrics"),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).getByText("Coverage status:").closest("div"),
    ).toHaveTextContent(/Coverage status:\s*ok/)
    expect(
      within(coverageDetails).getByText("Traces:").closest("div"),
    ).toHaveTextContent(/Traces:\s*Available/)
    expect(
      within(coverageDetails).getByText("Logs:").closest("div"),
    ).toHaveTextContent(/Logs:\s*Available/)
    expect(
      within(coverageDetails).getByText("Operation attrs:").closest("div"),
    ).toHaveTextContent(/Operation attrs:\s*complete/)
    expect(
      within(coverageDetails).getByText("Error status:").closest("div"),
    ).toHaveTextContent(/Error status:\s*complete/)
    expect(
      within(coverageDetails).getByText(
        /Source: HTTP server metrics \(http\.server\.request\.duration\) · Protocols: HTTP · Source latency units: s/,
      ),
    ).toBeInTheDocument()
    expect(coverageToggle).toHaveAttribute(
      "aria-controls",
      "service-coverage-details",
    )
    await user.keyboard("{Enter}")
    expect(coverageToggle).toHaveAttribute("aria-expanded", "false")
    expect(
      screen.queryByRole("region", { name: "Telemetry coverage details" }),
    ).not.toBeInTheDocument()

    for (const header of [
      "Operation",
      "Requests",
      "Request rate",
      "Error count",
      "Error rate",
      "Latency p50",
      "Latency p90",
      "Latency p99",
      "Drilldown",
    ]) {
      expect(
        screen.getByRole("columnheader", { name: new RegExp(header) }),
      ).toBeInTheDocument()
    }

    await user.click(
      screen.getAllByRole("button", { name: "Error rate definition" })[0],
    )
    expect(
      await screen.findByText(/HTTP 4xx responses are client errors and are excluded/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Application error logs and exceptions are not included/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Error status source: http\.response\.status_code/i),
    ).toBeInTheDocument()

    await waitFor(() => {
      expect(requestedUrl).not.toBeNull()
    })
    expect(requestedUrl!.searchParams.get("start")).toBe(String(WINDOW_START))
    expect(requestedUrl!.searchParams.get("end")).toBe(String(WINDOW_END))

    const row = screen.getByRole("row", { name: /GET \/api\/items/ })
    expect(within(row).getByText("29")).toBeInTheDocument()
    expect(within(row).getByText("HTTP")).toBeInTheDocument()
    expect(within(row).getByText("0.48 requests/s")).toBeInTheDocument()

    const tracesHref = within(row).getByRole("link", { name: "Traces" }).getAttribute("href")
    const tracesState = decodeExploreHref(tracesHref!)
    expect(tracesState.service).toBe("edge")
    expect(tracesState.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
      { field: "span.kind", op: "=", value: "server" },
      { field: "attr.http.request.method", op: "=", value: "GET" },
      { field: "attr.http.route", op: "=", value: "/api/items" },
    ])

    const logsHref = within(row).getByRole("link", { name: "Logs" }).getAttribute("href")
    const logsState = decodeExploreHref(logsHref!)
    expect(logsState.service).toBe("edge")
    expect(logsState.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "log" },
      { field: "attr.http.request.method", op: "=", value: "GET" },
      { field: "attr.http.route", op: "=", value: "/api/items" },
    ])

    expect(screen.getByRole("link", { name: /open latest trace/i })).toHaveAttribute(
      "href",
      `/trace/abcdef123456?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}`,
    )
    expect(
      screen.queryByRole("region", { name: "Service setup guidance" }),
    ).not.toBeInTheDocument()
    expect(
      screen.queryByRole("link", { name: "OBI setup guide" }),
    ).not.toBeInTheDocument()
  })

  it("renders observed dependencies with downstream link, direction, evidence, and observed note", async () => {
    const user = userEvent.setup()
    renderServiceDetail()

    const section = await screen.findByRole("region", {
      name: "Observed dependencies",
    })
    expect(within(section).getByText("Observed traces")).toBeInTheDocument()
    expect(
      within(section).getByText(
        /Downstream services observed from parent-child trace spans\. Observed trace evidence, not full request traffic\./,
      ),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(
        /4 observed edges across 6 traces · 10 non-internal spans in range/,
      ),
    ).toBeInTheDocument()

    const graph = within(section).getByRole("group", {
      name: "Observed dependency graph",
    })
    expect(within(graph).getByText("edge")).toBeInTheDocument()
    expect(within(graph).getByText("api")).toBeInTheDocument()
    expect(within(graph).getByText("This service · source")).toBeInTheDocument()
    expect(within(graph).getByText("Downstream · target")).toBeInTheDocument()
    expect(within(graph).getByText("4 calls · 0 failed")).toBeInTheDocument()
    expect(
      within(graph).getByText("p50 12 ms · 0.07 calls/s"),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(
        /Arrows point from caller to downstream service\. Select a downstream node to open its service detail\./,
      ),
    ).toBeInTheDocument()

    const graphTarget = within(graph).getByRole("link", {
      name: "Open api service details",
    })
    await user.click(graphTarget)
    expect(routerMock.visit).toHaveBeenCalledTimes(1)
    const graphUrl = new URL(
      routerMock.visit.mock.calls[0][0] as string,
      "https://localhost",
    )
    expect(graphUrl.pathname).toBe("/services/api")
    expect(graphUrl.searchParams.get("from")).toBe(FIXED_FROM)
    expect(graphUrl.searchParams.get("to")).toBe(FIXED_TO)
    expect(graphUrl.searchParams.get("live")).toBeNull()
    graphTarget.focus()
    await user.keyboard("{Enter}")
    expect(routerMock.visit).toHaveBeenCalledTimes(2)

    for (const header of [
      "Dependency",
      "Direction",
      "Observed calls",
      "Failed",
      "Call p50",
      "Call p90",
      "Call p99",
      "Last observed",
    ]) {
      expect(
        within(section).getByRole("columnheader", { name: header }),
      ).toBeInTheDocument()
    }

    const row = within(section).getByRole("row", { name: /api/ })
    expect(within(row).getByText("edge")).toBeInTheDocument()
    expect(within(row).getByText("to")).toBeInTheDocument()
    expect(within(row).getByText("Outbound")).toBeInTheDocument()
    expect(within(row).getByText("4")).toBeInTheDocument()
    expect(within(row).getByText("0.07 calls/s")).toBeInTheDocument()
    expect(within(row).getByText("0 (0.00%)")).toBeInTheDocument()
    expect(within(row).getByText("12 ms")).toBeInTheDocument()
    expect(within(row).getByText("24 ms")).toBeInTheDocument()
    expect(within(row).getByText("30 ms")).toBeInTheDocument()

    const targetLink = within(row).getByRole("link", { name: "api" })
    const targetUrl = new URL(targetLink.getAttribute("href")!, "https://localhost")
    expect(targetUrl.pathname).toBe("/services/api")
    expect(targetUrl.searchParams.get("from")).toBe(FIXED_FROM)
    expect(targetUrl.searchParams.get("to")).toBe(FIXED_TO)
    expect(targetUrl.searchParams.get("live")).toBeNull()

    expect(
      within(section).getByText(
        /Evidence: trace parent-child spans \(observed, not extrapolated\)\. Client metrics and server\.address are not used because proxies can forward the Host header\./,
      ),
    ).toBeInTheDocument()
  })

  it("preserves live refresh in observed dependency target links", async () => {
    const user = userEvent.setup()
    inertiaState.url = `https://localhost/services/edge?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}&live=true`

    renderServiceDetail()

    const section = await screen.findByRole("region", {
      name: "Observed dependencies",
    })
    const targetLink = within(section).getByRole("link", { name: "api" })
    const targetUrl = new URL(targetLink.getAttribute("href")!, "https://localhost")
    expect(targetUrl.pathname).toBe("/services/api")
    expect(targetUrl.searchParams.get("from")).toBe(FIXED_FROM)
    expect(targetUrl.searchParams.get("to")).toBe(FIXED_TO)
    expect(targetUrl.searchParams.get("live")).toBe("true")

    const graph = within(section).getByRole("group", {
      name: "Observed dependency graph",
    })
    await user.click(
      within(graph).getByRole("link", {
        name: "Open api service details",
      }),
    )
    expect(routerMock.visit).toHaveBeenCalledTimes(1)
    const graphUrl = new URL(
      routerMock.visit.mock.calls[0][0] as string,
      "https://localhost",
    )
    expect(graphUrl.pathname).toBe("/services/api")
    expect(graphUrl.searchParams.get("live")).toBe("true")
  })

  it("preserves live opt-out in observed dependency target links", async () => {
    const user = userEvent.setup()
    inertiaState.url = `https://localhost/services/edge?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}&live=false`

    renderServiceDetail()

    const section = await screen.findByRole("region", {
      name: "Observed dependencies",
    })
    const targetLink = within(section).getByRole("link", { name: "api" })
    const targetUrl = new URL(targetLink.getAttribute("href")!, "https://localhost")
    expect(targetUrl.pathname).toBe("/services/api")
    expect(targetUrl.searchParams.get("from")).toBe(FIXED_FROM)
    expect(targetUrl.searchParams.get("to")).toBe(FIXED_TO)
    expect(targetUrl.searchParams.get("live")).toBe("false")

    const graph = within(section).getByRole("group", {
      name: "Observed dependency graph",
    })
    await user.click(
      within(graph).getByRole("link", {
        name: "Open api service details",
      }),
    )
    expect(routerMock.visit).toHaveBeenCalledTimes(1)
    const graphUrl = new URL(
      routerMock.visit.mock.calls[0][0] as string,
      "https://localhost",
    )
    expect(graphUrl.pathname).toBe("/services/api")
    expect(graphUrl.searchParams.get("live")).toBe("false")
  })

  it("auto-refreshes To=now ranges at the adaptive interval", async () => {
    const nowMs = Date.now()
    vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] })
    vi.setSystemTime(nowMs)
    inertiaState.url = "https://localhost/services/edge?from=now-15m&to=now"
    const requests: URL[] = []
    server.use(
      http.get("/api/services/:service/overview", ({ request }) => {
        requests.push(new URL(request.url))
        return HttpResponse.json(okOverview)
      }),
    )
    const { queryClient } = renderServiceDetail()

    await flushUntil(() => requests.length === 1)
    await settleQuery(queryClient)
    expect(await screen.findByText("1.45 requests/s")).toBeInTheDocument()
    expect(
      screen.getByRole("button", { name: "Last 15 minutes" }),
    ).toHaveAttribute("title", "Live refresh every 5s")
    expect(
      screen.queryByRole("button", { name: /Live refresh/ }),
    ).not.toBeInTheDocument()
    expect(requests).toHaveLength(1)

    advanceTimers(4_999)
    await flushPromises()
    expect(requests).toHaveLength(1)

    advanceTimers(1)
    await flushUntil(() => requests.length === 2)
    await settleQuery(queryClient)
    expect(requests).toHaveLength(2)
    expect(
      Number(requests[1].searchParams.get("start")) -
        Number(requests[0].searchParams.get("start")),
    ).toBe(5_000)
    expect(
      Number(requests[1].searchParams.get("end")) -
        Number(requests[0].searchParams.get("end")),
    ).toBe(5_000)
  })

  it("does not poll fixed ranges even when live=true is in the URL", async () => {
    const nowMs = Date.now()
    vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] })
    vi.setSystemTime(nowMs)
    inertiaState.url = `https://localhost/services/edge?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}&live=true`
    const requests: URL[] = []
    server.use(
      http.get("/api/services/:service/overview", ({ request }) => {
        requests.push(new URL(request.url))
        return HttpResponse.json(okOverview)
      }),
    )
    const { queryClient } = renderServiceDetail()

    await flushUntil(() => requests.length === 1)
    await settleQuery(queryClient)
    expect(await screen.findByText("1.45 requests/s")).toBeInTheDocument()
    expect(
      screen.getByTitle("Set To to now to enable live refresh"),
    ).toBeInTheDocument()
    expect(
      screen.queryByRole("button", { name: /Live refresh/ }),
    ).not.toBeInTheDocument()

    advanceTimers(60_000)
    await flushPromises()
    expect(requests).toHaveLength(1)
  })

  it("shows missing-traces dependency empty state with OBI docs hint", async () => {
    const missingTracesOverview: ServiceOverview = {
      ...okOverview,
      observed_dependencies: observedDependencies({
        coverage: {
          status: "empty",
          traces: false,
          spans_in_range: 0,
          traces_in_range: 0,
          cross_service_edges: 0,
          issues: ["missing_traces"],
        },
        empty_reason: "missing_traces",
        dependencies: [],
      }),
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(missingTracesOverview),
      ),
    )

    renderServiceDetail()

    const section = await screen.findByRole("region", {
      name: "Observed dependencies",
    })
    expect(
      within(section).getByText("No trace spans to derive dependencies from."),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(
        /Enable OBI traces or SDK tracing with context propagation to observe downstream calls\./,
      ),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(
        "No trace spans were observed for this service in range.",
      ),
    ).toBeInTheDocument()
    const docsLink = within(section).getByRole("link", {
      name: /OBI traces and context propagation/i,
    })
    expect(docsLink).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#optional-traces-and-context-propagation",
    )
    expect(docsLink).toHaveAttribute("target", "_blank")
    expect(
      within(section).queryByRole("columnheader", { name: "Dependency" }),
    ).not.toBeInTheDocument()
    expect(
      within(section).queryByRole("group", {
        name: "Observed dependency graph",
      }),
    ).not.toBeInTheDocument()
    expect(within(section).queryByRole("link", { name: "api" })).not.toBeInTheDocument()
  })

  it("shows no-cross-service-edges empty state with propagation hint and coverage", async () => {
    const noEdgesOverview: ServiceOverview = {
      ...okOverview,
      observed_dependencies: observedDependencies({
        coverage: {
          status: "empty",
          traces: true,
          spans_in_range: 4,
          traces_in_range: 4,
          cross_service_edges: 0,
          issues: ["no_cross_service_edges"],
        },
        empty_reason: "no_cross_service_edges",
        dependencies: [],
      }),
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(noEdgesOverview),
      ),
    )

    renderServiceDetail()

    const section = await screen.findByRole("region", {
      name: "Observed dependencies",
    })
    expect(
      within(section).getByText("No cross-service trace links observed."),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(
        /This may be a leaf service, or trace context is not propagated between services\./,
      ),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(
        "4 traces and 4 non-internal spans observed in range.",
      ),
    ).toBeInTheDocument()
    expect(
      within(section).getByRole("link", {
        name: /OBI traces and context propagation/i,
      }),
    ).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#optional-traces-and-context-propagation",
    )
  })

  it("hides failed calls and notes partial coverage for observed dependencies", async () => {
    const partialDependenciesOverview: ServiceOverview = {
      ...okOverview,
      observed_dependencies: observedDependencies({
        dependencies: [
          dependency({
            target_service: "reports",
            call_count: 4,
            call_rate: 4 / 60,
            error_status: "partial",
            error_count: null,
            error_rate: null,
            latency_status: "partial",
            latency_observed_count: 2,
            latency_p50: 0.02,
            latency_p90: 0.025,
            latency_p99: 0.03,
          }),
        ],
      }),
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(partialDependenciesOverview),
      ),
    )

    renderServiceDetail()

    const section = await screen.findByRole("region", {
      name: "Observed dependencies",
    })
    const graph = within(section).getByRole("group", {
      name: "Observed dependency graph",
    })
    expect(
      within(graph).getByText("4 calls · failed —"),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(/Dashed edges mark incomplete error coverage\./),
    ).toBeInTheDocument()
    expect(
      within(section).getByTitle(
        "Error status coverage is partial; failed calls are hidden.",
      ),
    ).toHaveTextContent("—")
    expect(
      within(section).getByTitle(
        "Caller span duration p50 (observed); latency available for 2 of 4 observed calls.",
      ),
    ).toHaveTextContent("20 ms")
    expect(
      within(section).getByText(
        /Failed calls are hidden for dependencies without complete span status coverage\./,
      ),
    ).toBeInTheDocument()
    expect(
      within(section).getByText(
        /Latency for some dependencies covers only observed calls with a recorded span duration\./,
      ),
    ).toBeInTheDocument()
  })


  it("hides operation Logs drilldowns when log coverage is missing", async () => {
    const missingLogsOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "ok",
        traces: true,
        logs: false,
        has_metrics: true,
        last_activity_at: WINDOW_END - 1000,
        issues: ["missing_logs"],
      },
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(missingLogsOverview),
      ),
    )

    renderServiceDetail()

    const row = await screen.findByRole("row", { name: /GET \/api\/items/ })
    expect(within(row).getByRole("link", { name: "Traces" })).toBeInTheDocument()
    expect(
      within(row).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    const unavailable = within(row).getByText("Logs unavailable")
    expect(unavailable.getAttribute("title")).toMatch(
      /Logs coverage is missing for this service in the selected time range/i,
    )
  })

  it("switches between multiple activities with kind-specific labels and drilldowns", async () => {
    const user = userEvent.setup()
    inertiaState.serviceName = "mixed"
    inertiaState.url = `https://localhost/services/mixed?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}&activity=messaging_consumer`
    const mixedOverview: ServiceOverview = {
      ...okOverview,
      service: "mixed",
      coverage: {
        status: "ok",
        traces: true,
        logs: false,
        has_metrics: true,
        last_activity_at: WINDOW_END - 1000,
        issues: ["missing_logs"],
      },
      activities: [
        httpActivity({
          summary: { ...baseSummary, count: 5, rate: 5 / 60, error_count: 1, error_rate: 0.2 },
          operations: [
            httpOperation({ count: 5, rate: 5 / 60, error_count: 1, error_rate: 0.2 }),
          ],
        }),
        rpcActivity(),
        messagingActivity(),
        genericActivity(),
      ],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(mixedOverview),
      ),
    )

    renderServiceDetail()

    // Initial selection comes from the ?activity= query parameter.
    expect((await screen.findAllByText("Message rate")).length).toBeGreaterThan(0)
    expect(
      screen.getByRole("button", { name: "Messaging consumer" }),
    ).toHaveAttribute("aria-pressed", "true")
    expect(screen.getByRole("button", { name: "HTTP server" })).toBeInTheDocument()
    expect(screen.getByRole("button", { name: "RPC/gRPC server" })).toBeInTheDocument()
    expect(screen.getByRole("button", { name: "Other server spans" })).toBeInTheDocument()

    expect(screen.getAllByText("0.13 messages/s").length).toBeGreaterThan(0)
    expect(screen.getByText("8 messages")).toBeInTheDocument()
    expect(screen.getByText("2 failed messages")).toBeInTheDocument()
    expect(screen.getByText("Processing latency")).toBeInTheDocument()
    expect(screen.getByText("Message rate over time")).toBeInTheDocument()
    expect(screen.getByText("Processing latency quantiles over time")).toBeInTheDocument()
    expect(screen.getByRole("columnheader", { name: "Messages" })).toBeInTheDocument()
    expect(screen.getByRole("columnheader", { name: "Message rate" })).toBeInTheDocument()
    expect(screen.queryByRole("status")).not.toBeInTheDocument()
    expect(screen.queryByText("Messaging metrics")).not.toBeInTheDocument()
    const messagingDetailsToggle = screen.getByRole("button", {
      name: "Coverage details",
    })
    await user.click(messagingDetailsToggle)
    const messagingDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(messagingDetails).getByText("Messaging metrics"),
    ).toBeInTheDocument()
    expect(
      within(messagingDetails).getByText("Logs:").closest("div"),
    ).toHaveTextContent(/Logs:\s*Missing/)
    expect(
      screen.queryByRole("region", { name: "Service setup guidance" }),
    ).not.toBeInTheDocument()
    await user.click(messagingDetailsToggle)

    const messagingRow = screen.getByRole("row", { name: /kafka\/orders\/orders-sub\/orders-cg/ })
    expect(within(messagingRow).getByText("Messaging")).toBeInTheDocument()
    expect(within(messagingRow).getByText("8")).toBeInTheDocument()
    expect(within(messagingRow).getByText("0.13 messages/s")).toBeInTheDocument()
    const messagingTracesLink = await within(messagingRow).findByRole("link", {
      name: "Traces",
    })
    const messagingTraces = decodeExploreHref(
      messagingTracesLink.getAttribute("href")!,
    )
    expect(messagingTraces.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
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
      { field: "span.kind", op: "!=", value: "producer" },
      processPredicate(["attr.messaging.operation.type"]),
    ])
    expect(
      within(messagingRow).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    expect(within(messagingRow).getByText("Logs unavailable")).toBeInTheDocument()

    await user.click(screen.getByRole("button", { name: "RPC/gRPC server" }))
    expect(await screen.findByText("2 requests (from traces)")).toBeInTheDocument()
    expect(
      screen.getByRole("columnheader", { name: "Requests (from traces)" }),
    ).toBeInTheDocument()
    expect(screen.getByText("Showing traces only")).toBeInTheDocument()
    const rpcRow = screen.getByRole("row", { name: /orders\.OrderService\/GetOrder/ })
    expect(within(rpcRow).getByText("RPC/gRPC")).toBeInTheDocument()
    const rpcTraces = decodeExploreHref(
      within(rpcRow).getByRole("link", { name: "Traces" }).getAttribute("href")!,
    )
    expect(rpcTraces.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
      { field: "span.kind", op: "=", value: "server" },
      { field: "attr.rpc.service", op: "=", value: "orders.OrderService" },
      { field: "attr.rpc.method", op: "=", value: "GetOrder" },
    ])
    expect(
      within(rpcRow).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    const rpcLogsUnavailable = within(rpcRow).getByText("Logs unavailable")
    expect(rpcLogsUnavailable.getAttribute("title")).toMatch(
      /Logs coverage is missing for this service in the selected time range/i,
    )

    await user.click(screen.getByRole("button", { name: "Other server spans" }))
    expect(
      await screen.findByRole("columnheader", { name: "Operations (from traces)" }),
    ).toBeInTheDocument()
    expect(screen.getByRole("columnheader", { name: "Operation rate" })).toBeInTheDocument()
    const genericRow = screen.getByRole("row", { name: /background-job/ })
    expect(within(genericRow).getByText("Span")).toBeInTheDocument()
    const genericTraces = decodeExploreHref(
      within(genericRow).getByRole("link", { name: "Traces" }).getAttribute("href")!,
    )
    expect(genericTraces.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
      { field: "span.kind", op: "=", value: "server" },
      { field: "name", op: "=", value: "background-job" },
    ])
    expect(
      within(genericRow).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    expect(within(genericRow).getByText("Logs unavailable")).toBeInTheDocument()

    await user.click(screen.getByRole("button", { name: "HTTP server" }))
    expect(await screen.findByText("5 requests")).toBeInTheDocument()
    expect(screen.getByRole("columnheader", { name: "Requests" })).toBeInTheDocument()
    expect(screen.queryByText("13 requests")).not.toBeInTheDocument()
  })

  it("uses legacy messaging attribute aliases and consumer-scoped filters in trace drilldowns", async () => {
    inertiaState.serviceName = "legacy-consumer"
    inertiaState.url = `https://localhost/services/legacy-consumer?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}&activity=messaging_consumer`
    server.use(
      http.get("/api/events/fields", () =>
        HttpResponse.json([
          { name: "meta.signal_type", type: "string" },
          { name: "name", type: "string" },
          { name: "span.kind", type: "string" },
          { name: "attr.messaging.system", type: "string" },
          { name: "attr.messaging.destination", type: "string" },
          { name: "attr.messaging.operation", type: "string" },
        ]),
      ),
    )
    const legacyOverview: ServiceOverview = {
      ...okOverview,
      service: "legacy-consumer",
      coverage: {
        status: "ok",
        traces: true,
        logs: false,
        has_metrics: true,
        last_activity_at: WINDOW_END - 1000,
        issues: ["missing_logs"],
      },
      activities: [
        messagingActivity({
          operations: [
            operation({
              operation: "kafka/orders",
              messaging_system: "kafka",
              messaging_destination: "orders",
              messaging_operation_type: "process",
              count: 2,
              rate: 2 / 60,
              error_count: 1,
              error_rate: 0.5,
              latency_p50: 0.02,
              latency_p90: 0.03,
              latency_p99: 0.03,
            }),
            operation({
              operation: "aws_sqs/jobs",
              messaging_system: "aws_sqs",
              messaging_destination: "jobs",
              messaging_operation_type: "receive",
              count: 3,
              rate: 3 / 60,
              error_count: 0,
              error_rate: 0,
              latency_p50: 0.01,
              latency_p90: 0.02,
              latency_p99: 0.02,
            }),
          ],
        }),
      ],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(legacyOverview),
      ),
    )

    renderServiceDetail()

    const processRow = await screen.findByRole("row", { name: /kafka\/orders/ })
    expect(within(processRow).getByText("Messaging")).toBeInTheDocument()
    const processTraceLink = await within(processRow).findByRole("link", {
      name: "Traces",
    })
    expect(
      decodeExploreHref(processTraceLink.getAttribute("href")!).filters,
    ).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
      { field: "attr.messaging.system", op: "=", value: "kafka" },
      { field: "attr.messaging.destination", op: "=", value: "orders" },
      { field: "span.kind", op: "!=", value: "producer" },
      processPredicate(["attr.messaging.operation"]),
    ])

    const receiveRow = screen.getByRole("row", { name: /aws_sqs\/jobs/ })
    const receiveTraceLink = await within(receiveRow).findByRole("link", {
      name: "Traces",
    })
    expect(
      decodeExploreHref(receiveTraceLink.getAttribute("href")!).filters,
    ).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
      { field: "attr.messaging.system", op: "=", value: "aws_sqs" },
      { field: "attr.messaging.destination", op: "=", value: "jobs" },
      { field: "span.kind", op: "!=", value: "producer" },
      { field: "attr.messaging.operation", op: "=", value: "receive" },
    ])
    expect(
      within(processRow).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    expect(within(processRow).getByText("Logs unavailable")).toBeInTheDocument()
  })

  it("shows missing activity source without fake zero KPIs", async () => {
    const user = userEvent.setup()
    const missingActivitySource: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "missing_activity_source",
        traces: false,
        logs: false,
        has_metrics: false,
        last_activity_at: WINDOW_END - 5000,
        issues: ["missing_activity_source", "missing_traces", "missing_logs"],
      },
      activities: [],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(missingActivitySource),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText("No supported request metrics or spans"),
    ).toBeInTheDocument()
    expect(screen.queryByText("missing_activity_source")).not.toBeInTheDocument()
    expect(screen.queryByText("missing activity source")).not.toBeInTheDocument()
    const notice = screen.getByRole("status")
    expect(notice).toHaveTextContent(
      /no server-side HTTP, RPC\/gRPC, or messaging metrics or spans/i,
    )
    expect(notice).toHaveTextContent(/Install OBI/i)
    const obiLink = within(notice).getByRole("link", {
      name: "OBI setup guide",
    })
    expect(obiLink).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#application-red-metrics-with-obi",
    )
    expect(obiLink).toHaveAttribute("target", "_blank")
    expect(obiLink).toHaveAttribute("rel", "noreferrer")
    expect(
      within(notice).getByRole("link", { name: "Configure SDK / Collector" }),
    ).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#configuring-your-applications",
    )
    expect(screen.queryByText("Request rate")).not.toBeInTheDocument()
    expect(screen.queryByText("0.00%")).not.toBeInTheDocument()
    expect(screen.getByRole("link", { name: /browse traces/i })).toBeInTheDocument()
    expect(screen.getByRole("link", { name: /browse logs/i })).toBeInTheDocument()
    expect(
      screen.queryByRole("region", { name: "Service setup guidance" }),
    ).not.toBeInTheDocument()

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    const coverageDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(coverageDetails).getByText("Setup needed"),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).getByText("Coverage status:").closest("div"),
    ).toHaveTextContent(/Coverage status:\s*missing_activity_source/)
    expect(
      within(coverageDetails).getByText("Source: No activity source"),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).getByText("Traces:").closest("div"),
    ).toHaveTextContent(/Traces:\s*Missing/)
    expect(
      within(coverageDetails).getByText("Logs:").closest("div"),
    ).toHaveTextContent(/Logs:\s*Missing/)

    const guidance = screen.getByRole("region", {
      name: "Service setup guidance",
    })
    expect(guidance).toHaveTextContent("No supported RED activity found")
    expect(guidance).toHaveTextContent(
      /server-side http\.server\.request\.duration, rpc\.server\.call\.duration, or messaging\.process\.duration/i,
    )
    expect(guidance).toHaveTextContent(/Existing SDK or Collector instrumentation works/i)
    expect(guidance).toHaveTextContent(/zero-code HTTP\/gRPC on Kubernetes, use OBI/i)
    const guidanceObiLink = within(guidance).getByRole("link", {
      name: "OBI setup guide",
    })
    expect(guidanceObiLink).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#application-red-metrics-with-obi",
    )
    expect(guidanceObiLink).toHaveAttribute("target", "_blank")
    expect(guidanceObiLink).toHaveAttribute("rel", "noreferrer")
    expect(
      within(guidance).getByRole("link", { name: "Configure SDK / Collector" }),
    ).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#configuring-your-applications",
    )
  })

  it("falls back to the generic type when type fields are absent", async () => {
    const untypedOverview: ServiceOverview = {
      ...okOverview,
      type: undefined,
      type_label: undefined,
      type_source: undefined,
      type_confidence: undefined,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(untypedOverview),
      ),
    )

    renderServiceDetail()

    expect(await screen.findByRole("heading", { name: "edge" })).toBeInTheDocument()
    const badge = screen.getByRole("img", { name: "Unknown service type" })
    expect(badge).toHaveTextContent("Service")
    expect(badge).toHaveAttribute("data-service-type", "generic")
  })

  it("shows stale state with last activity and no fake KPIs", async () => {
    const user = userEvent.setup()
    const staleOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "stale",
        traces: false,
        logs: false,
        has_metrics: false,
        last_activity_at: WINDOW_START - 60_000,
        issues: ["stale", "missing_traces", "missing_logs"],
      },
      activities: [],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(staleOverview),
      ),
    )

    renderServiceDetail()

    const notice = await screen.findByRole("status")
    expect(notice).toHaveTextContent("No telemetry in this time range")
    expect(notice).toHaveTextContent(/Last activity was/i)
    expect(notice).toHaveTextContent(/Widen the time range/i)
    expect(
      within(notice).getByRole("link", { name: "OBI setup guide" }),
    ).toBeInTheDocument()
    expect(screen.queryByText("Request rate")).not.toBeInTheDocument()

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    const guidance = screen.getByRole("region", {
      name: "Service setup guidance",
    })
    expect(guidance).toHaveTextContent("No telemetry in this range")
    expect(guidance).toHaveTextContent(/Widen the time range/i)
    expect(guidance).toHaveTextContent(/server-side HTTP, RPC\/gRPC, or messaging metrics/i)
    expect(
      within(guidance).getByRole("link", { name: "OBI setup guide" }),
    ).toBeInTheDocument()
  })

  it("shows no_data state without fabricating metrics", async () => {
    const user = userEvent.setup()
    const noDataOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "no_data",
        traces: false,
        logs: false,
        has_metrics: false,
        last_activity_at: null,
        issues: ["no_data", "missing_traces", "missing_logs"],
      },
      activities: [],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(noDataOverview),
      ),
    )

    renderServiceDetail()

    const notice = await screen.findByRole("status")
    expect(notice).toHaveTextContent("No telemetry in this time range")
    expect(notice).toHaveTextContent(
      /No OTLP telemetry was received for this service/i,
    )
    expect(notice).toHaveTextContent(/service\.name/)
    expect(
      within(notice).getByRole("link", { name: "OBI setup guide" }),
    ).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#application-red-metrics-with-obi",
    )
    expect(screen.queryByText("Request rate")).not.toBeInTheDocument()

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    const guidance = screen.getByRole("region", {
      name: "Service setup guidance",
    })
    expect(guidance).toHaveTextContent("Send telemetry for this service")
    expect(guidance).toHaveTextContent(/No OTLP telemetry was received/i)
    expect(guidance).toHaveTextContent(/service\.name/)
    expect(guidance).toHaveTextContent(/Existing SDK or Collector instrumentation works/i)
    expect(
      within(guidance).getByRole("link", { name: "OBI setup guide" }),
    ).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#application-red-metrics-with-obi",
    )
  })

  it("shows missing-traces guidance alongside available request metrics", async () => {
    const user = userEvent.setup()
    const metricsOnlyTraces: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "ok",
        traces: false,
        logs: true,
        has_metrics: true,
        last_activity_at: WINDOW_END - 5000,
        issues: ["missing_traces"],
      },
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(metricsOnlyTraces),
      ),
    )

    renderServiceDetail()

    expect(await screen.findByText("1.45 requests/s")).toBeInTheDocument()
    expect(screen.queryByText("Request metrics")).not.toBeInTheDocument()
    expect(screen.queryByText("Traces missing")).not.toBeInTheDocument()
    expect(screen.queryByRole("status")).not.toBeInTheDocument()
    expect(
      screen.getByRole("button", { name: "Coverage details" }),
    ).toHaveAttribute(
      "title",
      expect.stringContaining("Some telemetry signals are missing"),
    )
    expect(
      screen.queryByRole("region", { name: "Service setup guidance" }),
    ).not.toBeInTheDocument()

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )

    const coverageDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(coverageDetails).getByText("Activity available"),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).queryByText("Complete"),
    ).not.toBeInTheDocument()
    expect(
      within(coverageDetails).getByText("Coverage status:").closest("div"),
    ).toHaveTextContent(/Coverage status:\s*ok/)
    expect(
      within(coverageDetails).getByText("Traces:").closest("div"),
    ).toHaveTextContent(/Traces:\s*Missing/)

    const guidance = screen.getByRole("region", {
      name: "Service setup guidance",
    })
    expect(guidance).toHaveTextContent("Traces are missing")
    expect(guidance).toHaveTextContent(/No traces were found for this service/i)
    expect(guidance).toHaveTextContent(/OBI can also export traces for HTTP\/gRPC/i)
    expect(
      within(guidance).getByRole("link", { name: "OBI setup guide" }),
    ).toBeInTheDocument()
    expect(
      within(guidance).getByRole("link", { name: "Configure SDK / Collector" }),
    ).toBeInTheDocument()
  })

  it("explains trace fallback and links to OBI for HTTP without server metrics", async () => {
    const user = userEvent.setup()
    const spanOnlyOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "ok",
        traces: true,
        logs: false,
        has_metrics: false,
        last_activity_at: WINDOW_END - 5000,
        issues: ["missing_logs"],
      },
      activities: [
        httpActivity({
          provenance: httpSpansProvenance,
          coverage: {
            status: "ok",
            source: "spans",
            operation_attrs: "complete",
            error_status: "complete",
            issues: [],
          },
          summary: {
            ...baseSummary,
            count: 6,
            rate: 0.1,
            error_count: 3,
            error_rate: 0.5,
            client_error_count: 1,
            client_error_rate: 1 / 6,
            latency_p50: 0.035,
            latency_p90: 0.055,
            latency_p99: 0.0595,
          },
          operations: [
            httpOperation({
              count: 6,
              rate: 0.1,
              error_count: 3,
              error_rate: 0.5,
              client_error_count: 1,
              client_error_rate: 1 / 6,
              latency_p50: 0.035,
              latency_p90: 0.055,
              latency_p99: 0.0595,
            }),
          ],
        }),
      ],
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(spanOnlyOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText("Showing traces only"),
    ).toBeInTheDocument()
    expect(screen.queryByText("Server traces")).not.toBeInTheDocument()
    expect(screen.queryByText("Request metrics: Available")).not.toBeInTheDocument()
    expect(screen.getByText("6 requests (from traces)")).toBeInTheDocument()

    const notice = screen.getByRole("status")
    expect(notice).toHaveTextContent(
      /Counts and latency are approximate and not extrapolated/i,
    )
    expect(
      within(notice).getByRole("link", { name: "OBI setup guide" }),
    ).toBeInTheDocument()
    expect(
      within(notice).getByRole("link", { name: "Configure SDK / Collector" }),
    ).toBeInTheDocument()
    expect(
      screen.queryByRole("region", { name: "Service setup guidance" }),
    ).not.toBeInTheDocument()

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    const coverageDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(coverageDetails).getByText("Server traces"),
    ).toBeInTheDocument()

    const guidance = screen.getByRole("region", {
      name: "Service setup guidance",
    })
    expect(guidance).toHaveTextContent("Add server-side HTTP server metrics")
    expect(guidance).toHaveTextContent(/Showing HTTP server from Server traces/i)
    expect(guidance).toHaveTextContent(/no http\.server\.request\.duration metric was found/i)
    expect(guidance).toHaveTextContent(/Counts from traces are approximate and not extrapolated/i)
    expect(guidance).toHaveTextContent(/use OBI for zero-code HTTP\/gRPC on Kubernetes/i)
    expect(
      within(guidance).getByRole("link", { name: "OBI setup guide" }),
    ).toBeInTheDocument()
  })

  it("keeps messaging span guidance specific to server-side messaging metrics", async () => {
    const user = userEvent.setup()
    const messagingSpansOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "ok",
        traces: true,
        logs: false,
        has_metrics: false,
        last_activity_at: WINDOW_END - 5000,
        issues: ["missing_logs"],
      },
      activities: [
        messagingActivity({
          provenance: {
            source: "spans",
            protocols: ["messaging"],
            metrics: [],
            sampling: "sampled",
            approximate: true,
            latency_unit: "s",
            source_latency_units: ["ms"],
            rate_source: "consumer_spans",
            error_source: "error.type/span.status_code",
            latency_source: "consumer_spans",
          },
          coverage: {
            status: "ok",
            source: "spans",
            operation_attrs: "complete",
            error_status: "complete",
            issues: [],
          },
        }),
      ],
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(messagingSpansOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText("Showing traces only"),
    ).toBeInTheDocument()
    expect(screen.queryByText("Consumer traces")).not.toBeInTheDocument()
    const notice = screen.getByRole("status")
    expect(notice).toHaveTextContent(/no messaging metrics were found/i)
    expect(
      within(notice).queryByRole("link", { name: "OBI setup guide" }),
    ).not.toBeInTheDocument()
    expect(
      within(notice).getByRole("link", { name: "Configure SDK / Collector" }),
    ).toBeInTheDocument()
    expect(
      screen.queryByRole("region", { name: "Service setup guidance" }),
    ).not.toBeInTheDocument()

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    const coverageDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(coverageDetails).getByText("Consumer traces"),
    ).toBeInTheDocument()

    const guidance = screen.getByRole("region", {
      name: "Service setup guidance",
    })
    expect(guidance).toHaveTextContent(
      "Add server-side Messaging consumer metrics",
    )
    expect(guidance).toHaveTextContent(/no messaging\.process\.duration metric was found/i)
    expect(guidance).toHaveTextContent(/OBI covers HTTP\/gRPC traffic only/i)
    expect(
      within(guidance).queryByRole("link", { name: "OBI setup guide" }),
    ).not.toBeInTheDocument()
    expect(
      within(guidance).getByRole("link", { name: "Configure SDK / Collector" }),
    ).toBeInTheDocument()
  })

  it("handles missing operation/error attrs with Unknown operation labels and dashes", async () => {
    const user = userEvent.setup()
    const partialOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "ok",
        traces: false,
        logs: false,
        has_metrics: true,
        last_activity_at: WINDOW_END - 1000,
        issues: ["missing_traces", "missing_logs"],
      },
      activities: [
        httpActivity({
          coverage: {
            status: "ok",
            source: "metrics",
            operation_attrs: "partial",
            error_status: "missing",
            issues: ["missing_operation_attrs", "missing_error_status"],
          },
          summary: {
            ...baseSummary,
            count: 11,
            rate: 11 / 60,
            error_count: null,
            error_rate: null,
            client_error_count: null,
            client_error_rate: null,
          },
          operations: [
            operation({
              count: 1,
              rate: 0.02,
              latency_p50: 0.015,
              latency_p90: 0.019,
              latency_p99: 0.0199,
            }),
          ],
        }),
      ],
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(partialOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText("Error status unavailable"),
    ).toBeInTheDocument()
    expect(screen.queryByRole("status")).not.toBeInTheDocument()
    expect(
      screen.getByText(
        /Some operations are missing method, route, destination, or span name details/i,
      ),
    ).toBeInTheDocument()
    expect(
      screen.getByText(
        /Error status is not reported, so error metrics are hidden/i,
      ),
    ).toBeInTheDocument()
    expect(
      screen.getAllByRole("link", { name: "Configure SDK / Collector" }),
    ).toHaveLength(2)
    expect(
      screen.queryByText(
        /Some operations are missing HTTP method\/route, RPC service\/method/i,
      ),
    ).not.toBeInTheDocument()
    expect(
      screen.queryByText(/Some operations are missing error status attributes/i),
    ).not.toBeInTheDocument()
    expect(screen.queryByText("Operation attrs: partial")).not.toBeInTheDocument()
    expect(screen.queryByText("Error status: missing")).not.toBeInTheDocument()
    expect(screen.getByText("Unknown operation")).toBeInTheDocument()
    const unknownRow = screen.getByRole("row", { name: /Unknown operation/ })
    expect(
      within(unknownRow).getByText("Operation filter unavailable"),
    ).toBeInTheDocument()
    expect(
      within(unknownRow).queryByRole("link", { name: "Traces" }),
    ).not.toBeInTheDocument()
    expect(
      within(unknownRow).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    // Missing error values render as dashes, never a fabricated 0.00%.
    expect(screen.queryByText("0.00%")).not.toBeInTheDocument()

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    const coverageDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(coverageDetails).getByText("Operation attrs:").closest("div"),
    ).toHaveTextContent(/Operation attrs:\s*partial/)
    expect(
      within(coverageDetails).getByText("Error status:").closest("div"),
    ).toHaveTextContent(/Error status:\s*missing/)
    expect(
      within(coverageDetails).getByText(
        /Some operations are missing HTTP method\/route, RPC service\/method, messaging destination, or span name/i,
      ),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).getByText(
        /Partial identities keep the fields that are available/i,
      ),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).getByText(
        /Some operations are missing error status attributes/i,
      ),
    ).toBeInTheDocument()
  })

  it("hides error figures when error status coverage is partial", async () => {
    const user = userEvent.setup()
    const partialStatusOverview: ServiceOverview = {
      ...okOverview,
      activities: [
        httpActivity({
          coverage: {
            status: "ok",
            source: "metrics",
            operation_attrs: "complete",
            error_status: "partial",
            issues: ["missing_error_status"],
          },
          summary: {
            ...baseSummary,
            count: 100,
            rate: 100 / 3600,
            error_count: null,
            error_rate: null,
            client_error_count: null,
            client_error_rate: null,
          },
          operations: [
            httpOperation({
              count: 100,
              rate: 100 / 3600,
              error_count: null,
              error_rate: null,
              client_error_count: null,
              client_error_rate: null,
            }),
          ],
        }),
      ],
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(partialStatusOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText("Error status incomplete"),
    ).toBeInTheDocument()
    expect(screen.queryByRole("status")).not.toBeInTheDocument()
    expect(
      screen.getByText(
        /Some operations do not report error status, so error rate is hidden/i,
      ),
    ).toBeInTheDocument()
    expect(
      screen.getAllByRole("link", { name: "Configure SDK / Collector" }),
    ).toHaveLength(1)
    expect(
      screen.queryByText("Error status coverage incomplete"),
    ).not.toBeInTheDocument()
    expect(
      screen.queryByText(/Some operations are missing error status attributes/i),
    ).not.toBeInTheDocument()
    expect(screen.queryByText("2.00%")).not.toBeInTheDocument()
    const row = screen.getByRole("row", { name: /GET \/api\/items/ })
    expect(within(row).queryByText("2.00%")).not.toBeInTheDocument()
    expect(within(row).getAllByText("—").length).toBeGreaterThanOrEqual(2)

    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    const coverageDetails = screen.getByRole("region", {
      name: "Telemetry coverage details",
    })
    expect(
      within(coverageDetails).getByText("Activity available"),
    ).toBeInTheDocument()
    expect(
      within(coverageDetails).queryByText("Complete"),
    ).not.toBeInTheDocument()
    expect(
      within(coverageDetails).getByText("Error status:").closest("div"),
    ).toHaveTextContent(/Error status:\s*partial/)
    expect(
      within(coverageDetails).getByText(
        /Some operations are missing error status attributes; error count and rate are hidden because partial coverage would undercount failures/i,
      ),
    ).toBeInTheDocument()
  })

  it("uses resolved absolute window bounds for the latest-trace drilldown", async () => {
    inertiaState.url = "https://localhost/services/edge?from=now-15m&to=now"

    renderServiceDetail()

    const traceLink = await screen.findByRole("link", {
      name: /open latest trace/i,
    })
    expect(traceLink).toHaveAttribute(
      "href",
      `/trace/abcdef123456?from=${encodeURIComponent(new Date(WINDOW_START).toISOString())}&to=${encodeURIComponent(new Date(WINDOW_END).toISOString())}`,
    )
    expect(traceLink.getAttribute("href")).not.toContain("now-15m")
  })

  it("shows an error when the overview request fails", async () => {
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json({ error: "service_not_found" }, { status: 404 }),
      ),
    )

    renderServiceDetail()

    expect(await screen.findByText("Service not found")).toBeInTheDocument()
  })
})
