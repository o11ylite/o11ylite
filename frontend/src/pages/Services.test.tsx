import {
  cleanup,
  fireEvent,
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

import {
  advanceTimers,
  flushPromises,
  flushUntil,
  settleQuery,
} from "@/test/timers"
import type {
  ServiceActivity,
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
const MIXED_LAST_SEEN = NOW_MS - 100_000
const TRACES_LAST_SEEN = NOW_MS - 120_000
const STALE_LAST_SEEN = NOW_MS - 3_600_000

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

const messagingDefinitions: ServiceRedDefinitions = {
  rate: {
    name: "Message rate",
    unit: "messages",
    definition:
      "One count per consumed/processed message operation. Producer/sent messages are excluded; activity kinds are never summed.",
    source_priority: [
      "messaging.process.duration",
      "messaging.client.operation.duration (process)",
    ],
  },
  error: {
    name: "Error rate",
    definition:
      "Failed consumer processing operations: error.type is set on the messaging metric or a consumer span has error.type or span.status_code = ERROR.",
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

const httpMetricsProvenance: ServiceProvenance = {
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

const spansProvenance: ServiceProvenance = {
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

const messagingMetricsProvenance: ServiceProvenance = {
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

function activity(overrides: Partial<ServiceActivity> = {}): ServiceActivity {
  return {
    kind: "http_server",
    label: "HTTP server",
    unit: "requests",
    rate_label: "Request rate",
    latency_label: "Request latency",
    definitions: httpDefinitions,
    provenance: httpMetricsProvenance,
    coverage: {
      status: "ok",
      source: "metrics",
      operation_attrs: "complete",
      error_status: "complete",
      issues: [],
    },
    summary: {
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
    },
    ...overrides,
  }
}

const emptySummary: ServiceOverviewSummary = {
  count: null,
  rate: null,
  error_count: null,
  error_rate: null,
  client_error_count: null,
  client_error_rate: null,
  latency_p50: null,
  latency_p90: null,
  latency_p99: null,
  latency_unit: "s",
}

const mockServices: ServiceSummaryEntry[] = [
  {
    name: "edge",
    activities: [activity()],
    type: "nginx",
    type_label: "nginx",
    type_source: "k8s",
    type_confidence: "high",
    coverage: {
      status: "ok",
      traces: true,
      logs: false,
      has_metrics: true,
      last_activity_at: EDGE_LAST_SEEN,
      issues: ["missing_logs"],
    },
    last_telemetry_at: EDGE_LAST_SEEN,
  },
  {
    name: "orders-api",
    activities: [
      activity({
        coverage: {
          status: "ok",
          source: "metrics",
          operation_attrs: "complete",
          error_status: "partial",
          issues: ["missing_error_status"],
        },
        summary: {
          ...emptySummary,
          count: 100,
          rate: 0.0278,
          latency_p50: 0.01,
          latency_p90: 0.02,
          latency_p99: 0.03,
        },
      }),
    ],
    type: "go",
    type_label: "Go",
    type_source: "otel_sdk",
    type_confidence: "high",
    coverage: {
      status: "ok",
      traces: false,
      logs: true,
      has_metrics: true,
      last_activity_at: ORDERS_LAST_SEEN,
      issues: ["missing_traces"],
    },
    last_telemetry_at: ORDERS_LAST_SEEN,
  },
  {
    name: "mixed",
    activities: [
      activity({
        summary: {
          ...emptySummary,
          count: 5,
          rate: 5 / 60,
          error_count: 1,
          error_rate: 0.2,
          client_error_count: 0,
          client_error_rate: 0,
          latency_p50: 0.00625,
          latency_p90: 0.015,
          latency_p99: 0.0195,
        },
      }),
      activity({
        kind: "messaging_consumer",
        label: "Messaging consumer",
        unit: "messages",
        rate_label: "Message rate",
        latency_label: "Processing latency",
        definitions: messagingDefinitions,
        provenance: messagingMetricsProvenance,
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
      }),
    ],
    coverage: {
      status: "ok",
      traces: false,
      logs: false,
      has_metrics: true,
      last_activity_at: MIXED_LAST_SEEN,
      issues: ["missing_traces", "missing_logs"],
    },
    last_telemetry_at: MIXED_LAST_SEEN,
  },
  {
    name: "span-only",
    activities: [
      activity({
        provenance: spansProvenance,
        coverage: {
          status: "ok",
          source: "spans",
          operation_attrs: "complete",
          error_status: "complete",
          issues: [],
        },
        summary: {
          count: 6,
          rate: 0.1,
          error_count: 3,
          error_rate: 0.5,
          client_error_count: 1,
          client_error_rate: 1 / 6,
          latency_p50: 0.035,
          latency_p90: 0.055,
          latency_p99: 0.0595,
          latency_unit: "s",
        },
      }),
    ],
    coverage: {
      status: "ok",
      traces: true,
      logs: false,
      has_metrics: false,
      last_activity_at: SPAN_LAST_SEEN,
      issues: ["missing_logs"],
    },
    last_telemetry_at: SPAN_LAST_SEEN,
  },
  {
    name: "traces-only",
    activities: [],
    type: "postgresql",
    type_label: "PostgreSQL",
    type_source: "db_attributes",
    type_confidence: "high",
    coverage: {
      status: "missing_activity_source",
      traces: true,
      logs: false,
      has_metrics: false,
      last_activity_at: TRACES_LAST_SEEN,
      issues: ["missing_activity_source", "missing_logs"],
    },
    last_telemetry_at: TRACES_LAST_SEEN,
  },
  {
    name: "stale-service",
    activities: [],
    // Missing type fields exercise the generic fallback.
    coverage: {
      status: "stale",
      traces: false,
      logs: false,
      has_metrics: false,
      last_activity_at: STALE_LAST_SEEN,
      issues: ["stale", "missing_traces", "missing_logs"],
    },
    last_telemetry_at: STALE_LAST_SEEN,
  },
  {
    name: "catalog-only",
    activities: [],
    type: "generic",
    type_label: "Service",
    type_source: "unknown",
    type_confidence: "low",
    coverage: {
      status: "no_data",
      traces: false,
      logs: false,
      has_metrics: false,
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
  cleanup()
  vi.useRealTimers()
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
    defaultOptions: {
      queries: { retry: false, staleTime: 0, refetchOnWindowFocus: false },
    },
  })
  const result = render(
    <QueryClientProvider client={queryClient}>
      <Services />
    </QueryClientProvider>,
  )
  return { ...result, queryClient }
}

function rowServiceNames(): string[] {
  const table = screen.getByRole("table")
  return Array.from(table.querySelectorAll("tbody tr")).map(
    (row) => within(row as HTMLElement).getByRole("link").textContent ?? "",
  )
}

describe("Services page", () => {
  it("renders per-activity RED summaries, coverage states, and activity-scoped links", async () => {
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
    expect(edgeUrl.searchParams.get("activity")).toBe("http_server")

    const edgeRow = edgeLink.closest("tr")!
    const nginxBadge = within(edgeRow).getByRole("img", { name: "nginx" })
    expect(nginxBadge).toHaveTextContent("nginx")
    expect(nginxBadge).toHaveAttribute("data-service-type", "nginx")
    expect(nginxBadge).toHaveAttribute(
      "title",
      expect.stringContaining("Kubernetes metadata (high confidence)"),
    )

    const ordersRow = screen
      .getByRole("link", { name: "orders-api" })
      .closest("tr")!
    const goBadge = within(ordersRow).getByRole("img", {
      name: "Go service",
    })
    expect(goBadge).toHaveTextContent("Go")
    expect(goBadge).toHaveAttribute("title", expect.stringContaining("OTel SDK"))

    const staleRow = screen
      .getByRole("link", { name: "stale-service" })
      .closest("tr")!
    const genericBadge = within(staleRow).getByRole("img", {
      name: "Unknown service type",
    })
    expect(genericBadge).toHaveTextContent("Service")
    expect(genericBadge).toHaveAttribute("data-service-type", "generic")

    for (const header of [
      "Service",
      "Rate",
      "Error rate",
      "Latency p99",
      "Coverage",
      "Last seen",
    ]) {
      expect(screen.getByRole("button", { name: header })).toBeInTheDocument()
    }
    expect(screen.queryByRole("button", { name: "Activity" })).not.toBeInTheDocument()
    expect(screen.queryByRole("button", { name: "Request rate" })).not.toBeInTheDocument()

    expect(screen.getByText("8 of 8 activity rows")).toBeInTheDocument()
    expect(screen.getAllByText("1.45 requests/s").length).toBeGreaterThan(0)
    expect(screen.getAllByText("87 requests").length).toBeGreaterThan(0)
    expect(screen.getAllByText("0 failed requests").length).toBeGreaterThan(0)
    expect(screen.getAllByText("4.95 ms").length).toBeGreaterThan(0)
    expect(screen.getByTitle(new Date(EDGE_LAST_SEEN).toLocaleString())).toBeInTheDocument()
    expect(screen.getAllByText("HTTP server").length).toBeGreaterThan(0)

    // Coverage stays compact: healthy rows show a check icon with semantics in
    // the tooltip/screen-reader text instead of filling a coverage column.
    expect(
      within(edgeRow).getByTitle(
        "Request metrics · no logs · Source: HTTP server metrics (http.server.request.duration) · Traces: Available · Logs: Missing",
      ),
    ).toBeInTheDocument()
    expect(within(edgeRow).queryByText("Request metrics")).not.toBeInTheDocument()
    expect(within(edgeRow).queryByText("no logs")).not.toBeInTheDocument()

    // Multi-activity service renders one row per activity without summing.
    const mixedLinks = screen.getAllByRole("link", { name: "mixed" })
    expect(mixedLinks).toHaveLength(2)
    expect(
      mixedLinks.map((link) => new URL(link.getAttribute("href")!, "https://localhost").searchParams.get("activity")),
    ).toEqual(["messaging_consumer", "http_server"])
    expect(screen.getByText("Messaging consumer")).toBeInTheDocument()
    const mixedMessagingRow = mixedLinks[0].closest("tr")!
    const mixedHttpRow = mixedLinks[1].closest("tr")!
    expect(
      within(mixedHttpRow).getByTitle(
        "HTTP server activity · Request rate (requests)",
      ),
    ).toHaveAttribute("data-activity-kind", "http_server")
    expect(
      within(mixedMessagingRow).getByTitle(
        "Messaging consumer activity · Message rate (messages)",
      ),
    ).toHaveAttribute("data-activity-kind", "messaging_consumer")
    expect(
      within(mixedHttpRow).getByTitle(
        "Request metrics · no traces/logs · Source: HTTP server metrics (http.server.request.duration) · Traces: Missing · Logs: Missing",
      ),
    ).toBeInTheDocument()
    expect(
      within(mixedMessagingRow).getByTitle(
        "Messaging metrics · no traces/logs · Source: Messaging consumer metrics (messaging.process.duration) · Traces: Missing · Logs: Missing",
      ),
    ).toBeInTheDocument()
    expect(screen.getByText("0.13 messages/s")).toBeInTheDocument()
    expect(screen.getByText("8 messages")).toBeInTheDocument()
    expect(screen.getByText("25.00%")).toBeInTheDocument()
    expect(screen.getByText("2 failed messages")).toBeInTheDocument()
    expect(screen.getByText("5 requests")).toBeInTheDocument()
    expect(screen.getByText("1 failed request")).toBeInTheDocument()
    expect(screen.queryByText("13 requests")).not.toBeInTheDocument()

    // Missing logs stay truthful in tooltip/details without dominating the row.
    expect(screen.getAllByTitle(/\bLogs: Missing\b/).length).toBeGreaterThan(0)
    expect(screen.queryByText("no logs")).not.toBeInTheDocument()

    // Partial error-status coverage hides potentially undercounted error figures.
    expect(screen.getByText("Error status incomplete")).toBeInTheDocument()
    expect(
      within(ordersRow).getByRole("button", {
        name: /Coverage details: .*error status partial/,
      }),
    ).toBeInTheDocument()
    expect(
      within(ordersRow).getByTitle(
        /Request metrics · error status partial · no traces/,
      ),
    ).toBeInTheDocument()
    expect(screen.queryByText("2.00%")).not.toBeInTheDocument()

    // Trace fallback is labelled as approximate, and misses stay explicit.
    const spanOnlyRow = screen
      .getByRole("link", { name: "span-only" })
      .closest("tr")!
    const spanOnlyCoverage = within(spanOnlyRow).getByRole("button", {
      name: /Coverage details: Server traces · approximate · not extrapolated/,
    })
    expect(spanOnlyCoverage).toHaveTextContent("")
    expect(within(spanOnlyRow).queryByText("From traces")).not.toBeInTheDocument()
    expect(
      within(spanOnlyRow).getByTitle(
        /Server traces · approximate · not extrapolated · no logs/,
      ),
    ).toBeInTheDocument()
    expect(screen.getByText("6 requests (from traces)")).toBeInTheDocument()
    expect(screen.getByText("50.00%")).toBeInTheDocument()
    expect(
      screen.getByTitle(
        "Traces only · No supported activity metric or span · Traces: Available · Logs: Missing",
      ),
    ).toBeInTheDocument()
    expect(
      screen.getByTitle(
        "Stale · No telemetry in range · Traces: Missing · Logs: Missing",
      ),
    ).toBeInTheDocument()
    expect(
      screen.getByTitle(
        "No data · No telemetry in range · Traces: Missing · Logs: Missing",
      ),
    ).toBeInTheDocument()
    expect(screen.getAllByText("—").length).toBeGreaterThan(0)
  })

  it("shows compact coverage checks and no bulk notice for healthy services", async () => {
    const healthyServices = mockServices
      .filter((service) =>
        ["edge", "orders-api", "mixed"].includes(service.name),
      )
      .map((service) => ({
        ...service,
        activities: service.activities.map((item) => ({
          ...item,
          coverage: {
            ...item.coverage,
            error_status: "complete" as const,
          },
        })),
        coverage: {
          ...service.coverage,
          traces: true,
          logs: true,
          issues: [],
        },
      }))
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: healthyServices }),
      ),
    )
    renderServices()

    const edgeLink = await screen.findByRole("link", { name: "edge" })
    expect(
      screen.queryByRole("status"),
    ).not.toBeInTheDocument()
    expect(screen.queryByRole("link", { name: "OBI setup guide" })).not.toBeInTheDocument()
    expect(screen.queryByText("Request metrics")).not.toBeInTheDocument()
    const edgeRow = edgeLink.closest("tr")!
    expect(
      within(edgeRow).getByTitle(
        "Request metrics · complete · Source: HTTP server metrics (http.server.request.duration) · Traces: Available · Logs: Available",
      ),
    ).toBeInTheDocument()
  })

  it("filters service activities by search and shows a no-match state", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    const search = screen.getByRole("textbox", { name: "Search services" })
    await user.type(search, "traces")

    expect(screen.getByText("1 of 8 activity rows")).toBeInTheDocument()
    expect(screen.getByRole("link", { name: "traces-only" })).toBeInTheDocument()
    expect(screen.queryByRole("link", { name: "edge" })).not.toBeInTheDocument()

    await user.clear(search)
    await user.type(search, "mixed")

    expect(screen.getByText("2 of 8 activity rows")).toBeInTheDocument()
    expect(screen.getAllByRole("link", { name: "mixed" })).toHaveLength(2)

    await user.clear(search)
    await user.type(search, "does-not-exist")
    expect(screen.getByText("No services match your search.")).toBeInTheDocument()
  })

  it("wraps long service names without widening the service column", async () => {
    const longName =
      "bk-agent-k8s-stack-zhming0-default-queue-agent-stack-k8s"
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({
          ...mockSummaryResponse,
          services: [{ ...mockServices[0], name: longName }],
        }),
      ),
    )
    renderServices()

    const link = await screen.findByRole("link", { name: longName })
    expect(link).toHaveClass("wrap-anywhere")
    expect(link.closest("td")).toHaveClass(
      "max-w-72",
      "min-w-48",
      "whitespace-normal",
    )
    expect(
      screen.getByRole("columnheader", { name: "Service" }),
    ).toHaveClass("max-w-72", "min-w-48")
  })

  it("defaults to volume then recency sorting and keeps explicit column sorts", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    expect(rowServiceNames()).toEqual([
      "orders-api",
      "edge",
      "mixed",
      "span-only",
      "mixed",
      "traces-only",
      "stale-service",
      "catalog-only",
    ])

    // The default sort is visible in the Rate header and resettable only after
    // switching to an explicit column sort.
    expect(
      screen.getByRole("columnheader", { name: /Rate/ }),
    ).toHaveAttribute("aria-sort", "descending")
    expect(screen.getByText("Default")).toBeInTheDocument()
    expect(screen.getByText("volume, then recent")).toBeInTheDocument()
    expect(
      screen.queryByRole("button", { name: "Default order" }),
    ).not.toBeInTheDocument()

    await user.click(screen.getByRole("button", { name: "Rate" }))
    expect(rowServiceNames()).toEqual([
      "orders-api",
      "mixed",
      "span-only",
      "mixed",
      "edge",
      "catalog-only",
      "stale-service",
      "traces-only",
    ])
    expect(
      screen.getByRole("columnheader", { name: /Rate/ }),
    ).toHaveAttribute("aria-sort", "ascending")
    expect(screen.queryByText("volume, then recent")).not.toBeInTheDocument()
    expect(
      screen.getByRole("button", { name: "Default order" }),
    ).toBeInTheDocument()

    await user.click(screen.getByRole("button", { name: "Rate" }))
    expect(rowServiceNames()).toEqual([
      "edge",
      "mixed",
      "span-only",
      "mixed",
      "orders-api",
      "catalog-only",
      "stale-service",
      "traces-only",
    ])
    expect(
      screen.getByRole("columnheader", { name: /Rate/ }),
    ).toHaveAttribute("aria-sort", "descending")

    await user.click(screen.getByRole("button", { name: "Default order" }))
    expect(rowServiceNames()).toEqual([
      "orders-api",
      "edge",
      "mixed",
      "span-only",
      "mixed",
      "traces-only",
      "stale-service",
      "catalog-only",
    ])
    expect(
      screen.getByRole("columnheader", { name: /Rate/ }),
    ).toHaveAttribute("aria-sort", "descending")
    expect(screen.getByText("volume, then recent")).toBeInTheDocument()
    expect(
      screen.queryByRole("button", { name: "Default order" }),
    ).not.toBeInTheDocument()
  })

  it("keeps active rows ahead of newer inactive rows and breaks ties deterministically", async () => {
    const tiedServices: ServiceSummaryEntry[] = [
      {
        ...mockServices[0],
        name: "zeta",
        activities: [
          activity({ summary: { ...emptySummary, count: 10, rate: 0.2 } }),
        ],
        last_telemetry_at: 2000,
      },
      {
        ...mockServices[0],
        name: "alpha",
        activities: [
          activity({ summary: { ...emptySummary, count: 10, rate: 0.2 } }),
        ],
        last_telemetry_at: 2000,
      },
      {
        ...mockServices[0],
        name: "newer-inactive",
        activities: [],
        last_telemetry_at: 9999,
      },
      {
        ...mockServices[0],
        name: "recent",
        activities: [
          activity({ summary: { ...emptySummary, count: 10, rate: 0.2 } }),
        ],
        last_telemetry_at: 5000,
      },
      {
        ...mockServices[0],
        name: "biggest",
        activities: [
          activity({ summary: { ...emptySummary, count: 99, rate: 0.1 } }),
        ],
        last_telemetry_at: 1000,
      },
    ]
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({
          ...mockSummaryResponse,
          services: tiedServices,
        }),
      ),
    )
    renderServices()

    await screen.findByRole("link", { name: "biggest" })
    expect(rowServiceNames()).toEqual([
      "biggest",
      "recent",
      "alpha",
      "zeta",
      "newer-inactive",
    ])
  })

  it("navigates to the selected activity when a row is clicked", async () => {
    const user = userEvent.setup()
    renderServices()

    await screen.findByRole("link", { name: "edge" })
    await user.click(screen.getAllByText("1.45 requests/s")[0])

    expect(mockRouterVisit).toHaveBeenCalledWith(
      "/services/edge?from=now-1h&to=now&activity=http_server",
    )
  })

  it("opens coverage details from a row without navigating it", async () => {
    const user = userEvent.setup()
    renderServices()

    const edgeLink = await screen.findByRole("link", { name: "edge" })
    const edgeRow = edgeLink.closest("tr")!
    const trigger = within(edgeRow).getByRole("button", {
      name: /Coverage details: Request metrics · no logs/,
    })
    expect(trigger).toHaveAttribute(
      "title",
      "Request metrics · no logs · Source: HTTP server metrics (http.server.request.duration) · Traces: Available · Logs: Missing",
    )

    await user.click(trigger)
    expect(mockRouterVisit).not.toHaveBeenCalled()
    const detailText =
      /Source: HTTP server metrics \(http\.server\.request\.duration\) · Traces: Available · Logs: Missing/
    const detail = await screen.findByText(detailText)
    expect(detail).toBeInTheDocument()

    // Portals bubble React events through the table row; clicking the popover
    // content must still not navigate the open menu.
    await user.click(detail)
    expect(mockRouterVisit).not.toHaveBeenCalled()

    await user.keyboard("{Escape}")
    await waitFor(() => {
      expect(screen.queryByText(detailText)).not.toBeInTheDocument()
    })

    trigger.focus()
    await user.keyboard("{Enter}")
    expect(await screen.findByText(detailText)).toBeInTheDocument()
    expect(mockRouterVisit).not.toHaveBeenCalled()
  })

  it("preserves the live refresh flag when opening a service", async () => {
    const user = userEvent.setup()
    inertiaState.url = "https://localhost/services?from=now-5m&to=now&live=true"
    renderServices()

    const edgeLink = await screen.findByRole("link", { name: "edge" })
    const edgeUrl = new URL(edgeLink.getAttribute("href")!, "https://localhost")
    expect(edgeUrl.searchParams.get("live")).toBe("true")
    expect(edgeUrl.searchParams.get("activity")).toBe("http_server")

    await user.click(screen.getAllByText("1.45 requests/s")[0])
    expect(mockRouterVisit).toHaveBeenCalledWith(
      "/services/edge?from=now-5m&to=now&live=true&activity=http_server",
    )
  })

  it("defaults to live refresh and bypasses HTTP cache when opened without query parameters", async () => {
    vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] })
    vi.setSystemTime(NOW_MS)
    inertiaState.url = "https://localhost/services"
    const requests: URL[] = []
    const requestCaches: string[] = []
    server.use(
      http.get("/api/services/summary", ({ request }) => {
        requests.push(new URL(request.url))
        requestCaches.push(request.cache)
        return HttpResponse.json(mockSummaryResponse)
      }),
    )
    const { queryClient } = renderServices()

    await flushUntil(() => requests.length === 1)
    await settleQuery(queryClient)
    expect(screen.getByRole("link", { name: "edge" })).toBeInTheDocument()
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
    expect(requestCaches).toEqual(["no-store", "no-store"])
  })

  it("does not poll fixed ranges even when live=true is in the URL", async () => {
    vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] })
    vi.setSystemTime(NOW_MS)
    inertiaState.url =
      "https://localhost/services?from=2026-01-01T00:00:00Z&to=2026-01-01T01:00:00Z&live=true"
    const requests: URL[] = []
    server.use(
      http.get("/api/services/summary", ({ request }) => {
        requests.push(new URL(request.url))
        return HttpResponse.json(mockSummaryResponse)
      }),
    )
    const { queryClient } = renderServices()

    await flushUntil(() => requests.length === 1)
    await settleQuery(queryClient)
    expect(screen.getByRole("link", { name: "edge" })).toBeInTheDocument()
    expect(
      screen.getByTitle("Set To to now to enable live refresh"),
    ).toBeInTheDocument()
    expect(
      screen.queryByRole("button", { name: /Live refresh/ }),
    ).not.toBeInTheDocument()

    const start = Number(requests[0].searchParams.get("start"))
    const end = Number(requests[0].searchParams.get("end"))
    expect(end - start).toBe(3_600_000)

    advanceTimers(60_000)
    await flushPromises()
    expect(requests).toHaveLength(1)
  })

  it("does not poll when live is opted out with live=false", async () => {
    vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] })
    vi.setSystemTime(NOW_MS)
    inertiaState.url =
      "https://localhost/services?from=now-15m&to=now&live=false"
    const requests: URL[] = []
    server.use(
      http.get("/api/services/summary", ({ request }) => {
        requests.push(new URL(request.url))
        return HttpResponse.json(mockSummaryResponse)
      }),
    )
    const { queryClient } = renderServices()

    await flushUntil(() => requests.length === 1)
    await settleQuery(queryClient)
    expect(screen.getByRole("link", { name: "edge" })).toBeInTheDocument()
    expect(
      screen.getByRole("button", { name: "Last 15 minutes" }),
    ).toHaveAttribute("title", "Live refresh off")

    advanceTimers(30_000)
    await flushPromises()
    expect(requests).toHaveLength(1)
  })

  it("preserves live opt-out when opening a service", async () => {
    inertiaState.url =
      "https://localhost/services?from=now-5m&to=now&live=false"
    renderServices()

    const edgeLink = await screen.findByRole("link", { name: "edge" })
    const edgeUrl = new URL(edgeLink.getAttribute("href")!, "https://localhost")
    expect(edgeUrl.searchParams.get("live")).toBe("false")
    expect(edgeUrl.searchParams.get("from")).toBe("now-5m")
    expect(edgeUrl.searchParams.get("to")).toBe("now")
  })

  it("keeps results visible when a live refresh fails and recovers", async () => {
    vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] })
    vi.setSystemTime(NOW_MS)
    inertiaState.url = "https://localhost/services"
    let calls = 0
    server.use(
      http.get("/api/services/summary", () => {
        calls += 1
        if (calls === 2) return new HttpResponse(null, { status: 500 })
        return HttpResponse.json(mockSummaryResponse)
      }),
    )
    const { queryClient } = renderServices()

    await flushUntil(() => calls === 1)
    await settleQuery(queryClient)
    expect(screen.getByRole("link", { name: "edge" })).toBeInTheDocument()
    expect(screen.queryByRole("alert")).not.toBeInTheDocument()

    fireEvent.change(screen.getByRole("textbox", { name: "Search services" }), {
      target: { value: "mixed" },
    })
    expect(screen.getByText("2 of 8 activity rows")).toBeInTheDocument()

    advanceTimers(5_000)
    await flushUntil(() => calls === 2)
    await settleQuery(queryClient)
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Couldn’t refresh services: Failed to fetch services summary. Showing the last successful result.",
    )
    expect(screen.getAllByRole("link", { name: "mixed" })).toHaveLength(2)
    expect(screen.getByText("2 of 8 activity rows")).toBeInTheDocument()

    advanceTimers(5_000)
    await flushUntil(() => calls === 3)
    await settleQuery(queryClient)
    expect(screen.queryByRole("alert")).not.toBeInTheDocument()
    expect(screen.getAllByRole("link", { name: "mixed" })).toHaveLength(2)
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

  it("shows onboarding guidance and OBI docs link in the empty state", async () => {
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: [] }),
      ),
    )
    renderServices()

    expect(await screen.findByText("No services discovered yet")).toBeInTheDocument()
    expect(screen.getByText(/OTLP telemetry/i)).toBeInTheDocument()
    expect(screen.getByText(/service\.name/)).toBeInTheDocument()
    expect(
      screen.getByText(/server-side RED metrics for HTTP, RPC\/gRPC, or messaging activity/i),
    ).toBeInTheDocument()
    expect(screen.getByText(/Existing SDK or Collector/i)).toBeInTheDocument()
    expect(
      screen.getByText(/server-side activity metrics such as/i),
    ).toBeInTheDocument()
    expect(screen.getByText(/OpenTelemetry eBPF Instrumentation \(OBI\)/i)).toBeInTheDocument()

    const obiLink = screen.getByRole("link", { name: "OBI setup guide" })
    expect(obiLink).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#application-red-metrics-with-obi",
    )
    expect(obiLink).toHaveAttribute("target", "_blank")
    expect(obiLink).toHaveAttribute("rel", "noreferrer")

    const sdkLink = screen.getByRole("link", { name: "Configure SDK / Collector" })
    expect(sdkLink).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#configuring-your-applications",
    )
    expect(sdkLink).toHaveAttribute("target", "_blank")
  })

  it("guides services that lack supported activity or server-side metrics", async () => {
    const user = userEvent.setup()
    renderServices()

    expect(await screen.findByRole("link", { name: "edge" })).toBeInTheDocument()
    const detailsButton = screen.getByRole("button", {
      name: "Coverage details",
    })
    expect(detailsButton).toHaveAttribute("aria-expanded", "false")
    expect(
      screen.queryByText(/Some services have telemetry in range but no server-side HTTP/i),
    ).not.toBeInTheDocument()

    await user.click(detailsButton)
    expect(
      screen.getByRole("button", { name: "Hide details" }),
    ).toHaveAttribute("aria-expanded", "true")
    expect(
      screen.getByText("Some services have no supported request metrics"),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Some services have telemetry in range but no server-side HTTP, RPC\/gRPC, or messaging metrics/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Other services have no telemetry in this range/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Some services are showing data from traces without server-side metrics/i),
    ).toBeInTheDocument()
    expect(
      screen.getByRole("link", { name: "OBI setup guide" }),
    ).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#application-red-metrics-with-obi",
    )
    expect(
      screen.getByRole("link", { name: "Configure SDK / Collector" }),
    ).toBeInTheDocument()
  })

  it("shows guidance when only traces are available", async () => {
    const spanOnly = mockServices.filter((service) => service.name === "span-only")
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: spanOnly }),
      ),
    )
    renderServices()

    expect(await screen.findByRole("link", { name: "span-only" })).toBeInTheDocument()
    expect(
      screen.getByText("Some services lack server-side metrics"),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/showing data from traces because no server-side HTTP, RPC\/gRPC, or messaging metrics/i),
    ).toBeInTheDocument()
    expect(screen.getByRole("link", { name: "OBI setup guide" })).toBeInTheDocument()
  })

  it("shows range and export guidance when only stale or no-data services exist", async () => {
    const inactiveServices = mockServices.filter((service) =>
      ["stale-service", "catalog-only"].includes(service.name),
    )
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: inactiveServices }),
      ),
    )
    renderServices()

    expect(await screen.findByRole("link", { name: "stale-service" })).toBeInTheDocument()
    expect(
      screen.getByText("No telemetry in the selected time range"),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/No telemetry was received for these services in this range/i),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/widen the time range if they are still active, or check their OTLP export/i),
    ).toBeInTheDocument()
    expect(
      screen.queryByText(/Telemetry is present/i),
    ).not.toBeInTheDocument()
    expect(
      screen.queryByText(/No services have supported request metrics yet/i),
    ).not.toBeInTheDocument()
    expect(
      screen.getByRole("link", { name: "OBI setup guide" }),
    ).toHaveAttribute(
      "href",
      "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#application-red-metrics-with-obi",
    )
  })

  it("uses no-telemetry guidance for an inactive service alongside healthy services", async () => {
    const user = userEvent.setup()
    const mixedInactive = mockServices.filter((service) =>
      ["edge", "stale-service"].includes(service.name),
    )
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: mixedInactive }),
      ),
    )
    renderServices()

    expect(await screen.findByRole("link", { name: "edge" })).toBeInTheDocument()
    expect(
      screen.getByText("Some services have no telemetry in this range"),
    ).toBeInTheDocument()
    expect(
      screen.queryByText(/Some services have no telemetry in this range; widen the time range/i),
    ).not.toBeInTheDocument()
    await user.click(
      screen.getByRole("button", { name: "Coverage details" }),
    )
    expect(
      screen.getByText(/Some services have no telemetry in this range; widen the time range/i),
    ).toBeInTheDocument()
    expect(
      screen.queryByText(/Telemetry is present/i),
    ).not.toBeInTheDocument()
    expect(
      screen.queryByText(/no supported request metrics/i),
    ).not.toBeInTheDocument()
  })

  it("shows guidance when telemetry exists but no activity source is supported", async () => {
    const tracesOnly = mockServices.filter(
      (service) => service.name === "traces-only",
    )
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: tracesOnly }),
      ),
    )
    renderServices()

    expect(await screen.findByRole("link", { name: "traces-only" })).toBeInTheDocument()
    expect(
      screen.getByText("No services have supported request metrics yet"),
    ).toBeInTheDocument()
    expect(
      screen.getByText(/Telemetry is present, but no service has server-side HTTP, RPC\/gRPC, or messaging metrics/i),
    ).toBeInTheDocument()
    expect(screen.getByRole("link", { name: "OBI setup guide" })).toBeInTheDocument()
  })

  it("hides coverage onboarding when every service has server-side metrics", async () => {
    const metricsOnly = mockServices.filter((service) =>
      ["edge", "orders-api", "mixed"].includes(service.name),
    )
    server.use(
      http.get("/api/services/summary", () =>
        HttpResponse.json({ ...mockSummaryResponse, services: metricsOnly }),
      ),
    )
    renderServices()

    expect(await screen.findByRole("link", { name: "edge" })).toBeInTheDocument()
    expect(
      screen.queryByText("No services have supported request metrics yet"),
    ).not.toBeInTheDocument()
    expect(
      screen.queryByText("Some services lack server-side metrics"),
    ).not.toBeInTheDocument()
    expect(screen.queryByRole("link", { name: "OBI setup guide" })).not.toBeInTheDocument()
  })
})
