import { createUnitFormatter } from "@/lib/format-metric-value"
import { urlSafeEncode } from "@/lib/url-codec"
import type {
  QueryBuilderState,
  ServiceCoverageStatus,
  ServiceOverview,
  ServiceOverviewCoverage,
  ServiceOverviewOperation,
  ServiceOverviewSummary,
  ServiceProvenance,
  ServiceRedDefinitions,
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
  return createUnitFormatter(unit ?? "s").format(value)
}

export function latencyUnit(
  summary: Pick<ServiceOverviewSummary, "latency_unit">,
  provenance?: Pick<ServiceProvenance, "latency_unit">,
): string {
  return summary.latency_unit ?? provenance?.latency_unit ?? "s"
}

export function formatPlural(
  count: number,
  singular: string,
  plural = `${singular}s`,
): string {
  return `${formatCount(count)} ${count === 1 ? singular : plural}`
}

// ============================================================================
// RED Signal Copy and Definitions
// ============================================================================

export type RedSignal = "request" | "error" | "latency"

export interface SignalInfo {
  title: string
  definition: string
  details: string[]
}

export function protocolLabel(protocol: string): string {
  switch (protocol) {
    case "http":
      return "HTTP"
    case "rpc":
      return "RPC/gRPC"
    case "span":
      return "Span"
    default:
      return protocol.toUpperCase()
  }
}

export function describeSignalSource(provenance: ServiceProvenance): string {
  if (provenance.source === "spans") {
    return "Server spans (sampled, approximate; counts are not extrapolated)"
  }
  if (provenance.source === "metrics") {
    const protocols = provenance.protocols.map(protocolLabel).join(" + ")
    const base = protocols ? `${protocols} server metrics` : "Server metrics"
    return provenance.metrics.length
      ? `${base} (${provenance.metrics.join(", ")})`
      : base
  }
  return "No request source"
}

function sourceLatencyUnitsLabel(provenance: ServiceProvenance): string {
  return provenance.source_latency_units.length
    ? provenance.source_latency_units.join(", ")
    : "unknown"
}

export function signalInfoFromDefinitions(
  definitions: ServiceRedDefinitions,
  signal: RedSignal,
): SignalInfo {
  switch (signal) {
    case "request":
      return {
        title: definitions.request.name,
        definition: definitions.request.definition,
        details: [],
      }
    case "error": {
      const details = [
        "HTTP 4xx responses are client errors and excluded from Error rate.",
        "Application error logs and exceptions are not included.",
      ]
      if (definitions.error.span_fallback_rule) {
        details.push(definitions.error.span_fallback_rule)
      }
      return {
        title: definitions.error.name,
        definition: definitions.error.definition,
        details,
      }
    }
    case "latency":
      return {
        title: definitions.latency.name,
        definition: definitions.latency.definition,
        details: [
          `Server-side latency in seconds (p50/p90/p99). Client latency is excluded.`,
        ],
      }
  }
}

export function signalInfo(
  overview: Pick<ServiceOverview, "definitions" | "provenance" | "coverage">,
  signal: RedSignal,
): SignalInfo {
  const info = signalInfoFromDefinitions(overview.definitions, signal)
  const { provenance, coverage } = overview
  switch (signal) {
    case "request": {
      const details = [`Source: ${describeSignalSource(provenance)}.`]
      if (provenance.source === "spans") {
        details.push("Span counts are sampled observations, not extrapolated.")
      }
      return { ...info, details: [...details, ...info.details] }
    }
    case "error": {
      const details = [`Source: ${describeSignalSource(provenance)}.`]
      if (provenance.error_source) {
        details.push(`Error status source: ${provenance.error_source}.`)
      }
      if (coverage.error_status !== "complete") {
        details.push(
          `Error status coverage is ${coverage.error_status ?? "unknown"}; error count and rate are shown as —.`,
        )
      }
      return { ...info, details: [...details, ...info.details] }
    }
    case "latency": {
      const details = [
        `Source: ${describeSignalSource(provenance)}.`,
        `Latency is normalized to seconds; source units: ${sourceLatencyUnitsLabel(provenance)}.`,
      ]
      return { ...info, details: [...details, ...info.details] }
    }
  }
}

export function summarizeRequestRate(
  summary: ServiceOverviewSummary,
  coverage: ServiceOverviewCoverage,
  provenance?: ServiceProvenance,
): { value: string; detail: string } {
  if (summary.request_rate == null) {
    return {
      value: "—",
      detail: coverage.source ? "No requests in range" : "No request source",
    }
  }
  const requests = summary.requests ?? 0
  const sampled = provenance?.source === "spans" || coverage.source === "spans"
  return {
    value: formatRate(summary.request_rate),
    detail: `${formatPlural(requests, "request")}${sampled ? " (sampled)" : ""}`,
  }
}

