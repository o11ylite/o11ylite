import { createUnitFormatter } from "@/lib/format-metric-value"
import { urlSafeEncode } from "@/lib/url-codec"
import type { QueryBuilderState, SimpleFilter } from "@/types"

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
