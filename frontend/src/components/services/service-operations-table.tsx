import { Link } from "@inertiajs/react"

import { Badge } from "@/components/ui/badge"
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
  latencyUnit,
  operationExploreFilters,
  operationTraceFilters,
  protocolLabel,
  signalInfo,
} from "@/lib/service-overview"
import type { ServiceOverview } from "@/types"

import { RedSignalInfo } from "./red-signal-info"

export function ServiceOperationsTable({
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
  const unit = latencyUnit(overview.summary, overview.provenance)
  const operations = overview.operations
  const errorIncomplete =
    overview.coverage.error_status !== null &&
    overview.coverage.error_status !== "complete"
  const errorInfo = signalInfo(overview, "error")
  const latencyInfo = signalInfo(overview, "latency")

  return (
    <div className="rounded-md border">
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>Operation</TableHead>
            <TableHead
              className={
                overview.coverage.source === "spans"
                  ? "whitespace-normal text-right"
                  : "text-right"
              }
            >
              {overview.coverage.source === "spans"
                ? "Requests (sampled)"
                : "Requests"}
            </TableHead>
            <TableHead className="text-right">Request rate</TableHead>
            <TableHead className="text-right">Error count</TableHead>
            <TableHead className="text-right">
              <div className="inline-flex items-center justify-end gap-1">
                <span>Error rate</span>
                <RedSignalInfo info={errorInfo} />
              </div>
            </TableHead>
            <TableHead className="text-right">Latency p50</TableHead>
            <TableHead className="text-right">Latency p90</TableHead>
            <TableHead className="text-right">
              <div className="inline-flex items-center justify-end gap-1">
                <span>Latency p99</span>
                <RedSignalInfo info={latencyInfo} />
              </div>
            </TableHead>
            <TableHead>Drilldown</TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {operations.length === 0 ? (
            <TableRow>
              <TableCell
                colSpan={9}
                className="py-8 text-center text-muted-foreground"
              >
                No operations in this range.
              </TableCell>
            </TableRow>
          ) : (
            operations.map((operation, index) => {
              const filters = operationExploreFilters(operation)
              const traceFilters = operationTraceFilters(operation)
              const tracesHref =
                traceFilters == null
                  ? null
                  : buildExploreHref({
                      service,
                      from,
                      to,
                      signal: "span",
                      filters: traceFilters,
                    })
              const logsHref =
                filters == null || operation.protocol === "span"
                  ? null
                  : buildExploreHref({
                      service,
                      from,
                      to,
                      signal: "log",
                      filters,
                    })
              const errorCount =
                errorIncomplete || operation.error_count == null
                  ? "—"
                  : formatCount(operation.error_count)
              const errorRate =
                errorIncomplete || operation.error_rate == null
                  ? "—"
                  : formatRatio(operation.error_rate)
              const errorCountTitle =
                operation.client_error_count != null
                  ? `${formatCount(operation.client_error_count)} client errors (4xx) excluded from Error rate`
                  : undefined
              return (
                <TableRow
                  key={`${operation.protocol}-${operation.operation ?? "unknown"}-${index}`}
                >
                  <TableCell>
                    <div className="flex items-center gap-2">
                      <Badge variant="outline">
                        {protocolLabel(operation.protocol)}
                      </Badge>
                      <span className="font-mono text-xs">
                        {operation.operation ?? (
                          <span className="text-muted-foreground italic">
                            Unknown operation
                          </span>
                        )}
                      </span>
                    </div>
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatCount(operation.requests)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatRate(operation.request_rate)}
                  </TableCell>
                  <TableCell
                    className="text-right tabular-nums"
                    title={errorCountTitle}
                  >
                    {errorCount}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {errorRate}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatLatency(operation.latency_p50, unit)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatLatency(operation.latency_p90, unit)}
                  </TableCell>
                  <TableCell className="text-right tabular-nums">
                    {formatLatency(operation.latency_p99, unit)}
                  </TableCell>
                  <TableCell>
                    {filters != null ? (
                      <div className="flex items-center gap-1">
                        <Button
                          variant="ghost"
                          size="xs"
                          render={<Link href={tracesHref!} />}
                        >
                          Traces
                        </Button>
                        {logsHref ? (
                          <Button
                            variant="ghost"
                            size="xs"
                            render={<Link href={logsHref} />}
                          >
                            Logs
                          </Button>
                        ) : (
                          <span
                            className="text-xs text-muted-foreground"
                            title="Logs are not correlated to span names; open a trace or use Explore to find logs."
                          >
                            Logs unavailable
                          </span>
                        )}
                      </div>
                    ) : (
                      <span
                        className="text-xs text-muted-foreground"
                        title="Cannot build an operation-scoped drilldown without complete HTTP method/route, RPC service/method, or span name fields."
                      >
                        Operation filter unavailable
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