export function summarizeError(
  summary: ServiceOverviewSummary,
  coverage: ServiceOverviewCoverage,
): { value: string; detail: string; secondary?: string } {
  if (coverage.error_status === "partial") {
    return { value: "—", detail: "Error status coverage incomplete" }
  }
  if (coverage.error_status !== "complete") {
    return { value: "—", detail: "Error status unavailable" }
  }
  if (summary.error_count == null || summary.error_rate == null) {
    return {
      value: "—",
      detail: summary.requests === 0 ? "No requests in range" : "Error data unavailable",
    }
  }
  const secondary =
    summary.client_error_count == null
      ? undefined
      : `${formatPlural(summary.client_error_count, "client error")} excluded`
  return {
    value: formatRatio(summary.error_rate),
    detail: formatPlural(summary.error_count, "failed request"),
    secondary,
  }
}

// ============================================================================
// Drilldown Links
// ============================================================================

interface ExploreHrefOptions {
  service: string
  from: string
  to: string
  signal?: "span" | "log"
  filters?: SimpleFilter[]
}

/**
 * Build an Explore URL with a service-scoped query state and the current
 * time range. Optionally narrows to spans/logs and extra filters.
 */
export function buildExploreHref({
  service,
  from,
  to,
  signal,
  filters = [],
}: ExploreHrefOptions): string {
  const allFilters: SimpleFilter[] = []
  if (signal) {
    allFilters.push({
      field: "meta.signal_type",
      op: "=",
      value: signal,
    })
  }
  allFilters.push(...filters)

  const state: QueryBuilderState = {
    mode: "events",
    service,
    filters: allFilters,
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
 * Build Explore filters that identify a generalized operation. Returns null
 * when required operation identity fields are incomplete.
 */
export function operationExploreFilters(
  operation: ServiceOverviewOperation,
): SimpleFilter[] | null {
  if (operation.protocol === "http") {
    if (!operation.http_method || !operation.http_route) return null
    return [
      { field: "attr.http.request.method", op: "=", value: operation.http_method },
      { field: "attr.http.route", op: "=", value: operation.http_route },
    ]
  }
  if (operation.protocol === "rpc") {
    if (!operation.rpc_service || !operation.rpc_method) return null
    return [
      { field: "attr.rpc.service", op: "=", value: operation.rpc_service },
      { field: "attr.rpc.method", op: "=", value: operation.rpc_method },
    ]
  }
  const spanName = operation.span_name ?? operation.operation
  return spanName ? [{ field: "name", op: "=", value: spanName }] : null
}

/**
 * Build Explore filters for the inbound server spans of an operation.
 */
export function operationTraceFilters(
  operation: ServiceOverviewOperation,
): SimpleFilter[] | null {
  const filters = operationExploreFilters(operation)
  if (filters == null) return null
  return [{ field: "span.kind", op: "=", value: "server" }, ...filters]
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
 * Describe a service's coverage state for list/table UIs. Missing request
 * sources are labelled by the telemetry that is present instead of looking
 * like a healthy zero.
 */
export function describeServiceCoverage(
  coverage: ServiceOverviewCoverage,
  provenance?: ServiceProvenance,
): ServiceCoverageDisplay {
  if (coverage.status === "ok") {
    const warnings: string[] = []
    const isSampled = coverage.source === "spans" || provenance?.source === "spans"
    if (isSampled) {
      warnings.push("sampled · approximate")
    }
    if (coverage.operation_attrs && coverage.operation_attrs !== "complete") {
      warnings.push(`operation attrs ${coverage.operation_attrs}`)
    }
    if (coverage.error_status && coverage.error_status !== "complete") {
      warnings.push(`error status ${coverage.error_status}`)
    }
    if (!coverage.traces && !coverage.logs) {
      warnings.push("no traces/logs")
    } else if (!coverage.traces) {
      warnings.push("no traces")
    } else if (!coverage.logs) {
      warnings.push("no logs")
    }
    const hasAttributeWarning =
      (coverage.operation_attrs !== null && coverage.operation_attrs !== "complete") ||
      (coverage.error_status !== null && coverage.error_status !== "complete")
    return {
      label: isSampled ? "Server spans (sampled)" : "Request metrics",
      detail: warnings.join(" · "),
      tone: hasAttributeWarning || isSampled ? "warning" : "ok",
    }
  }

  switch (coverage.status) {
    case "missing_server_metric": {
      const hasMetrics = coverage.has_metrics ?? false
      let label = "No request source"
      if (coverage.traces && coverage.logs) {
        label = hasMetrics ? "Traces + logs + metrics" : "Traces + logs"
      } else if (coverage.traces) {
        label = hasMetrics ? "Traces + metrics" : "Traces only"
      } else if (coverage.logs) {
        label = hasMetrics ? "Logs + metrics" : "Logs only"
      } else if (hasMetrics) {
        label = "Other metrics"
      }
      return {
        label,
        detail: "No request metric or server span",
        tone: "warning",
      }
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
 * Error figures are only trustworthy when error-status coverage is complete.
 */
export function canDisplayErrorMetrics(coverage: ServiceOverviewCoverage): boolean {
  return coverage.error_status === "complete"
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
