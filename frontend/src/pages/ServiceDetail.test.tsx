import { render, screen, waitFor, within } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { http, HttpResponse } from "msw"
import { setupServer } from "msw/node"
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest"
import * as React from "react"

import { urlSafeDecode } from "@/lib/url-codec"
import type {
  QueryBuilderState,
  ServiceOverview,
  ServiceOverviewSummary,
  ServiceProvenance,
  ServiceRedDefinitions,
} from "@/types"

const FIXED_FROM = "2024-01-01T00:00:00.000Z"
const FIXED_TO = "2024-01-01T01:00:00.000Z"
const WINDOW_START = Date.parse(FIXED_FROM)
const WINDOW_END = Date.parse(FIXED_TO)

const definitions: ServiceRedDefinitions = {
  request: {
    name: "Request rate",
    definition:
      "One count per inbound server request or operation. Protocol server metrics are preferred; server spans are used only when no supported server metrics exist. Client spans are excluded.",
    source_priority: ["protocol_server_metrics", "server_spans"],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed server requests. HTTP 5xx responses and non-OK RPC/gRPC statuses count as errors; HTTP 4xx responses are client errors and are excluded from Error rate. Application errors from logs or exceptions are not included.",
    rules: [],
    span_fallback_rule:
      "HTTP/RPC server spans use their protocol status attribute when present; otherwise span.status_code = ERROR counts as a failed request.",
    client_errors_excluded: true,
    application_errors_included: false,
  },
  latency: {
    name: "Request latency",
    definition:
      "Server-side request latency from the same source as request rate. Client latency is excluded.",
    unit: "s",
    quantiles: ["p50", "p90", "p99"],
    source_priority: ["protocol_server_metrics", "server_spans"],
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
  request_source: "http.server.request.duration",
  error_source: "http.response.status_code",
  latency_source: "http.server.request.duration",
}

const spansProvenance: ServiceProvenance = {
  source: "spans",
  protocols: ["http", "rpc", "span"],
  metrics: [],
  sampling: "sampled",
  approximate: true,
  latency_unit: "s",
  source_latency_units: ["ms"],
  request_source: "server_spans",
  error_source: "server_span_status",
  latency_source: "server_spans",
}

const noSourceProvenance: ServiceProvenance = {
  source: null,
  protocols: [],
  metrics: [],
  sampling: "unknown",
  approximate: false,
  latency_unit: "s",
  source_latency_units: [],
  request_source: null,
  error_source: null,
  latency_source: null,
}

const emptySummary: ServiceOverviewSummary = {
  requests: null,
  request_rate: null,
  error_count: null,
  error_rate: null,
  client_error_count: null,
  client_error_rate: null,
  latency_p50: null,
  latency_p90: null,
  latency_p99: null,
  latency_unit: "s",
}

const okOverview: ServiceOverview = {
  service: "edge",
  window: {
    start_ms: WINDOW_START,
    end_ms: WINDOW_END,
    bucket_ms: 60000,
  },
  definitions,
  provenance: httpProvenance,
  coverage: {
    status: "ok",
    source: "metrics",
    traces: true,
    logs: true,
    has_metrics: true,
    operation_attrs: "complete",
    error_status: "complete",
    last_activity_at: WINDOW_END - 1000,
    issues: [],
  },
  summary: {
    requests: 87,
    request_rate: 1.45,
    error_count: 0,
    error_rate: 0,
    client_error_count: 0,
    client_error_rate: 0,
    latency_p50: 0.0025,
    latency_p90: 0.0045,
    latency_p99: 0.00495,
    latency_unit: "s",
  },
  series: [
    {
      timestamp: WINDOW_START,
      requests: 87,
      request_rate: 1.45,
      error_count: 0,
      error_rate: 0,
      client_error_count: 0,
      client_error_rate: 0,
      latency_p50: 0.0025,
      latency_p90: 0.0045,
      latency_p99: 0.00495,
    },
  ],
  operations: [
    {
      protocol: "http",
      operation: "GET /api/items",
      http_method: "GET",
      http_route: "/api/items",
      rpc_service: null,
      rpc_method: null,
      span_name: null,
      requests: 29,
      request_rate: 0.48,
      error_count: 0,
      error_rate: 0,
      client_error_count: 0,
      client_error_rate: 0,
      latency_p50: 0.0025,
      latency_p90: 0.0045,
      latency_p99: 0.00495,
    },
  ],
  latest_trace: {
    trace_id: "abcdef123456",
    timestamp: WINDOW_END - 2000,
  },
}

const server = setupServer(
  http.get("/api/services/:service/overview", () =>
    HttpResponse.json(okOverview),
  ),
)

const inertiaState = {
  url: `https://localhost/services/edge?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}`,
}

beforeAll(() => server.listen())
afterEach(() => {
  server.resetHandlers()
  window.localStorage.clear()
  inertiaState.url = `https://localhost/services/edge?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}`
})
afterAll(() => server.close())

vi.mock("@inertiajs/react", () => ({
  usePage: () => ({
    url: inertiaState.url,
    props: { service_name: "edge" },
  }),
  router: {
    push: vi.fn(),
    on: vi.fn(),
  },
  Link: ({ children, href }: { children: React.ReactNode; href: string }) =>
    React.createElement("a", { href }, children),
}))

const { default: ServiceDetail } = await import("./ServiceDetail")

function renderServiceDetail() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  })
  return render(
    <QueryClientProvider client={queryClient}>
      <ServiceDetail />
    </QueryClientProvider>,
  )
}

