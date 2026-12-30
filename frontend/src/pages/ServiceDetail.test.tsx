import { render, screen, waitFor, within } from "@testing-library/react"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { http, HttpResponse } from "msw"
import { setupServer } from "msw/node"
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest"
import * as React from "react"

import { urlSafeDecode } from "@/lib/url-codec"
import type { QueryBuilderState, ServiceOverview } from "@/types"

const FIXED_FROM = "2024-01-01T00:00:00.000Z"
const FIXED_TO = "2024-01-01T01:00:00.000Z"
const WINDOW_START = Date.parse(FIXED_FROM)
const WINDOW_END = Date.parse(FIXED_TO)

const okOverview: ServiceOverview = {
  service: "edge",
  window: {
    start_ms: WINDOW_START,
    end_ms: WINDOW_END,
    bucket_ms: 60000,
  },
  metric: { name: "http.server.request.duration", unit: "s" },
  coverage: {
    status: "ok",
    server_metric: true,
    traces: true,
    logs: true,
    route_attrs: "complete",
    status_codes: "complete",
    last_activity_at: WINDOW_END - 1000,
    issues: [],
  },
  summary: {
    requests: 87,
    request_rate: 1.45,
    error_5xx_count: 0,
    error_5xx_ratio: 0,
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
      error_5xx_count: 0,
      error_5xx_ratio: 0,
      latency_p50: 0.0025,
      latency_p90: 0.0045,
      latency_p99: 0.00495,
    },
  ],
  endpoints: [
    {
      method: "GET",
      route: "/api/items",
      requests: 29,
      request_rate: 0.48,
      error_5xx_count: 0,
      error_5xx_ratio: 0,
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
  it("renders KPIs, endpoints, and service-scoped drilldown links", async () => {
    let requestedUrl: URL | null = null
    server.use(
      http.get("/api/services/:service/overview", ({ request }) => {
        requestedUrl = new URL(request.url)
        return HttpResponse.json(okOverview)
      }),
    )

    renderServiceDetail()

    expect(await screen.findByText("1.45 req/s")).toBeInTheDocument()
    expect(screen.getByText("87 requests in range")).toBeInTheDocument()
    expect(screen.getAllByText("0.00%").length).toBeGreaterThan(0)
    expect(screen.getAllByText("2.5 ms").length).toBeGreaterThan(0)
    expect(screen.getByRole("heading", { name: "edge" })).toBeInTheDocument()

    await waitFor(() => {
      expect(requestedUrl).not.toBeNull()
    })
    expect(requestedUrl!.searchParams.get("start")).toBe(String(WINDOW_START))
    expect(requestedUrl!.searchParams.get("end")).toBe(String(WINDOW_END))

    const row = screen.getByRole("row", { name: /GET \/api\/items/ })
    expect(within(row).getByText("29")).toBeInTheDocument()

    const tracesHref = within(row).getByRole("link", { name: "Traces" }).getAttribute("href")
    const tracesState = decodeExploreHref(tracesHref!)
    expect(tracesState.service).toBe("edge")
    expect(tracesState.filters).toEqual([
      { field: "meta.signal_type", op: "=", value: "span" },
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

  it("shows missing server metric without fake zero KPIs", async () => {
    const missingServerMetric: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "missing_server_metric",
        server_metric: false,
        traces: false,
        logs: false,
        route_attrs: null,
        status_codes: null,
        last_activity_at: WINDOW_END - 5000,
        issues: ["missing_server_metric", "missing_traces", "missing_logs"],
      },
      summary: {
        requests: null,
        request_rate: null,
        error_5xx_count: null,
        error_5xx_ratio: null,
        latency_p50: null,
        latency_p90: null,
        latency_p99: null,
        latency_unit: "s",
      },
      series: [],
      endpoints: [],
      latest_trace: null,
    }
    server.use(
      http.get("/api/services/:service/overview", () =>
        HttpResponse.json(missingServerMetric),
      ),
    )

    renderServiceDetail()

    expect(
      await screen.findByText(/no http\.server\.request\.duration metric/i),
    ).toBeInTheDocument()
    expect(screen.getByText("Server metric: Missing")).toBeInTheDocument()
    expect(screen.getByText("Traces: Missing")).toBeInTheDocument()
    expect(screen.getByText("Logs: Missing")).toBeInTheDocument()
    expect(screen.queryByText("Request rate")).not.toBeInTheDocument()
    expect(screen.queryByText("0.00%")).not.toBeInTheDocument()
    expect(screen.getByRole("link", { name: /browse traces/i })).toBeInTheDocument()
    expect(screen.getByRole("link", { name: /browse logs/i })).toBeInTheDocument()
  })

  it("shows stale state with last activity and no fake KPIs", async () => {
    const staleOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "stale",
        server_metric: false,
        traces: false,
        logs: false,
        route_attrs: null,
        status_codes: null,
        last_activity_at: WINDOW_START - 60_000,
        issues: ["stale", "missing_traces", "missing_logs"],
      },
      summary: {
        requests: null,
        request_rate: null,
        error_5xx_count: null,
        error_5xx_ratio: null,
        latency_p50: null,
        latency_p90: null,
        latency_p99: null,
        latency_unit: "s",
      },
      series: [],
      endpoints: [],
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
      coverage: {
        status: "no_data",
        server_metric: false,
        traces: false,
        logs: false,
        route_attrs: null,
        status_codes: null,
        last_activity_at: null,
        issues: ["no_data", "missing_traces", "missing_logs"],
      },
      summary: {
        requests: null,
        request_rate: null,
        error_5xx_count: null,
        error_5xx_ratio: null,
        latency_p50: null,
        latency_p90: null,
        latency_p99: null,
        latency_unit: "s",
      },
      series: [],
      endpoints: [],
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

  it("handles missing route/status attrs with Unknown endpoint labels and dashes", async () => {
    const partialOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        status: "ok",
        server_metric: true,
        traces: false,
        logs: false,
        route_attrs: "partial",
        status_codes: "missing",
        last_activity_at: WINDOW_END - 1000,
        issues: [
          "missing_route_attrs",
          "missing_status_codes",
          "missing_traces",
          "missing_logs",
        ],
      },
      summary: {
        ...okOverview.summary,
        requests: 11,
        error_5xx_count: null,
        error_5xx_ratio: null,
      },
      endpoints: [
        {
          method: null,
          route: null,
          requests: 1,
          request_rate: 0.02,
          error_5xx_count: null,
          error_5xx_ratio: null,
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
      await screen.findByText(/some series are missing http\.request\.method/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/some series are missing http\.response\.status_code/i),
    ).toBeInTheDocument()
    expect(screen.getByText("Route attrs: partial")).toBeInTheDocument()
    expect(screen.getByText("Status codes: missing")).toBeInTheDocument()
    expect(screen.getByText("Unknown method")).toBeInTheDocument()
    expect(screen.getByText("Unknown route")).toBeInTheDocument()
    const unknownRow = screen.getByRole("row", {
      name: /Unknown method Unknown route/,
    })
    expect(
      within(unknownRow).getByText("Endpoint filter unavailable"),
    ).toBeInTheDocument()
    expect(
      within(unknownRow).queryByRole("link", { name: "Traces" }),
    ).not.toBeInTheDocument()
    expect(
      within(unknownRow).queryByRole("link", { name: "Logs" }),
    ).not.toBeInTheDocument()
    // Missing 5xx values render as dashes, never a fabricated 0.00%.
    expect(screen.queryByText("0.00%")).not.toBeInTheDocument()
  })

  it("hides incomplete 5xx figures when status codes are partially covered", async () => {
    const partialStatusOverview: ServiceOverview = {
      ...okOverview,
      coverage: {
        ...okOverview.coverage,
        status_codes: "partial",
        issues: ["missing_status_codes"],
      },
      summary: {
        ...okOverview.summary,
        requests: 100,
        error_5xx_count: 2,
        error_5xx_ratio: 0.02,
      },
      endpoints: [
        {
          ...okOverview.endpoints[0],
          requests: 100,
          error_5xx_count: 2,
          error_5xx_ratio: 0.02,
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
      await screen.findByText(/partial status coverage would undercount failures/i),
    ).toBeInTheDocument()
    expect(screen.getAllByText("Status code coverage incomplete").length).toBe(1)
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
