import { createUnitFormatter } from "@/lib/format-metric-value"
import { urlSafeEncode } from "@/lib/url-codec"
import type {
  QueryBuilderState,
  ServiceActivity,
  ServiceActivityCoverage,
  ServiceActivityKind,
  ServiceCoverageStatus,
  ServiceOverviewCoverage,
  ServiceOverviewOperation,
  ServiceOverviewSummary,
  ServiceProvenance,
  ServiceRedDefinitions,
  ServiceSummaryEntry,
  QueryFilter,
  SimpleFilter,
} from "@/types"

// ============================================================================
// Service Overview Formatting
// ============================================================================

export function formatRate(
  value: number | null | undefined,
  unit = "requests",
): string {
  if (value == null) return "—"
  return `${new Intl.NumberFormat(undefined, {
    maximumFractionDigits: 2,
  }).format(value)} ${unit}/s`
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

function singularUnit(unit: string): string {
  switch (unit) {
    case "requests":
      return "request"
    case "messages":
      return "message"
    case "operations":
      return "operation"
    default:
      return unit.endsWith("s") ? unit.slice(0, -1) : unit
  }
}

function formatUnitCount(count: number, unit: string): string {
  return `${formatCount(count)} ${count === 1 ? singularUnit(unit) : unit}`
}

function formatFailedCount(count: number, unit: string): string {
  return `${formatCount(count)} failed ${count === 1 ? singularUnit(unit) : unit}`
}

// ============================================================================
// RED Signal Copy and Definitions
// ============================================================================

export type RedSignal = "rate" | "error" | "latency"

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
    case "messaging":
      return "Messaging"
    case "span":
      return "Span"
    default:
      return protocol.toUpperCase()
  }
}

export function activityBadgeLabel(kind: ServiceActivityKind): string {
  switch (kind) {
    case "http_server":
      return "HTTP"
    case "rpc_server":
      return "RPC/gRPC"
    case "messaging_consumer":
      return "Messaging"
    case "generic":
      return "Span"
  }
}

export function activitySourceLabel(
  activity: Pick<ServiceActivity, "kind" | "provenance" | "coverage">,
): string {
  const source = activity.provenance.source ?? activity.coverage.source
  if (source === "spans") {
    return activity.kind === "messaging_consumer"
      ? "Consumer traces"
      : "Server traces"
  }
  switch (activity.kind) {
    case "http_server":
      return "Request metrics"
    case "rpc_server":
      return "RPC metrics"
    case "messaging_consumer":
      return "Messaging metrics"
    default:
      return "Activity metrics"
  }
}

export function describeSignalSource(
  provenance: ServiceProvenance,
  kind?: ServiceActivityKind,
): string {
  if (provenance.source === "spans") {
    const subject = kind === "messaging_consumer" ? "Consumer traces" : "Server traces"
    return `${subject} (observed; approximate, counts are not extrapolated)`
  }
  if (provenance.source === "metrics") {
    let base: string
    if (kind === "http_server") {
      base = "HTTP server metrics"
    } else if (kind === "rpc_server") {
      base = "RPC/gRPC server metrics"
    } else if (kind === "messaging_consumer") {
      base = "Messaging consumer metrics"
    } else {
      const protocols = provenance.protocols.map(protocolLabel).join(" + ")
      base = protocols ? `${protocols} metrics` : "Activity metrics"
    }
    return provenance.metrics.length
      ? `${base} (${provenance.metrics.join(", ")})`
      : base
  }
  return "No activity source"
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
    case "rate":
      return {
        title: definitions.rate.name,
        definition: definitions.rate.definition,
        details: [`Rate unit: ${definitions.rate.unit} per second.`],
      }
    case "error":
      return {
        title: definitions.error.name,
        definition: definitions.error.definition,
        details: [
          definitions.error.client_errors_classified
            ? "HTTP 4xx responses are client errors and excluded from Error rate."
            : "HTTP 4xx client-error classification does not apply to this activity.",
          "Application error logs and exceptions are not included.",
        ],
      }
    case "latency":
      return {
        title: definitions.latency.name,
        definition: definitions.latency.definition,
        details: [
          `Quantiles p50/p90/p99 are reported in seconds (${definitions.latency.unit}).`,
        ],
      }
  }
}

