import { createUnitFormatter } from "@/lib/format-metric-value"
import { urlSafeEncode } from "@/lib/url-codec"
import type {
  QueryBuilderState,
  ServiceCoverageStatus,
  ServiceOverviewCoverage,
  SimpleFilter,
} from "@/types"

// ============================================================================
// Service Overview Formatting
// ============================================================================

export function formatRate(value: number | null | undefined): string {
  if (value == null) return "—"
  return `${new Intl.NumberFormat(undefined, {
    maximumFractionDigits: 2,
  }).format(value)} req/s`
}

export function formatCount(value: number | null | undefined): string {
  if (value == null) return "—"
  return new Intl.NumberFormat().format(value)
}

export function formatRatio(value: number | null | undefined): string {
  if (value == null) return "—"
  return `${(value * 100).toFixed(2)}%`
}

export function formatLatency(
  value: number | null | undefined,
  unit: string | null | undefined,
): string {
  if (value == null) return "—"
  return createUnitFormatter(unit).format(value)
}

// ============================================================================
// Drilldown Links
// ============================================================================

interface ExploreHrefOptions {
  service: string
  from: string
  to: string
  signal?: "span" | "log"
  method?: string | null
  route?: string | null
}

/**
 * Build an Explore URL with a service-scoped query state and the current
 * time range. Optionally narrows to spans/logs and an HTTP endpoint.
 */
export function buildExploreHref({
  service,
  from,
  to,
  signal,
  method,
  route,
}: ExploreHrefOptions): string {
  const filters: SimpleFilter[] = []
  if (signal) {
    filters.push({ field: "meta.signal_type", op: "=", value: signal })
  }
  if (method) {
    filters.push({ field: "attr.http.request.method", op: "=", value: method })
  }
  if (route) {
    filters.push({ field: "attr.http.route", op: "=", value: route })
  }

  const state: QueryBuilderState = {
    mode: "events",
    service,
    filters,
    aggregations: [],
    groupBy: [],
    metrics: [],
    formulas: [],
    visualization: { type: "table" },
    limit: 100,
  }

  const params = new URLSearchParams()
  params.set("q", urlSafeEncode(state))
  params.set("from", from)
  params.set("to", to)
  return `/explore?${params.toString()}`
}

/**
 * Build a Trace page URL for a specific trace, preserving the active time range.
 */
export function buildServiceTraceHref(
  traceId: string,
  from: string,
  to: string,
): string {
  const params = new URLSearchParams({ from, to })
  return `/trace/${encodeURIComponent(traceId)}?${params.toString()}`
}

// ============================================================================
// Coverage Display For Services List
// ============================================================================

export type CoverageTone = "ok" | "warning" | "muted"

export interface ServiceCoverageDisplay {
  label: string
  detail: string
  tone: CoverageTone
}

/**
 * Describe a service's coverage state for list/table UIs. Missing server
 * metrics are labelled by the telemetry that is present instead of looking
 * like a healthy zero.
 */
export function describeServiceCoverage(
  coverage: ServiceOverviewCoverage,
): ServiceCoverageDisplay {
  if (coverage.status === "ok") {
    const warnings: string[] = []
    if (coverage.route_attrs && coverage.route_attrs !== "complete") {
      warnings.push(`route attrs ${coverage.route_attrs}`)
    }
    if (coverage.status_codes && coverage.status_codes !== "complete") {
      warnings.push(`status codes ${coverage.status_codes}`)
    }
    if (!coverage.traces && !coverage.logs) {
      warnings.push("no traces/logs")
    } else if (!coverage.traces) {
      warnings.push("no traces")
    } else if (!coverage.logs) {
      warnings.push("no logs")
    }
    const hasAttributeWarning =
      (coverage.route_attrs !== null && coverage.route_attrs !== "complete") ||
      (coverage.status_codes !== null && coverage.status_codes !== "complete")
    return {
      label: "HTTP metrics",
      detail: warnings.join(" · "),
      tone: hasAttributeWarning ? "warning" : "ok",
    }
  }

  switch (coverage.status) {
    case "missing_server_metric": {
      const hasMetrics = coverage.has_metrics ?? false
      let label = "No server metric"
      if (coverage.traces && coverage.logs) {
        label = hasMetrics ? "Traces + logs + metrics" : "Traces + logs"
      } else if (coverage.traces) {
        label = hasMetrics ? "Traces + metrics" : "Traces only"
      } else if (coverage.logs) {
        label = hasMetrics ? "Logs + metrics" : "Logs only"
      } else if (hasMetrics) {
        label = "Other metrics"
      }
      return { label, detail: "No HTTP server metric", tone: "warning" }
    }
    case "stale":
      return { label: "Stale", detail: "No telemetry in range", tone: "warning" }
    case "no_data":
      return { label: "No data", detail: "No telemetry in range", tone: "muted" }
  }
}

const coverageStatusOrder: Record<ServiceCoverageStatus, number> = {
  ok: 0,
  missing_server_metric: 1,
  stale: 2,
  no_data: 3,
}

export function coverageSortRank(status: ServiceCoverageStatus): number {
  return coverageStatusOrder[status]
}

/**
 * 5xx figures are only trustworthy when every request has a status code.
 */
export function canDisplayErrorMetrics(coverage: ServiceOverviewCoverage): boolean {
  return coverage.status_codes === "complete"
}

export function buildServiceHref(
  serviceName: string,
  from: string,
  to: string,
  live = false,
): string {
  const params = new URLSearchParams({ from, to })
  if (live) {
    params.set("live", "true")
  }
  return `/services/${encodeURIComponent(serviceName)}?${params.toString()}`
}
