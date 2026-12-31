import { Link } from "@inertiajs/react"
import { AlertTriangle, ExternalLink, Info } from "lucide-react"

import { Badge } from "@/components/ui/badge"
import { Button } from "@/components/ui/button"
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { formatDateTime } from "@/lib/datetime"
import {
  buildExploreHref,
  buildServiceTraceHref,
} from "@/lib/service-overview"
import type { ServiceOverview } from "@/types"

function coverageMessage(overview: ServiceOverview): string {
  const { coverage } = overview
  switch (coverage.status) {
    case "no_data":
      return "No telemetry for this service in the selected time range."
    case "stale":
      return coverage.last_activity_at
        ? `No telemetry in this range. Last activity: ${formatDateTime(coverage.last_activity_at)}.`
        : "No telemetry in this range, but this service has historical telemetry outside it."
    case "missing_server_metric":
      return "This service has telemetry in range, but no http.server.request.duration metric. Request rate, 5xx ratio, and latency are unavailable."
    default:
      return ""
  }
}

export function ServiceCoveragePanel({
  overview,
  service,
  from,
  to,
}: {
  overview: ServiceOverview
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
  const routeAttrsIncomplete =
    coverage.server_metric && coverage.route_attrs !== "complete"
  const statusCodesIncomplete =
    coverage.server_metric && coverage.status_codes !== "complete"

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center gap-2">
          <CardTitle>Telemetry coverage</CardTitle>
          {coverage.status !== "ok" && (
            <Badge variant="destructive">{coverage.status}</Badge>
          )}
        </div>
      </CardHeader>
      <CardContent className="space-y-4">
        {message && (
          <div
            role="status"
            className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm"
          >
            {coverage.status === "missing_server_metric" ? (
              <AlertTriangle className="mt-0.5 size-4 shrink-0" />
            ) : (
              <Info className="mt-0.5 size-4 shrink-0" />
            )}
            <span>{message}</span>
          </div>
        )}

        <div className="flex flex-wrap gap-2">
          <Badge variant={coverage.server_metric ? "secondary" : "destructive"}>
            Server metric: {coverage.server_metric ? "Available" : "Missing"}
          </Badge>
          <Badge variant={coverage.traces ? "secondary" : "outline"}>
            Traces: {coverage.traces ? "Available" : "Missing"}
          </Badge>
          <Badge variant={coverage.logs ? "secondary" : "outline"}>
            Logs: {coverage.logs ? "Available" : "Missing"}
          </Badge>
          {coverage.route_attrs !== null && (
            <Badge
              variant={
                coverage.route_attrs === "complete" ? "secondary" : "destructive"
              }
            >
              Route attrs: {coverage.route_attrs}
            </Badge>
          )}
          {coverage.status_codes !== null && (
            <Badge
              variant={
                coverage.status_codes === "complete" ? "secondary" : "destructive"
              }
            >
              Status codes: {coverage.status_codes}
            </Badge>
          )}
        </div>

        {routeAttrsIncomplete && (
          <p className="text-sm text-muted-foreground">
            Some series are missing http.request.method or http.route; those
            requests are grouped under “Unknown”.
          </p>
        )}
        {statusCodesIncomplete && (
          <p className="text-sm text-muted-foreground">
            {coverage.status_codes === "partial"
              ? "Some requests are missing http.response.status_code; 5xx count and ratio are hidden because partial status coverage would undercount failures."
              : "Some series are missing http.response.status_code; 5xx metrics are omitted rather than reported as zero."}
          </p>
        )}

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
