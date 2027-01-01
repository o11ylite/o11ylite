import { Link } from "@inertiajs/react"
import { AlertTriangle, ExternalLink, Info } from "lucide-react"

import { ServiceCoverageGuidance } from "@/components/services/service-onboarding"
import { Badge } from "@/components/ui/badge"
import { Button } from "@/components/ui/button"
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { formatDateTime } from "@/lib/datetime"
import {
  activitySourceLabel,
  buildExploreHref,
  buildServiceTraceHref,
  describeSignalSource,
  protocolLabel,
} from "@/lib/service-overview"
import type { ServiceActivityDetail, ServiceOverview } from "@/types"

function coverageMessage(overview: ServiceOverview): string {
  const { coverage } = overview
  switch (coverage.status) {
    case "no_data":
      return "No telemetry for this service in the selected time range."
    case "stale":
      return coverage.last_activity_at
        ? `No telemetry in this range. Last activity: ${formatDateTime(coverage.last_activity_at)}.`
        : "No telemetry in this range, but this service has historical telemetry outside it."
    case "missing_activity_source":
      return "This service has telemetry in range, but no supported activity metric or span. Rates, error rates, and latencies are unavailable."
    default:
      return ""
  }
}

function statusLabel(status: ServiceOverview["coverage"]["status"]): string {
  return status.replace(/_/g, " ")
}

export function ServiceCoveragePanel({
  overview,
  activity,
  service,
  from,
  to,
}: {
  overview: ServiceOverview
  activity?: ServiceActivityDetail | null
  service: string
  from: string
  to: string
}) {
  const { coverage, latest_trace } = overview
  const tracesHref = buildExploreHref({ service, from, to, signal: "span" })
  const logsHref = buildExploreHref({ service, from, to, signal: "log" })
  const traceFrom = new Date(overview.window.start_ms).toISOString()
  const traceTo = new Date(overview.window.end_ms).toISOString()
  const message = coverageMessage(overview)
  const operationAttrsIncomplete =
    activity != null && activity.coverage.operation_attrs !== "complete"
  const errorStatusIncomplete =
    activity != null && activity.coverage.error_status !== "complete"

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center gap-2">
          <CardTitle>Telemetry coverage</CardTitle>
          {coverage.status !== "ok" && (
            <Badge variant="destructive">{statusLabel(coverage.status)}</Badge>
          )}
        </div>
      </CardHeader>
      <CardContent className="space-y-4">
        {message && (
          <div
            role="status"
            className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm"
          >
            {coverage.status === "missing_activity_source" ? (
              <AlertTriangle className="mt-0.5 size-4 shrink-0" />
            ) : (
              <Info className="mt-0.5 size-4 shrink-0" />
            )}
            <span>{message}</span>
          </div>
        )}

        <div className="flex flex-wrap gap-2">
          {activity && (
            <Badge
              variant={
                activity.coverage.source === "metrics" ? "secondary" : "outline"
              }
            >
              {activitySourceLabel(activity)}: Available
            </Badge>
          )}
          <Badge variant={coverage.traces ? "secondary" : "outline"}>
            Traces: {coverage.traces ? "Available" : "Missing"}
          </Badge>
          <Badge variant={coverage.logs ? "secondary" : "outline"}>
            Logs: {coverage.logs ? "Available" : "Missing"}
          </Badge>
          {activity && (
            <Badge
              variant={
                activity.coverage.operation_attrs === "complete"
                  ? "secondary"
                  : "destructive"
              }
            >
              Operation attrs: {activity.coverage.operation_attrs}
            </Badge>
          )}
          {activity && (
            <Badge
              variant={
                activity.coverage.error_status === "complete"
                  ? "secondary"
                  : "destructive"
              }
            >
              Error status: {activity.coverage.error_status}
            </Badge>
          )}
        </div>

        {activity ? (
          <p className="text-sm text-muted-foreground">
            Source: {describeSignalSource(activity.provenance, activity.kind)}
            {activity.provenance.protocols.length > 0 &&
              ` · Protocols: ${activity.provenance.protocols.map(protocolLabel).join(", ")}`}
            {activity.provenance.source_latency_units.length > 0 &&
              ` · Source latency units: ${activity.provenance.source_latency_units.join(", ")}`}
          </p>
        ) : (
          <p className="text-sm text-muted-foreground">
            Source: No activity source
          </p>
        )}

        {operationAttrsIncomplete && (
          <p className="text-sm text-muted-foreground">
            Some operations are missing HTTP method/route, RPC service/method,
            messaging destination, or span name. Partial identities keep the
            fields that are available; only operations with no operation
            identity appear under “Unknown operation”.
          </p>
        )}
        {errorStatusIncomplete && (
          <p className="text-sm text-muted-foreground">
            {activity?.coverage.error_status === "partial"
              ? "Some operations are missing error status attributes; error count and rate are hidden because partial coverage would undercount failures."
              : "Some operations are missing error status attributes; error metrics are omitted rather than reported as zero."}
          </p>
        )}

        <ServiceCoverageGuidance overview={overview} activity={activity} />

        <div className="flex flex-wrap gap-2">
          <Button variant="outline" size="sm" render={<Link href={tracesHref} />}>
            Browse traces
            <ExternalLink className="ml-1 size-3" />
          </Button>
          <Button variant="outline" size="sm" render={<Link href={logsHref} />}>
            Browse logs
            <ExternalLink className="ml-1 size-3" />
          </Button>
          {latest_trace && (
            <Button
              variant="outline"
              size="sm"
              render={
                <Link
                  href={buildServiceTraceHref(latest_trace.trace_id, traceFrom, traceTo)}
                />
              }
            >
              Open latest trace
            </Button>
          )}
        </div>
      </CardContent>
    </Card>
  )
}
