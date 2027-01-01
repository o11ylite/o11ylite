// ============================================================================
// Service Types
// ============================================================================
// Service metadata from the backend's service_metadata table.

export interface ServiceTypeInfo {
  type?: string | null
  type_label?: string | null
  type_source?: string | null
  type_confidence?: string | null
}

export interface Service extends ServiceTypeInfo {
  name: string
  first_seen_at: number
  updated_at: number
  last_seen_at?: number | null
}

export type ServiceCoverageStatus =
  | "ok"
  | "no_data"
  | "missing_activity_source"
  | "stale"

export type ServiceAttrCoverage = "complete" | "partial" | "missing"

export type ServiceSignalSource = "metrics" | "spans"

export type ServiceActivityKind =
  | "http_server"
  | "rpc_server"
  | "messaging_consumer"
  | "generic"

export interface ServiceErrorRule {
  activity_kind?: string
  protocol?: string
  attribute?: string
  attributes?: string[]
  match: string
  class: string
  fallback?: boolean
}

export interface ServiceRedDefinitions {
  rate: {
    name: string
    unit: string
    definition: string
    source_priority: string[]
  }
  error: {
    name: string
    definition: string
    rules: ServiceErrorRule[]
    client_errors_classified: boolean
    application_errors_included: boolean
  }
  latency: {
    name: string
    definition: string
    unit: string
    quantiles: string[]
    source_priority: string[]
  }
}

export interface ServiceProvenance {
  source: ServiceSignalSource | null
  protocols: string[]
  metrics: string[]
  sampling: "complete" | "sampled" | "unknown"
  approximate: boolean
  latency_unit: string | null
  source_latency_units: string[]
  rate_source: string | null
  error_source: string | null
  latency_source: string | null
}

export interface ServiceOverviewCoverage {
  status: ServiceCoverageStatus
  traces: boolean
  logs: boolean
  has_metrics?: boolean
  last_activity_at: number | null
  issues: string[]
}

export interface ServiceActivityCoverage {
  status: "ok"
  source: ServiceSignalSource
  operation_attrs: ServiceAttrCoverage
  error_status: ServiceAttrCoverage
  issues: string[]
}

export interface ServiceOverviewSummary {
  count: number | null
  rate: number | null
  error_count: number | null
  error_rate: number | null
  client_error_count: number | null
  client_error_rate: number | null
  latency_p50: number | null
  latency_p90: number | null
  latency_p99: number | null
  latency_unit: string | null
}

export interface ServiceOverviewPoint {
  timestamp: number
  count: number
  rate: number
  error_count: number | null
  error_rate: number | null
  client_error_count: number | null
  client_error_rate: number | null
  latency_p50: number | null
  latency_p90: number | null
  latency_p99: number | null
}

export interface ServiceOverviewOperation {
  operation: string | null
  http_method: string | null
  http_route: string | null
  rpc_service: string | null
  rpc_method: string | null
  messaging_system: string | null
  messaging_destination: string | null
  messaging_subscription: string | null
  messaging_consumer_group: string | null
  messaging_operation_type: string | null
  span_name: string | null
  count: number
  rate: number
  error_count: number | null
  error_rate: number | null
  client_error_count: number | null
  client_error_rate: number | null
  latency_p50: number | null
  latency_p90: number | null
  latency_p99: number | null
}

export interface ServiceActivity {
  kind: ServiceActivityKind
  label: string
  unit: string
  rate_label: string
  latency_label: string
  definitions: ServiceRedDefinitions
  provenance: ServiceProvenance
  coverage: ServiceActivityCoverage
  summary: ServiceOverviewSummary
}

export interface ServiceActivityDetail extends ServiceActivity {
  series: ServiceOverviewPoint[]
  operations: ServiceOverviewOperation[]
}

export interface ServiceOverview extends ServiceTypeInfo {
  service: string
  window: {
    start_ms: number
    end_ms: number
    bucket_ms: number
  }
  coverage: ServiceOverviewCoverage
  activities: ServiceActivityDetail[]
  observed_dependencies?: ServiceObservedDependencies | null
  latest_trace: {
    trace_id: string
    timestamp: number
  } | null
}

export type ServiceDependencyEmptyReason =
  | "missing_traces"
  | "no_cross_service_edges"