export function signalInfo(
  activity: Pick<
    ServiceActivity,
    "kind" | "definitions" | "provenance" | "coverage"
  >,
  signal: RedSignal,
): SignalInfo {
  const info = signalInfoFromDefinitions(activity.definitions, signal)
  const { provenance, coverage } = activity
  switch (signal) {
    case "rate": {
      const details = [
        `Source: ${describeSignalSource(provenance, activity.kind)}.`,
      ]
      if (provenance.source === "spans") {
        details.push("Counts come from observed traces and are not extrapolated.")
      }
      return { ...info, details: [...details, ...info.details] }
    }
    case "error": {
      const details = [
        `Source: ${describeSignalSource(provenance, activity.kind)}.`,
      ]
      if (provenance.error_source) {
        details.push(`Error status source: ${provenance.error_source}.`)
      }
      if (coverage.error_status !== "complete") {
        details.push(
          `Error status is ${coverage.error_status ?? "unknown"}; error count and rate are shown as —.`,
        )
      }
      return { ...info, details: [...details, ...info.details] }
    }
    case "latency": {
      const details = [
        `Source: ${describeSignalSource(provenance, activity.kind)}.`,
        `Latency is normalized to seconds; source units: ${sourceLatencyUnitsLabel(provenance)}.`,
      ]
      return { ...info, details: [...details, ...info.details] }
    }
  }
}

export function summarizeActivityRate(
  activity: Pick<ServiceActivity, "summary" | "coverage" | "provenance" | "unit">,
): { value: string; detail: string } {
  const { summary, coverage, provenance, unit } = activity
  if (summary.rate == null) {
    return {
      value: "—",
      detail: coverage.source ? `No ${unit} in range` : "No activity source",
    }
  }
  const count = summary.count ?? 0
  const traceBased = provenance.source === "spans" || coverage.source === "spans"
  return {
    value: formatRate(summary.rate, unit),
    detail: `${formatUnitCount(count, unit)}${traceBased ? " (from traces)" : ""}`,
  }
}