function decodeExploreHref(href: string): QueryBuilderState {
  const url = new URL(href, "https://localhost")
  expect(url.pathname).toBe("/explore")
  expect(url.searchParams.get("from")).toBe(FIXED_FROM)
  expect(url.searchParams.get("to")).toBe(FIXED_TO)
  return urlSafeDecode<QueryBuilderState>(url.searchParams.get("q") ?? "")
}

describe("ServiceDetail page", () => {
  it("renders RED KPIs, operations, definitions, and drilldown links", async () => {
    const user = userEvent.setup()
    let requestedUrl: URL | null = null
    server.use(
      http.get("/api/services/:service/overview", ({ request }) => {
        requestedUrl = new URL(request.url)
        return HttpResponse.json(okOverview)
      }),
    )

    renderServiceDetail()

    expect(await screen.findByText("1.45 req/s")).toBeInTheDocument()
    expect(screen.getByText("87 requests")).toBeInTheDocument()
    expect(screen.getByText("0 failed requests")).toBeInTheDocument()
    expect(screen.getByText("0 client errors excluded")).toBeInTheDocument()
    expect(screen.getAllByText("0.00%").length).toBeGreaterThan(0)
    expect(screen.getAllByText("2.5 ms").length).toBeGreaterThan(0)
    expect(screen.getAllByText("Latency p50").length).toBeGreaterThan(0)
    expect(screen.getAllByText("Latency p90").length).toBeGreaterThan(0)
    expect(screen.getAllByText("Latency p99").length).toBeGreaterThan(0)
    expect(screen.getByRole("heading", { name: "edge" })).toBeInTheDocument()
    expect(screen.getByText("Request latency quantiles over time")).toBeInTheDocument()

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
      expect(screen.getByRole("columnheader", { name: new RegExp(header) })).toBeInTheDocument()
    }

    await user.click(
      screen.getAllByRole("button", { name: "Error rate definition" })[0],
    )
    expect(
      await screen.findByText(/HTTP 4xx responses are client errors and are excluded/i),
    ).toBeInTheDocument()
    expect(screen.getByText(/Error status source: http\.response\.status_code/i)).toBeInTheDocument()

    await waitFor(() => {
      expect(requestedUrl).not.toBeNull()
    })
    expect(requestedUrl!.searchParams.get("start")).toBe(String(WINDOW_START))
    expect(requestedUrl!.searchParams.get("end")).toBe(String(WINDOW_END))

    const row = screen.getByRole("row", { name: /GET \/api\/items/ })
    expect(within(row).getByText("29")).toBeInTheDocument()
    expect(within(row).getByText("HTTP")).toBeInTheDocument()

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
    expect(logsState.filters?.[0]).toEqual({
      field: "meta.signal_type",
      op: "=",
      value: "log",
    })

    expect(screen.getByRole("link", { name: /open latest trace/i })).toHaveAttribute(
      "href",
      `/trace/abcdef123456?from=${encodeURIComponent(FIXED_FROM)}&to=${encodeURIComponent(FIXED_TO)}`,
    )
  })

  it("renders RPC and span operations with generalized drilldowns", async () => {
    const multiProtocolOverview: ServiceOverview = {
      ...okOverview,
      definitions,
      provenance: spansProvenance,
      coverage: {
        ...okOverview.coverage,
        source: "spans",
      },
      summary: {
        ...okOverview.summary,
        requests: 3,
        request_rate: 0.05,
        error_count: 1,
        error_rate: 1 / 3,
        client_error_count: 1,
        client_error_rate: 1 / 3,
      },
      operations: [
        {
          ...okOverview.operations[0],
          protocol: "rpc",
          operation: "orders.OrderService/GetOrder",
          http_method: null,
          http_route: null,
          rpc_service: "orders.OrderService",
          rpc_method: "GetOrder",
          requests: 2,
          error_count: 1,
          error_rate: 0.5,
          client_error_count: null,
          client_error_rate: null,
        },
        {
          ...okOverview.operations[0],
          protocol: "span",
          operation: "background-job",
          http_method: null,
          http_route: null,
          span_name: "background-job",
          requests: 1,
          error_count: 0,
          error_rate: 0,
          client_error_count: null,
          client_error_rate: null,
        },
      ],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(multiProtocolOverview),
      ),
    )

    renderServiceDetail()

    expect(await screen.findByText("3 requests (sampled)")).toBeInTheDocument()
    expect(
      screen.getByRole("columnheader", { name: "Requests (sampled)" }),
    ).toBeInTheDocument()
    expect(
      screen.getByText(
        "Source: Server spans (sampled, approximate; counts are not extrapolated) · Protocols: HTTP, RPC/gRPC, Span · Source latency units: ms",
      ),
    ).toBeInTheDocument()
    expect(screen.getByText("Server spans (sampled): Available")).toBeInTheDocument()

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
    const rpcLogs = decodeExploreHref(
      within(rpcRow).getByRole("link", { name: "Logs" }).getAttribute("href")!,
    )
    expect(rpcLogs.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "log" },
      { field: "attr.rpc.service", op: "=", value: "orders.OrderService" },
      { field: "attr.rpc.method", op: "=", value: "GetOrder" },
    ])

    const spanRow = screen.getByRole("row", { name: /background-job/ })
    expect(within(spanRow).getByText("Span")).toBeInTheDocument()
    const spanTraces = decodeExploreHref(
      within(spanRow).getByRole("link", { name: "Traces" }).getAttribute("href")!,
    )
    expect(spanTraces.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
      { field: "span.kind", op: "=", value: "server" },
      { field: "name", op: "=", value: "background-job" },
    ])
    expect(
      within(spanRow).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    expect(within(spanRow).getByText("Logs unavailable")).toBeInTheDocument()
  })

  it("shows missing request source without fake zero KPIs", async () => {
    const missingServerMetric: ServiceOverview = {
      ...okOverview,
      provenance: noSourceProvenance,
      coverage: {
        status: "missing_server_metric",
        source: null,
        traces: false,
        logs: false,
        operation_attrs: null,
        error_status: null,
        last_activity_at: WINDOW_END - 5000,
        issues: ["missing_server_metric", "missing_traces", "missing_logs"],
      },
      summary: emptySummary,
      series: [],
      operations: [],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(missingServerMetric),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText(
        /no supported server request metric or server span/i,
      ),
    ).toBeInTheDocument()
    expect(screen.getByText("Request metrics: Missing")).toBeInTheDocument()
    expect(screen.getByText("Traces: Missing")).toBeInTheDocument()
    expect(screen.getByText("Logs: Missing")).toBeInTheDocument()
    expect(screen.getByText("Source: No request source")).toBeInTheDocument()
    expect(screen.queryByText("Request rate")).not.toBeInTheDocument()
    expect(screen.queryByText("0.00%")).not.toBeInTheDocument()
    expect(screen.getByRole("link", { name: /browse traces/i })).toBeInTheDocument()
    expect(screen.getByRole("link", { name: /browse logs/i })).toBeInTheDocument()
  })

  it("shows stale state with last activity and no fake KPIs", async () => {
    const staleOverview: ServiceOverview = {
      ...okOverview,
      provenance: noSourceProvenance,
      coverage: {
        status: "stale",
        source: null,
        traces: false,
        logs: false,
        operation_attrs: null,
        error_status: null,
        last_activity_at: WINDOW_START - 60_000,
        issues: ["stale", "missing_traces", "missing_logs"],
      },
      summary: emptySummary,
      series: [],
      operations: [],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(staleOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText(/no telemetry in this range\. last activity:/i),
    ).toBeInTheDocument()
    expect(screen.queryByText("Request rate")).not.toBeInTheDocument()
  })

  it("shows no_data state without fabricating metrics", async () => {
    const noDataOverview: ServiceOverview = {
      ...okOverview,
      provenance: noSourceProvenance,
      coverage: {
        status: "no_data",
        source: null,
        traces: false,
        logs: false,
        operation_attrs: null,
        error_status: null,
        last_activity_at: null,
        issues: ["no_data", "missing_traces", "missing_logs"],
      },
      summary: emptySummary,
      series: [],
      operations: [],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(noDataOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText("No telemetry for this service in the selected time range."),
    ).toBeInTheDocument()
    expect(screen.queryByText("Request rate")).not.toBeInTheDocument()
  })

  it("handles missing operation/error attrs with Unknown operation labels and dashes", async () => {
    const partialOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "ok",
        source: "metrics",
        traces: false,
        logs: false,
        operation_attrs: "partial",
        error_status: "missing",
        last_activity_at: WINDOW_END - 1000,
        issues: [
          "missing_operation_attrs",
          "missing_error_status",
          "missing_traces",
          "missing_logs",
        ],
      },
      summary: {
        ...okOverview.summary,
        requests: 11,
        error_count: null,
        error_rate: null,
        client_error_count: null,
        client_error_rate: null,
      },
      operations: [
        {
          protocol: "http",
          operation: null,
          http_method: null,
          http_route: null,
          rpc_service: null,
          rpc_method: null,
          span_name: null,
          requests: 1,
          request_rate: 0.02,
          error_count: null,
          error_rate: null,
          client_error_count: null,
          client_error_rate: null,
          latency_p50: 0.015,
          latency_p90: 0.019,
          latency_p99: 0.0199,
        },
      ],
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(partialOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText(
        /Some requests are missing HTTP method\/route, RPC service\/method, or span name/i,
      ),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Partial identities keep the fields that are available/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Some requests are missing error status attributes/i),
    ).toBeInTheDocument()
    expect(screen.getByText("Operation attrs: partial")).toBeInTheDocument()
    expect(screen.getByText("Error status: missing")).toBeInTheDocument()
    expect(screen.getByText("Error status unavailable")).toBeInTheDocument()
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
  })

  it("hides error figures when error status coverage is partial", async () => {
    const partialStatusOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        ...okOverview.coverage,
        error_status: "partial",
        issues: ["missing_error_status"],
      },
      summary: {
        ...okOverview.summary,
        requests: 100,
        error_count: null,
        error_rate: null,
        client_error_count: null,
        client_error_rate: null,
      },
      operations: [
        {
          ...okOverview.operations[0],
          requests: 100,
          error_count: null,
          error_rate: null,
          client_error_count: null,
          client_error_rate: null,
        },
      ],
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(partialStatusOverview),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText(/partial coverage would undercount failures/i),
    ).toBeInTheDocument()
    expect(screen.getAllByText("Error status coverage incomplete").length).toBe(1)
    expect(screen.queryByText("2.00%")).not.toBeInTheDocument()
    const row = screen.getByRole("row", { name: /GET \/api\/items/ })
    expect(within(row).queryByText("2.00%")).not.toBeInTheDocument()
    expect(within(row).getAllByText("—").length).toBeGreaterThanOrEqual(2)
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
