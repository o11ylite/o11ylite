import { render, screen, waitFor, within } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { http, HttpResponse } from "msw"
import { setupServer } from "msw/node"
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest"
import * as React from "react"

import type {
  ServiceOverviewSummary,
  ServiceProvenance,
  ServiceRedDefinitions,
  ServiceSummaryEntry,
  ServicesSummaryResponse,
} from "@/types"

const NOW_MS = Date.now()
const EDGE_LAST_SEEN = NOW_MS - 30_000
const ORDERS_LAST_SEEN = NOW_MS - 60_000
const SPAN_LAST_SEEN = NOW_MS - 90_000
const TRACES_LAST_SEEN = NOW_MS - 120_000
const STALE_LAST_SEEN = NOW_MS - 3_600_000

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

const httpMetricsProvenance: ServiceProvenance = {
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
  protocols: ["http"],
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

const mockServices: ServiceSummaryEntry[] = [
  {
    name: "edge",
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
    provenance: httpMetricsProvenance,
    coverage: {
      status: "ok",
      source: "metrics",
      traces: true,
      logs: false,
      has_metrics: true,
      operation_attrs: "complete",
      error_status: "complete",
      last_activity_at: EDGE_LAST_SEEN,
      issues: ["missing_logs"],
    },
    last_telemetry_at: EDGE_LAST_SEEN,
  },
  {
    name: "orders-api",
    summary: {
      requests: 100,
      request_rate: 0.0278,
      error_count: null,
      error_rate: null,
      client_error_count: null,
      client_error_rate: null,
      latency_p50: 0.01,
      latency_p90: 0.02,
      latency_p99: 0.03,
      latency_unit: "s",
    },
    provenance: httpMetricsProvenance,
    coverage: {
      status: "ok",
      source: "metrics",
      traces: false,
      logs: true,
      has_metrics: true,
      operation_attrs: "complete",
      error_status: "partial",
      last_activity_at: ORDERS_LAST_SEEN,
      issues: ["missing_error_status", "missing_traces"],
    },
    last_telemetry_at: ORDERS_LAST_SEEN,
  },
  {
    name: "span-only",
    summary: {
      requests: 6,
      request_rate: 0.1,
      error_count: 3,
      error_rate: 0.5,
      client_error_count: 1,
      client_error_rate: 1 / 6,
      latency_p50: 0.035,
      latency_p90: 0.055,
      latency_p99: 0.0595,
      latency_unit: "s",
    },
    provenance: spansProvenance,
    coverage: {
      status: "ok",
      source: "spans",
      traces: true,
      logs: false,
      has_metrics: false,
      operation_attrs: "complete",
      error_status: "complete",
      last_activity_at: SPAN_LAST_SEEN,
      issues: ["missing_logs"],
    },
    last_telemetry_at: SPAN_LAST_SEEN,
  },
  {
    name: "traces-only",
    summary: emptySummary,
    provenance: noSourceProvenance,
    coverage: {
      status: "missing_server_metric",
      source: null,
      traces: true,
      logs: false,
      has_metrics: false,
      operation_attrs: null,
      error_status: null,
      last_activity_at: TRACES_LAST_SEEN,
      issues: ["missing_server_metric", "missing_logs"],
    },
    last_telemetry_at: TRACES_LAST_SEEN,
  },
  {
    name: "stale-service",
    summary: emptySummary,
    provenance: noSourceProvenance,
    coverage: {
      status: "stale",
      source: null,
      traces: false,
      logs: false,
      has_metrics: false,
      operation_attrs: null,
      error_status: null,
      last_activity_at: STALE_LAST_SEEN,
      issues: ["stale", "missing_traces", "missing_logs"],
    },
    last_telemetry_at: STALE_LAST_SEEN,
  },
  {
    name: "catalog-only",
    summary: emptySummary,
    provenance: noSourceProvenance,
    coverage: {
      status: "no_data",
      source: null,
      traces: false,
      logs: false,
      has_metrics: false,
      operation_attrs: null,
      error_status: null,
      last_activity_at: null,
      issues: ["no_data", "missing_traces", "missing_logs"],
    },
    last_telemetry_at: null,
  },
]

const mockSummaryResponse: ServicesSummaryResponse = {
  window: {
    start_ms: NOW_MS - 3_600_000,
    end_ms: NOW_MS,
  },
  definitions,
  services: mockServices,
}

let lastRequestUrl: URL | null = null

const server = setupServer(
  http.get("/api/services/summary", ({ request }) => {
    lastRequestUrl = new URL(request.url)
    return HttpResponse.json(mockSummaryResponse)
  }),
)

beforeAll(() => server.listen())
afterEach(() => {
  server.resetHandlers()
  window.localStorage.clear()
  mockRouterPush.mockClear()
  mockRouterVisit.mockClear()
  lastRequestUrl = null
  inertiaState.url = "https://localhost/services?from=now-1h&to=now"
})
afterAll(() => server.close())

const { inertiaState, mockRouterPush, mockRouterVisit } = vi.hoisted(() => ({
  inertiaState: { url: "https://localhost/services?from=now-1h&to=now" },
  mockRouterPush: vi.fn(),
  mockRouterVisit: vi.fn(),
}))

vi.mock("@inertiajs/react", () => ({
  usePage: () => ({ url: inertiaState.url, props: {} }),
  router: {
    push: mockRouterPush,
    visit: mockRouterVisit,
    on: vi.fn(),
  },
  Link: ({
    children,
    href,
    ...rest
  }: {
    children: React.ReactNode
    href: string
  } & Record<string, unknown>) => React.createElement("a", { href, ...rest }, children),
}))

const { default: Services } = await import("./Services")

function renderServices() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  })
  return render(
    <QueryClientProvider client={queryClient}>
      <Services />
    </QueryClientProvider>,
  )
}

