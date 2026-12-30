import { Link } from "@inertiajs/react"

import { Button } from "@/components/ui/button"
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table"
import {
  buildExploreHref,
  formatCount,
  formatLatency,
  formatRate,
  formatRatio,
} from "@/lib/service-overview"
import type { ServiceOverview } from "@/types"

export function ServiceEndpointsTable({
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
  const unit = overview.metric.unit ?? overview.summary.latency_unit
  const endpoints = overview.endpoints
  const statusCodesIncomplete =
    overview.coverage.status_codes !== null &&
    overview.coverage.status_codes !== "complete"

  return (
    <div className="rounded-md border">
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>Method</TableHead>
            <TableHead>Route</TableHead>
            <TableHead className="text-right">Requests</TableHead>
            <TableHead className="text-right">Rate</TableHead>
            <TableHead className="text-right">5xx</TableHead>
            <TableHead className="text-right">5xx %</TableHead>
            <TableHead className="text-right">p50</TableHead>
            <TableHead className="text-right">p90</TableHead>
            <TableHead className="text-right">p99</TableHead>
            <TableHead>Drilldown</TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {endpoints.length === 0 ? (
            <TableRow>
              <TableCell
                colSpan={10}
                className="py-8 text-center text-muted-foreground"
              >
                No endpoints in this range.
              </TableCell>
            </TableRow>
          ) : (
            endpoints.map((endpoint, index) => {
              const hasEndpointFilter =
                Boolean(endpoint.method) && Boolean(endpoint.route)
              const tracesHref = buildExploreHref({
                service,
                from,
                to,
                signal: "span",
                method: endpoint.method,
                route: endpoint.route,
              })
              const logsHref = buildExploreHref({
                service,
                from,
                to,
                signal: "log",
                method: endpoint.method,
                route: endpoint.route,
              })
              return (
                <TableRow key={`${endpoint.method ?? "none"}-${endpoint.route ?? "none"}-${index}`}>
                  <TableCell className="font-mono text-xs">
                    {endpoint.method ?? (
                      <span className="text-muted-foreground italic">
                        Unknown method
                      </span>
                    )}
                  </TableCell>
                  <TableCell className="font-mono text-xs">
                    {endpoint.route ?? (
                      <span className="text-muted-foreground italic">
                        Unknown route
                      </span>
                    )}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatCount(endpoint.requests)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatRate(endpoint.request_rate)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {statusCodesIncomplete
                      ? "—"
                      : formatCount(endpoint.error_5xx_count)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {statusCodesIncomplete
                      ? "—"
                      : formatRatio(endpoint.error_5xx_ratio)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatLatency(endpoint.latency_p50, unit)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatLatency(endpoint.latency_p90, unit)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatLatency(endpoint.latency_p99, unit)}
                  </TableCell>
                  <TableCell>
                    {hasEndpointFilter ? (
                      <div className="flex items-center gap-1">
                        <Button
                          variant="ghost"
                          size="xs"
                          render={<Link href={tracesHref} />}
                        >
                          Traces
                        </Button>
                        <Button
                          variant="ghost"
                          size="xs"
                          render={<Link href={logsHref} />}
                        >
                          Logs
                        </Button>
                      </div>
                    ) : (
                      <span
                        className="text-xs text-muted-foreground"
                        title="Cannot build an endpoint-scoped drilldown without http.request.method and http.route."
                      >
                        Endpoint filter unavailable
                      </span>
                    )}
                  </TableCell>
                </TableRow>
              )
            })
          )}
        </TableBody>
      </Table>
    </div>
  )
}