export interface ServiceDependencyProvenance {
  source: "traces"
  method: "span_parent_child"
  sampling: "sampled" | "unknown"
  approximate: boolean
  uses_client_metrics: boolean
  destination_source: string
  latency_source: string
  error_source: string
  latency_unit: string
}

export interface ServiceDependencyCoverage {
  status: "ok" | "empty"
  traces: boolean
  spans_in_range: number
  traces_in_range: number
  cross_service_edges: number
  issues: string[]
}

export interface ServiceDependency {
  direction: "outbound"
  source_service: string
  target_service: string
  call_count: number
  call_rate: number | null
  last_observed_at: number | null
  error_status: ServiceAttrCoverage
  error_count: number | null
  error_rate: number | null
  latency_status: ServiceAttrCoverage
  latency_observed_count: number
  latency_p50: number | null
  latency_p90: number | null
  latency_p99: number | null
  latency_unit: string
  source: "traces"
  evidence: "span_parent_child"
}

export interface ServiceObservedDependencies {
  provenance: ServiceDependencyProvenance
  coverage: ServiceDependencyCoverage
  empty_reason: ServiceDependencyEmptyReason | null
  dependencies: ServiceDependency[]
}

export interface ServiceSummaryEntry extends ServiceTypeInfo {
  name: string
  activities: ServiceActivity[]
  coverage: ServiceOverviewCoverage
  last_telemetry_at: number | null
}

export interface ServicesSummaryResponse {
  window: {
    start_ms: number
    end_ms: number
  }
  services: ServiceSummaryEntry[]
}

// ============================================================================
// Field Types
// ============================================================================
// Field metadata from the backend's event_metadata component.
// Used to populate field pickers and determine available operators.
// Maps to backend schema.clj normalized types.

export type FieldType = "string" | "instant" | "integer" | "float" | "boolean"

export interface Field {
  name: string
  type: FieldType
}

// ============================================================================
// Filter Types
// ============================================================================
// Maps to backend schema: query_schema.clj#filter-op, simple-filter, filter-expr

export type FilterOp = "=" | "!=" | ">" | "<" | ">=" | "<=" | "contains" | "exists" | "starts-with" | "not-in"

export interface SimpleFilter {
  field: string
  op: FilterOp
  value: string | number | boolean | Array<string | number | boolean>
}

export interface AndFilter {
  and: FilterExpr[]
}

export interface OrFilter {
  or: FilterExpr[]
}

export type FilterExpr = SimpleFilter | AndFilter | OrFilter

export type QueryFilter = FilterExpr

// ============================================================================
// Aggregation Types
// ============================================================================
// Maps to backend schema: query_schema.clj#aggregation-function, aggregation

export type AggregationFunction =
  | "count"
  | "sum"
  | "avg"
  | "min"
  | "max"
  | "p50"
  | "p90"
  | "p99"

export interface Aggregation {
  id: string // "A", "B", "C"... (single uppercase letter, auto-generated)
  field: string
  function: AggregationFunction
}

// ============================================================================
// Visualization Types
// ============================================================================
// Maps to backend schema: query_schema.clj#visualization
// Note: heatmap and trace are deferred to post-v1 (backend scaffolding exists)

export type VisualizationType = "table" | "time_series"

export interface SortByField {
  field: string
  order: "asc" | "desc"
}

export interface SortByRef {
  ref: string
  order: "asc" | "desc"
}

export type SortConfig = SortByField | SortByRef

export interface TableVisualization {
  type: "table"
  sort?: SortConfig
  displayed_fields?: string[]
}

export type TimeSeriesRenderAs = "line" | "stacked_area" | "bar"

export interface TimeSeriesVisualization {
  type: "time_series"
  bucket_ms?: number
  overlay?: boolean
  // How to draw each series. Defaults to "line" when omitted.
  render_as?: TimeSeriesRenderAs
  // Source-metric IDs to hide from the chart. Render-only — backend
  // ignores this for query execution, but accepts and persists it (e.g.
  // notebook cells) so the rendering state survives reloads.
  hidden_metrics?: string[]
}

export interface TraceVisualization {
  type: "trace"
}

export type Visualization = TableVisualization | TimeSeriesVisualization | TraceVisualization

// ============================================================================
// Events Query Types
// ============================================================================
// Maps to backend schema: query_schema.clj#events-query
// This is the payload sent to POST /api/query/events

export interface TimeRange {
  start: number // Unix epoch milliseconds
  end: number   // Unix epoch milliseconds
}