function rowServiceNames(): string[] {
  const table = screen.getByRole("table")
  return Array.from(table.querySelectorAll("tbody tr")).map(
    (row) => within(row as HTMLElement).getByRole("link").textContent ?? "",
  )
}

describe("Services page", () => {
  it("renders RED summaries, coverage states, and time-range-scoped links", async () => {
    renderServices()

    expect(await screen.findByRole("link", { name: "edge" })).toBeInTheDocument()

    // The page reuses the shared time range selector and resolves it for the API.
    expect(screen.getByRole("button", { name: "Last 1 hour" })).toBeInTheDocument()
    await waitFor(() => {
      expect(lastRequestUrl).not.toBeNull()
    })
    const start = Number(lastRequestUrl!.searchParams.get("start"))
    const end = Number(lastRequestUrl!.searchParams.get("end"))
    expect(Number.isFinite(start)).toBe(true)
    expect(Number.isFinite(end)).toBe(true)
    expect(end - start).toBe(3_600_000)

    const edgeLink = screen.getByRole("link", { name: "edge" })
    const edgeUrl = new URL(edgeLink.getAttribute("href")!, "https://localhost")
    expect(edgeUrl.pathname).toBe("/services/edge")
    expect(edgeUrl.searchParams.get("from")).toBe("now-1h")
    expect(edgeUrl.searchParams.get("to")).toBe("now")

    for (const header of [
      "Service",
      "Request rate",
      "Error rate",
      "Latency p99",
      "Coverage",
      "Last seen",
    ]) {
      expect(screen.getByRole("button", { name: header })).toBeInTheDocument()
    }

    expect(screen.getAllByText("1.45 req/s").length).toBeGreaterThan(0)
    expect(screen.getByText("87 requests")).toBeInTheDocument()
    expect(screen.getAllByText("0 failed requests").length).toBeGreaterThan(0)
    expect(screen.getAllByText("4.95 ms").length).toBeGreaterThan(0)
    expect(screen.getByTitle(new Date(EDGE_LAST_SEEN).toLocaleString())).toBeInTheDocument()
    expect(screen.getAllByText("Request metrics").length).toBeGreaterThan(0)

    // Missing logs are called out without hiding available request metrics.
    expect(screen.getByText("no logs")).toBeInTheDocument()

    // Partial error-status coverage hides potentially undercounted error figures.
    expect(screen.getAllByText("Error status coverage incomplete").length).toBeGreaterThan(0)
    expect(screen.queryByText("2.00%")).not.toBeInTheDocument()

    // Server-span fallback is labelled as sampled/approximate, and misses stay explicit.
    expect(screen.getByText("Server spans (sampled)")).toBeInTheDocument()
    expect(screen.getByText(/sampled · approximate/)).toBeInTheDocument()
    expect(screen.getByText("6 requests (sampled)")).toBeInTheDocument()
    expect(screen.getAllByText("50.00%").length).toBeGreaterThan(0)
    expect(screen.getByText("Traces only")).toBeInTheDocument()
    expect(screen.getByText("No request metric or server span")).toBeInTheDocument()
    expect(screen.getByText("Stale")).toBeInTheDocument()
    expect(screen.getByText("No data")).toBeInTheDocument()
    expect(screen.getAllByText("—").length).toBeGreaterThan(0)
  })

  it("opens reusable RED definitions from the table headers", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    await user.click(screen.getByRole("button", { name: "Error rate definition" }))

    expect(
      await screen.findByText(/HTTP 4xx responses are client errors and are excluded/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Application error logs and exceptions are not included/i),
    ).toBeInTheDocument()
  })

  it("filters services by search and shows a no-match state", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    const search = screen.getByRole("textbox", { name: "Search services" })
    await user.type(search, "traces")

    expect(screen.getByText("1 of 6 services")).toBeInTheDocument()
    expect(screen.getByRole("link", { name: "traces-only" })).toBeInTheDocument()
    expect(screen.queryByRole("link", { name: "edge" })).not.toBeInTheDocument()

    await user.clear(search)
    await user.type(search, "does-not-exist")
    expect(screen.getByText("No services match your search.")).toBeInTheDocument()
  })

  it("sorts services by request rate and toggles direction", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    expect(rowServiceNames()).toEqual([
      "catalog-only",
      "edge",
      "orders-api",
      "span-only",
      "stale-service",
      "traces-only",
    ])

    await user.click(screen.getByRole("button", { name: "Request rate" }))
    expect(rowServiceNames()).toEqual([
      "orders-api",
      "span-only",
      "edge",
      "catalog-only",
      "stale-service",
      "traces-only",
    ])

    await user.click(screen.getByRole("button", { name: "Request rate" }))
    expect(rowServiceNames()).toEqual([
      "edge",
      "span-only",
      "orders-api",
      "catalog-only",
      "stale-service",
      "traces-only",
    ])
  })

  it("navigates when a service row is clicked", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    await user.click(screen.getAllByText("1.45 req/s")[0])

    expect(mockRouterVisit).toHaveBeenCalledWith(
      "/services/edge?from=now-1h&to=now",
    )
  })

  it("preserves the live refresh flag when opening a service", async () => {
    const user = userEvent.setup()
    inertiaState.url = "https://localhost/services?from=now-5m&to=now&live=true"
    renderServices()

    const edgeLink = await screen.findByRole("link", { name: "edge" })
    const edgeUrl = new URL(edgeLink.getAttribute("href")!, "https://localhost")
    expect(edgeUrl.searchParams.get("live")).toBe("true")

    await user.click(screen.getAllByText("1.45 req/s")[0])
    expect(mockRouterVisit).toHaveBeenCalledWith(
      "/services/edge?from=now-5m&to=now&live=true",
    )
  })

  it("shows loading, empty, and error states", async () => {
    let resolveSummary: (() => void) | null = null
    server.use(
      http.get(
        "/api/services/summary",
        () =>
          new Promise((resolve) => {
            resolveSummary = () => resolve(HttpResponse.json(mockSummaryResponse))
          }),
      ),
    )

    const { unmount } = renderServices()
    expect(screen.getByLabelText("Loading services")).toBeInTheDocument()
    await waitFor(() => {
      expect(resolveSummary).not.toBeNull()
    })
    resolveSummary!()
    expect(await screen.findByRole("link", { name: "edge" })).toBeInTheDocument()
    unmount()

    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: [] }),
      ),
    )
    const empty = renderServices()
    expect(await screen.findByText(/no services discovered yet/i)).toBeInTheDocument()
    empty.unmount()

    server.use(
      http.get("/api/services/summary", () => new HttpResponse(null, { status: 500 })),
    )
    renderServices()
    expect(
      await screen.findByText("Failed to fetch services summary"),
    ).toBeInTheDocument()
  })
})
