import { render, screen, waitFor, within } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { http, HttpResponse } from "msw"
import { setupServer } from "msw/node"
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest"
import * as React from "react"

import type { ServiceOverviewSummary, ServiceSummaryEntry, ServicesSummaryResponse } from "@/types"

const NOW_MS = Date.now()
const EDGE_LAST_SEEN = NOW_MS - 30_000
const ORDERS_LAST_SEEN = NOW_MS - 60_000
const TRACES_LAST_SEEN = NOW_MS - 120_000
const STALE_LAST_SEEN = NOW_MS - 3_600_000

const emptySummary: ServiceOverviewSummary = {
  requests: null,
  request_rate: null,
  error_5xx_count: null,
  error_5xx_ratio: null,
  latency_p50: null,
  latency_p90: null,
  latency_p99: null,
  latency_unit: "s",
}

const mockServices: ServiceSummaryEntry[] = [
  {
    name: "edge",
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
    coverage: {
      status: "ok",
      server_metric: true,
      traces: true,
      logs: false,
      has_metrics: true,
      route_attrs: "complete",
      status_codes: "complete",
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
      error_5xx_count: 2,
      error_5xx_ratio: 0.02,
      latency_p50: 0.01,
      latency_p90: 0.02,
      latency_p99: 0.03,
      latency_unit: "s",
    },
    coverage: {
      status: "ok",
      server_metric: true,
      traces: false,
      logs: true,
      has_metrics: true,
      route_attrs: "complete",
      status_codes: "partial",
      last_activity_at: ORDERS_LAST_SEEN,
      issues: ["missing_status_codes", "missing_traces"],
    },
    last_telemetry_at: ORDERS_LAST_SEEN,
  },
  {
    name: "traces-only",
    summary: emptySummary,
    coverage: {
      status: "missing_server_metric",
      server_metric: false,
      traces: true,
      logs: false,
      has_metrics: false,
      route_attrs: null,
      status_codes: null,
      last_activity_at: TRACES_LAST_SEEN,
      issues: ["missing_server_metric", "missing_logs"],
    },
    last_telemetry_at: TRACES_LAST_SEEN,
  },
  {
    name: "stale-service",
    summary: emptySummary,
    coverage: {
      status: "stale",
      server_metric: false,
      traces: false,
      logs: false,
      has_metrics: false,
      route_attrs: null,
      status_codes: null,
      last_activity_at: STALE_LAST_SEEN,
      issues: ["stale", "missing_traces", "missing_logs"],
    },
    last_telemetry_at: STALE_LAST_SEEN,
  },
  {
    name: "catalog-only",
    summary: emptySummary,
    coverage: {
      status: "no_data",
      server_metric: false,
      traces: false,
      logs: false,
      has_metrics: false,
      route_attrs: null,
      status_codes: null,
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
  it("renders enriched summaries, coverage states, and time-range-scoped links", async () => {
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

    for (const header of ["Service", "Request rate", "5xx ratio", "p99", "Coverage", "Last seen"]) {
      expect(screen.getByRole("button", { name: header })).toBeInTheDocument()
    }

    expect(screen.getByText("1.45 req/s")).toBeInTheDocument()
    expect(screen.getByText("87 requests")).toBeInTheDocument()
    expect(screen.getAllByText("4.95 ms").length).toBeGreaterThan(0)
    expect(screen.getByTitle(new Date(EDGE_LAST_SEEN).toLocaleString())).toBeInTheDocument()

    // Missing logs are called out without hiding the available HTTP metrics.
    expect(screen.getByText("no logs")).toBeInTheDocument()

    // Partial status-code coverage hides potentially undercounted 5xx figures.
    expect(screen.getAllByText("Status codes incomplete").length).toBeGreaterThan(0)
    expect(screen.queryByText("2.00%")).not.toBeInTheDocument()

    // Telemetry-only, stale, and no-data services are explicitly labelled.
    expect(screen.getByText("Traces only")).toBeInTheDocument()
    expect(screen.getByText("No HTTP server metric")).toBeInTheDocument()
    expect(screen.getByText("Stale")).toBeInTheDocument()
    expect(screen.getByText("No data")).toBeInTheDocument()
    expect(screen.getAllByText("—").length).toBeGreaterThan(0)
  })

  it("filters services by search and shows a no-match state", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    const search = screen.getByRole("textbox", { name: "Search services" })
    await user.type(search, "traces")

    expect(screen.getByText("1 of 5 services")).toBeInTheDocument()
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
      "stale-service",
      "traces-only",
    ])

    await user.click(screen.getByRole("button", { name: "Request rate" }))
    expect(rowServiceNames()).toEqual([
      "orders-api",
      "edge",
      "catalog-only",
      "stale-service",
      "traces-only",
    ])

    await user.click(screen.getByRole("button", { name: "Request rate" }))
    expect(rowServiceNames()).toEqual([
      "edge",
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
    await user.click(screen.getByText("1.45 req/s"))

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

    await user.click(screen.getByText("1.45 req/s"))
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
        HttpResponse.json({ window: mockSummaryResponse.window, services: [] }),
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