// ============================================================================
// Having Types
// ============================================================================
// Post-aggregation filter on an aggregation ref.
// Maps to backend: query_schema.clj#having-expr

export type HavingOp = ">" | "<" | ">=" | "<=" | "=" | "!="

export interface SimpleHaving {
  ref: string
  op: HavingOp
  value: number
}

export interface AndHaving {
  and: HavingExpr[]
}

export interface OrHaving {
  or: HavingExpr[]
}

export type HavingExpr = SimpleHaving | AndHaving | OrHaving

export interface EventsQuery {
  time_range: TimeRange
  filter?: FilterExpr
  aggregations?: Aggregation[]
  group_by?: string[]
  having?: HavingExpr
  limit?: number
  visualization: Visualization
}

// ============================================================================
// Metric Types
// ============================================================================
// Maps to backend: store/metrics/metadata.clj and query_schema.clj

export type MetricType = "gauge" | "sum" | "histogram"

// Metric summary from GET /api/metrics (lightweight list)
export interface MetricSummary {
  name: string
  metric_type: MetricType
  unit: string | null
}

// Full metric detail from GET /api/metrics/:name
export interface MetricDetail extends MetricSummary {
  description: string | null
  temporality: "delta" | "cumulative" | null
  attributes: string[]
  hist_boundaries: number[] | null
}

// Metric aggregation functions (different from event aggregations)
// Valid aggregations per metric type (from query-validation.clj):
//   gauge: sum, avg, min, max, last
//   sum (counter): sum, rate
//   histogram: count, sum, avg, min, max
export type MetricAggregation = "sum" | "avg" | "min" | "max" | "last" | "rate" | "count"

// Single metric definition in query builder
export interface MetricDefinition {
  id: string // "A", "B", "C"... (single uppercase letter)
  name: string // metric name
  agg: MetricAggregation
  // TODO: filter?: FilterExpr  // per-metric filter (deferred)
}

// Single formula computed over query results.
// Maps to backend: metrics/query_schema.clj#formula-definition
export interface FormulaDefinition {
  id: string // "F1".."F9", auto-assigned by query builder
  expr: string // e.g. "A / B * 100"
  name?: string // optional display name
  unit?: string // optional unit string (e.g. "%")
}

// ============================================================================
// Metrics Query Types
// ============================================================================
// Maps to backend schema: metrics/query_schema.clj#metrics-query
// This is the payload sent to POST /api/query/metrics

export interface MetricsQuery {
  time_range: TimeRange
  bucket_ms?: number
  filter?: FilterExpr
  group_by?: string[]
  having?: SimpleHaving
  metrics: MetricDefinition[]
  formulas?: FormulaDefinition[]
}

// ============================================================================
// Query Builder State
// ============================================================================
// UI-only state for the query builder component.
// Supports both events and metrics modes.
// Persisted to URL via msgpack encoding (see lib/url-codec.ts).

export type QueryMode = "events" | "metrics"

export interface QueryBuilderState {
  mode: QueryMode
  service?: string // selected service name, undefined means no filter
  // Events mode fields
  filters: QueryFilter[]
  aggregations: Aggregation[]
  groupBy: string[]
  having?: SimpleHaving
  limit?: number
  visualization: Visualization
  // Metrics mode fields
  metrics: MetricDefinition[]
  formulas: FormulaDefinition[]
}

// ============================================================================
// Query Response Types
// ============================================================================
// Response from POST /api/query/events

export interface ColumnMetadata {
  ref: string
  key: string
}

export interface TableQueryResult {
  columns?: ColumnMetadata[] // Present when aggregations used
  rows: Record<string, unknown>[]
  total_count: number
  has_more: boolean
  next_cursor: string | null
}

// Time series data point with timestamp and value
export interface TimeSeriesDataPoint {
  timestamp: number // Unix epoch milliseconds
  value: number
}

// A single series with labels, name, and data points
export interface TimeSeriesSeries {
  labels: Record<string, string>
  name: string // Display name: aggregation alias for events (e.g., "count(*)"), or agg(metric) for metrics (e.g., "avg(cpu.utilization)")
  data: TimeSeriesDataPoint[]
  // Metrics-specific fields (only present in metrics query results)
  id?: string // Metric query ID (e.g., "A", "B") - for formula references
  metric?: string // Metric name (e.g., "cpu.utilization")
  // OTel unit string (e.g., "By" for bytes, "%" for percent). Present on
  // metric series and on formula series when explicitly set or inferable
  // from the formula's operands.
  unit?: string | null
}