export function summarizeError(
  activity: Pick<ServiceActivity, "summary" | "coverage" | "unit">,
): { value: string; detail: string; secondary?: string } {
  const { summary, coverage, unit } = activity
  if (coverage.error_status === "partial") {
    return { value: "—", detail: "Error status incomplete" }
  }
  if (coverage.error_status !== "complete") {
    return { value: "—", detail: "Error status unavailable" }
  }
  if (summary.error_count == null || summary.error_rate == null) {
    return {
      value: "—",
      detail:
        summary.count === 0
          ? `No ${unit} in range`
          : "Error data unavailable",
    }
  }
  const secondary =
    summary.client_error_count == null
      ? undefined
      : `${formatPlural(summary.client_error_count, "client error")} excluded`
  return {
    value: formatRatio(summary.error_rate),
    detail: formatFailedCount(summary.error_count, unit),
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
  filters?: QueryFilter[]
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
  const allFilters: QueryFilter[] = []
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

function spanNameFilters(
  operation: ServiceOverviewOperation,
): SimpleFilter[] | null {
  const spanName = operation.span_name ?? operation.operation
  return spanName ? [{ field: "name", op: "=", value: spanName }] : null
}

const messagingFieldAliases = {
  system: ["attr.messaging.system.name", "attr.messaging.system"],
  destination: [
    "attr.messaging.destination.name",
    "attr.messaging.destination.template",
    "attr.messaging.destination",
  ],
  subscription: ["attr.messaging.destination.subscription.name"],
  consumerGroup: [
    "attr.messaging.consumer.group.name",
    "attr.messaging.kafka.consumer.group",
  ],
  operationType: ["attr.messaging.operation.type", "attr.messaging.operation"],
} as const

function availableAliases(
  candidates: readonly string[],
  catalog: Set<string> | null,
): string[] {
  if (catalog == null) {
    return candidates.length > 0 ? [candidates[0]] : []
  }
  return candidates.filter((field) => catalog.has(field))
}

function equalityFilters(fields: string[], value: string): SimpleFilter[] {
  return fields.map((field) => ({ field, op: "=" as const, value }))
}

function combineOr(filters: QueryFilter[]): QueryFilter | null {
  if (filters.length === 0) return null
  if (filters.length === 1) return filters[0]
  return { or: filters }
}

function messagingIdentityFilters(
  operation: ServiceOverviewOperation,
  availableFields?: readonly string[],
): QueryFilter[] | null {
  if (!operation.messaging_destination) return null
  const catalog = availableFields ? new Set(availableFields) : null
  const destinationAliases = availableAliases(
    messagingFieldAliases.destination,
    catalog,
  )
  if (destinationAliases.length === 0) return null

  const filters: QueryFilter[] = []
  if (operation.messaging_system) {
    const systemGroup = combineOr(
      equalityFilters(
        availableAliases(messagingFieldAliases.system, catalog),
        operation.messaging_system,
      ),
    )
    if (systemGroup) filters.push(systemGroup)
  }
  const destinationGroup = combineOr(
    equalityFilters(destinationAliases, operation.messaging_destination),
  )
  if (destinationGroup) filters.push(destinationGroup)
  if (operation.messaging_subscription) {
    const subscriptionGroup = combineOr(
      equalityFilters(
        availableAliases(messagingFieldAliases.subscription, catalog),
        operation.messaging_subscription,
      ),
    )
    if (subscriptionGroup) filters.push(subscriptionGroup)
  }
  if (operation.messaging_consumer_group) {
    const groupGroup = combineOr(
      equalityFilters(
        availableAliases(messagingFieldAliases.consumerGroup, catalog),
        operation.messaging_consumer_group,
      ),
    )
    if (groupGroup) filters.push(groupGroup)
  }
  return filters
}

/**
 * Build Explore filters that identify an operation for its activity kind.
 * Returns null when required operation identity fields are incomplete or no
 * matching event attribute column is available.
 */
export function operationExploreFilters(
  kind: ServiceActivityKind,
  operation: ServiceOverviewOperation,
  availableFields?: readonly string[],
): QueryFilter[] | null {
  switch (kind) {
    case "http_server":
      if (operation.http_method && operation.http_route) {
        return [
          {
            field: "attr.http.request.method",
            op: "=",
            value: operation.http_method,
          },
          { field: "attr.http.route", op: "=", value: operation.http_route },
        ]
      }
      if (!operation.http_method && !operation.http_route) {
        return spanNameFilters(operation)
      }
      return null
    case "rpc_server":
      if (operation.rpc_service && operation.rpc_method) {
        return [
          { field: "attr.rpc.service", op: "=", value: operation.rpc_service },
          { field: "attr.rpc.method", op: "=", value: operation.rpc_method },
        ]
      }
      if (!operation.rpc_service && !operation.rpc_method) {
        return spanNameFilters(operation)
      }
      return null
    case "messaging_consumer":
      return messagingIdentityFilters(operation, availableFields)
    case "generic":
      return spanNameFilters(operation)
  }
}

/**
 * Build Explore filters for the spans of an operation. HTTP/RPC/generic
 * operations are inbound server spans; messaging process operations match the
 * backend consumer predicate (consumer spans without an operation type, or
 * non-producer spans with process operation type), and receive operations
 * require the receive operation-type attribute.
 */
export function operationTraceFilters(
  kind: ServiceActivityKind,
  operation: ServiceOverviewOperation,
  availableFields?: readonly string[],
): QueryFilter[] | null {
  const filters = operationExploreFilters(kind, operation, availableFields)
  if (filters == null) return null
  if (kind === "messaging_consumer") {
    const catalog = availableFields ? new Set(availableFields) : null
    const operationTypeFields = availableAliases(
      messagingFieldAliases.operationType,
      catalog,
    )
    if (operation.messaging_operation_type === "receive") {
      const opTypeGroup = combineOr(
        equalityFilters(operationTypeFields, "receive"),
      )
      if (opTypeGroup == null) return null
      return [
        ...filters,
        { field: "span.kind", op: "!=", value: "producer" },
        opTypeGroup,
      ]
    }
    if (operationTypeFields.length === 0) {
      return [...filters, { field: "span.kind", op: "=", value: "consumer" }]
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
    const consumerBranch: QueryFilter = {
      and: [
        { field: "span.kind", op: "=", value: "consumer" },
        ...operationTypeFields.map((field) => ({
          field,
          op: "not-in" as const,
          value: excludedProcessOperations,
        })),
      ],
    }
    const processValue = combineOr(
      equalityFilters(operationTypeFields, "process"),
    )
    if (processValue == null) return null
    const nonConsumerBranch: QueryFilter = {
      and: [
        { field: "span.kind", op: "!=", value: "consumer" },
        processValue,
      ],
    }
    return [
      ...filters,
      { field: "span.kind", op: "!=", value: "producer" },
      { or: [consumerBranch, nonConsumerBranch] },
    ]
  }
  return [{ field: "span.kind", op: "=", value: "server" }, ...filters]
}

/**
 * Build Explore filters for logs correlated by protocol attributes. HTTP/RPC
 * identity attributes work for logs; span-name fallback, messaging, and
 * generic operations do not have reliable log correlation.
 */
export function operationLogFilters(
  kind: ServiceActivityKind,
  operation: ServiceOverviewOperation,
): SimpleFilter[] | null {
  if (kind === "http_server") {
    if (!operation.http_method || !operation.http_route) return null
    return [
      {
        field: "attr.http.request.method",
        op: "=",
        value: operation.http_method,
      },
      { field: "attr.http.route", op: "=", value: operation.http_route },
    ]
  }
  if (kind === "rpc_server") {
    if (!operation.rpc_service || !operation.rpc_method) return null
    return [
      { field: "attr.rpc.service", op: "=", value: operation.rpc_service },
      { field: "attr.rpc.method", op: "=", value: operation.rpc_method },
    ]
  }
  return null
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

function telemetryWarnings(serviceCoverage: Pick<ServiceOverviewCoverage, "traces" | "logs">): string[] {
  if (!serviceCoverage.traces && !serviceCoverage.logs) {
    return ["no traces/logs"]
  }
  if (!serviceCoverage.traces) return ["no traces"]
  if (!serviceCoverage.logs) return ["no logs"]
  return []
}

/**
 * Describe one activity's coverage for list/table UIs, including its source,
 * provenance warnings, attribute coverage, and service telemetry presence.
 */
export function describeActivityCoverage(
  activity: Pick<ServiceActivity, "kind" | "provenance" | "coverage">,
  serviceCoverage: Pick<ServiceOverviewCoverage, "traces" | "logs">,
): ServiceCoverageDisplay {
  const label = activitySourceLabel(activity)
  const warnings: string[] = []
  const isTraceBased =
    activity.coverage.source === "spans" ||
    activity.provenance.source === "spans"
  if (isTraceBased) {
    warnings.push("approximate · not extrapolated")
  }
  if (activity.coverage.operation_attrs !== "complete") {
    warnings.push(`operation attrs ${activity.coverage.operation_attrs}`)
  }
  if (activity.coverage.error_status !== "complete") {
    warnings.push(`error status ${activity.coverage.error_status}`)
  }
  warnings.push(...telemetryWarnings(serviceCoverage))
  const hasAttributeWarning =
    activity.coverage.operation_attrs !== "complete" ||
    activity.coverage.error_status !== "complete"
  return {
    label,
    detail: warnings.join(" · "),
    tone: hasAttributeWarning || isTraceBased ? "warning" : "ok",
  }
}

/**
 * Describe a service with no activity source for list/table UIs. Missing
 * activity sources are labelled by the telemetry that is present instead of
 * looking like a healthy zero.
 */
export function describeServiceCoverage(
  coverage: ServiceOverviewCoverage,
): ServiceCoverageDisplay {
  switch (coverage.status) {
    case "ok": {
      const warnings = telemetryWarnings(coverage)
      return {
        label: "Activity available",
        detail: warnings.join(" · "),
        tone: "ok",
      }
    }
    case "missing_activity_source": {
      const hasMetrics = coverage.has_metrics ?? false
      let label = "No activity source"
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
        detail: "No supported activity metric or span",
        tone: "warning",
      }
    }
    case "stale":
      return { label: "Stale", detail: "No telemetry in range", tone: "warning" }
    case "no_data":
      return { label: "No data", detail: "No telemetry in range", tone: "muted" }
  }
}

/**
 * Full activity coverage text for compact badges' tooltip and screen-reader
 * description. Keeps source, provenance, attribute coverage, and signal
 * availability discoverable without rendering them inline everywhere.
 */
export function activityCoverageTooltip(
  activity: Pick<ServiceActivity, "kind" | "provenance" | "coverage">,
  serviceCoverage: Pick<ServiceOverviewCoverage, "traces" | "logs">,
): string {
  const display = describeActivityCoverage(activity, serviceCoverage)
  return [
    `${display.label}${display.detail ? ` · ${display.detail}` : " · complete"}`,
    `Source: ${describeSignalSource(activity.provenance, activity.kind)}`,
    `Traces: ${serviceCoverage.traces ? "Available" : "Missing"}`,
    `Logs: ${serviceCoverage.logs ? "Available" : "Missing"}`,
  ].join(" · ")
}

/**
 * Full service coverage text for compact badges' tooltip and screen-reader
 * description when no supported activity source is present.
 */
export function serviceCoverageTooltip(
  coverage: ServiceOverviewCoverage,
): string {
  const display = describeServiceCoverage(coverage)
  return [
    display.label,
    display.detail,
    `Traces: ${coverage.traces ? "Available" : "Missing"}`,
    `Logs: ${coverage.logs ? "Available" : "Missing"}`,
  ]
    .filter(Boolean)
    .join(" · ")
}

const coverageStatusOrder: Record<ServiceCoverageStatus, number> = {
  ok: 0,
  missing_activity_source: 1,
  stale: 2,
  no_data: 3,
}

export function coverageSortRank(status: ServiceCoverageStatus): number {
  return coverageStatusOrder[status]
}

// ============================================================================
// Service Overview Sorting
// ============================================================================

export type ServiceActivitySortKey =
  | "default"
  | "name"
  | "rate"
  | "error_rate"
  | "latency_p99"
  | "coverage"
  | "last_telemetry_at"

export type ServiceActivityColumnSortKey = Exclude<
  ServiceActivitySortKey,
  "default"
>

export type ServiceSortDirection = "asc" | "desc"

export interface ServiceActivitySort {
  key: ServiceActivitySortKey
  direction: ServiceSortDirection
}

export interface ServiceActivityRow {
  key: string
  service: ServiceSummaryEntry
  activity: ServiceActivity | null
}

/**
 * Default table order: highest observed activity count first, then most recent
 * telemetry, then service name and activity kind. Rows with no activity (or a
 * missing/non-positive count) have no volume and sort after active rows;
 * missing timestamps sort after known ones.
 */
export const DEFAULT_SERVICE_ACTIVITY_SORT: ServiceActivitySort = {
  key: "default",
  direction: "desc",
}

export function buildServiceActivityRows(
  services: ServiceSummaryEntry[],
): ServiceActivityRow[] {
  return services.flatMap((service): ServiceActivityRow[] =>
    service.activities.length === 0
      ? [{ key: `${service.name}:none`, service, activity: null }]
      : service.activities.map((activity) => ({
          key: `${service.name}:${activity.kind}`,
          service,
          activity,
        })),
  )
}

function coverageToneRank(tone: CoverageTone): number {
  switch (tone) {
    case "ok":
      return 0
    case "warning":
      return 1
    case "muted":
      return 2
  }
}

function serviceActivitySortValue(
  row: ServiceActivityRow,
  key: ServiceActivityColumnSortKey,
): string | number | null {
  const { service, activity } = row
  switch (key) {
    case "name":
      return service.name.toLowerCase()
    case "rate":
      return activity?.summary.rate ?? null
    case "error_rate":
      return activity && canDisplayErrorMetrics(activity.coverage)
        ? activity.summary.error_rate
        : null
    case "latency_p99":
      return activity?.summary.latency_p99 ?? null
    case "coverage":
      return activity
        ? coverageToneRank(describeActivityCoverage(activity, service.coverage).tone)
        : coverageSortRank(service.coverage.status)
    case "last_telemetry_at":
      return service.last_telemetry_at
  }
}

function compareServiceActivityNames(
  a: ServiceActivityRow,
  b: ServiceActivityRow,
): number {
  const nameCmp = a.service.name.localeCompare(b.service.name)
  if (nameCmp !== 0) return nameCmp
  return (a.activity?.kind ?? "").localeCompare(b.activity?.kind ?? "")
}

function compareDescNullsLast(
  a: number | null,
  b: number | null,
): number {
  if (a == null && b == null) return 0
  if (a == null) return 1
  if (b == null) return -1
  return b - a
}

function activityVolume(row: ServiceActivityRow): number | null {
  const count = row.activity?.summary.count
  return count != null && count > 0 ? count : null
}

function compareDefaultRows(
  a: ServiceActivityRow,
  b: ServiceActivityRow,
): number {
  const volumeCmp = compareDescNullsLast(activityVolume(a), activityVolume(b))
  if (volumeCmp !== 0) return volumeCmp
  const lastSeenCmp = compareDescNullsLast(
    a.service.last_telemetry_at,
    b.service.last_telemetry_at,
  )
  if (lastSeenCmp !== 0) return lastSeenCmp
  return compareServiceActivityNames(a, b)
}

export function compareServiceActivityRows(
  a: ServiceActivityRow,
  b: ServiceActivityRow,
  sort: ServiceActivitySort,
): number {
  if (sort.key === "default") return compareDefaultRows(a, b)
  const av = serviceActivitySortValue(a, sort.key)
  const bv = serviceActivitySortValue(b, sort.key)
  if (av == null && bv == null) {
    return compareServiceActivityNames(a, b)
  }
  if (av == null) return 1
  if (bv == null) return -1
  const cmp =
    typeof av === "number" && typeof bv === "number"
      ? av - bv
      : String(av).localeCompare(String(bv))
  if (cmp === 0) return compareServiceActivityNames(a, b)
  return sort.direction === "asc" ? cmp : -cmp
}

export function sortServiceActivityRows(
  rows: ServiceActivityRow[],
  sort: ServiceActivitySort,
): ServiceActivityRow[] {
  return [...rows].sort((a, b) => compareServiceActivityRows(a, b, sort))
}

/**
 * Error figures are only trustworthy when error-status coverage is complete.
 */
export function canDisplayErrorMetrics(
  coverage: Pick<ServiceActivityCoverage, "error_status">,
): boolean {
  return coverage.error_status === "complete"
}

export function buildServiceHref(
  serviceName: string,
  from: string,
  to: string,
  liveParam?: boolean,
  activityKind?: ServiceActivityKind,
): string {
  const params = new URLSearchParams({ from, to })
  if (liveParam !== undefined) {
    params.set("live", liveParam ? "true" : "false")
  }
  if (activityKind) {
    params.set("activity", activityKind)
  }
  return `/services/${encodeURIComponent(serviceName)}?${params.toString()}`
}