export interface TimeSeriesQueryResult {
  bucket_ms: number
  start_ms: number
  end_ms: number
  series: TimeSeriesSeries[]
}

// Trace data - a single span or span_event in a trace waterfall
export interface TraceSpan {
  span_id: string
  parent_span_id: string | null
  name: string
  service: string
  "meta.signal_type": "span" | "span_event"
  "span.status_code": string | null  // null for span_events
  "span.duration_ms": number | null  // null for span_events
  timestamp: number // epoch ms float
}

export interface TraceQueryResult {
  spans: TraceSpan[]
  total_count: number
}

export type QueryResult = TableQueryResult | TimeSeriesQueryResult | TraceQueryResult

export interface QueryResponse {
  data: QueryResult
  metadata: {
    query_time_ms: number
    has_more: boolean
  }
}

// ============================================================================
// Alert Rule Types
// ============================================================================

export type AlertState = "ok" | "firing"

export type AlertOn = "result" | "no_result"

export interface AlertRule {
  id: string
  name: string
  description: string | null
  enabled: boolean
  query_mode: QueryMode
  query: Record<string, unknown>
  eval_window_ms: number
  eval_interval_ms: number
  alert_on: AlertOn
  /**
   * For metrics rules with more than one metric/formula declared, the id
   * (A-Z or F1-F9) of the metric or formula whose series the alert watches.
   * Required at save time when query has > 1 metric/formula.
   */
  alert_target: string | null
  state: AlertState
  state_changed_at: number | null
  last_eval_at: number | null
  last_eval_error: string | null
  created_at: number
  updated_at: number
}

/**
 * A tracked alert instance — one per active group of a rule (the empty
 * fingerprint for ungrouped rules). Returned in the edit page props.
 */
export interface AlertInstance {
  rule_id: string
  fingerprint: string
  labels: Record<string, unknown>
  state: AlertState
  first_seen: number
  last_seen: number
  started_at: number | null
  resolved_at: number | null
  last_value: Record<string, unknown> | null
}

// ============================================================================
// Notebook Types
// ============================================================================

export interface Notebook {
  id: string
  name: string
  description: string | null
  cell_count?: number             // Present in list view (from JOIN)
  cells?: NotebookCell[]          // Present in show view
  created_at: number
  updated_at: number
}

export interface NotebookCell {
  id: string
  notebook_id: string
  position: number
  title: string | null
  description: string | null
  query_mode: QueryMode
  query: Record<string, unknown>
  pinned_from: string | null      // null = use global time, ISO timestamp when pinned
  pinned_to: string | null        // null = use global time, ISO timestamp when pinned
  created_at: number
  updated_at: number
}

// ============================================================================
// API Key Types
// ============================================================================

export type ApiKeyScope = "ingest" | "read" | "write" | "admin"

export interface ApiKey {
  id: string
  name: string
  prefix: string
  scope: ApiKeyScope
  created_at: number
  last_used_at: number | null
}

// ============================================================================
// Scheduled Job Types
// ============================================================================

export interface ScheduledJob {
  job_name: string
  description: string
  interval_ms: number
  last_run_at: number | null
  last_success_at: number | null
  last_error: string | null
  next_run_at: number | null
  enabled: number
  created_at: number
  updated_at: number
}

// ============================================================================
// Data Management Types
// ============================================================================

export type FieldStatus = "active" | "blocked"

export type FieldCategory = "system" | "attribute"

export interface ManagedField {
  name: string
  type: FieldType
  category: FieldCategory
  status: FieldStatus
  services: string[]
}

export interface ManagedMetric {
  name: string
  metric_type: MetricType
  unit: string
  description: string
  attributes: string[]
}

export interface ManagedMetricAttribute {
  name: string
  status: FieldStatus
}

export interface ManagedService {
  name: string
  last_seen_at: number | null
  metric_count: number
  event_field_count: number
}

// ============================================================================
// Auth Shared Data (from Inertia shared props)
// ============================================================================

export interface AuthUser {
  email: string
  name: string
  sub: string
}

export interface AuthSharedData {
  user: AuthUser | null
  oidc_enabled: boolean
}
