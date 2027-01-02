import { Link } from "@inertiajs/react"
import { AlertTriangle, ExternalLink } from "lucide-react"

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
import { useEventFieldsQuery } from "@/hooks/use-event-fields-query"
import {
  activityBadgeLabel,
  buildExploreHref,
  formatCount,
  formatLatency,
  formatRate,
  formatRatio,
  latencyUnit,
  operationExploreFilters,
  operationLogFilters,
  operationTraceFilters,
  signalInfo,
} from "@/lib/service-overview"
import { APPLICATION_SETUP_GUIDE_URL } from "@/lib/docs-links"
import type { ServiceActivityDetail } from "@/types"

import { RedSignalInfo } from "./red-signal-info"

function logsUnavailableReason(
  activity: ServiceActivityDetail,
  operation: ServiceActivityDetail["operations"][number],
  logsAvailable: boolean,
): string {
  if (!logsAvailable) {
    return "Logs coverage is missing for this service in the selected time range. Add a log pipeline to enable log drilldowns."
  }
  if (activity.kind === "messaging_consumer") {
    return "Logs are not reliably correlated to messaging operations; open a trace or use Explore to find logs."
  }
  const spanNameFallback =
    (activity.kind === "http_server" &&
      (!operation.http_method || !operation.http_route)) ||
    (activity.kind === "rpc_server" &&
      (!operation.rpc_service || !operation.rpc_method))
  if (activity.kind === "generic" || spanNameFallback) {
    return "Logs are not correlated to span names; open a trace or use Explore to find logs."
  }
  return "Logs are not available for this operation."
}

export function ServiceOperationsTable({
  activity,
  service,
  from,
  to,
  logsAvailable,
}: {
  activity: ServiceActivityDetail
  service: string
  from: string
  to: string
  logsAvailable: boolean
}) {
  const unit = latencyUnit(activity.summary, activity.provenance)
  const operations = activity.operations
  const { fields: eventFields, isLoading: eventFieldsLoading } =
    useEventFieldsQuery()
  const availableEventFields = eventFieldsLoading
    ? []
    : eventFields.map((field) => field.name)
  const errorIncomplete =
    activity.coverage.error_status !== "complete"
  const operationAttrsIncomplete =
    activity.coverage.operation_attrs !== "complete"
  const errorInfo = signalInfo(activity, "error")
  const latencyInfo = signalInfo(activity, "latency")
  const countHeaderBase =
    activity.unit.charAt(0).toUpperCase() + activity.unit.slice(1)
  const countHeader =
    activity.coverage.source === "spans"
      ? `${countHeaderBase} (from traces)`
      : countHeaderBase

  return (
    <div className="space-y-2">
      {operationAttrsIncomplete && (
        <p className="flex items-start gap-1.5 text-xs text-amber-700 dark:text-amber-400">
          <AlertTriangle
            className="mt-0.5 size-3.5 shrink-0"
            aria-hidden="true"
          />
          <span>
            Some operations are missing method, route, destination, or span
            name details. Partial entries stay listed; only operations with
            no identity appear as “Unknown operation”. 
            <a
              href={APPLICATION_SETUP_GUIDE_URL}
              target="_blank"
              rel="noreferrer"
              className="inline-flex items-center gap-0.5 underline underline-offset-4"
            >
              Configure SDK / Collector
              <ExternalLink className="size-3" aria-hidden="true" />
            </a>
          </span>
        </p>
      )}
      <div className="rounded-md border">
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>Operation</TableHead>
              <TableHead
                className={
                  activity.coverage.source === "spans"
                    ? "whitespace-normal text-right"
                    : "text-right"
                }
              >
                {countHeader}
              </TableHead>
              <TableHead className="text-right">{activity.rate_label}</TableHead>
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
                const filters = operationExploreFilters(
                  activity.kind,
                  operation,
                  availableEventFields,
                )
                const traceFilters = operationTraceFilters(
                  activity.kind,
                  operation,
                  availableEventFields,
                )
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
                const logFilters = operationLogFilters(activity.kind, operation)
                const logsHref =
                  !logsAvailable || logFilters == null
                    ? null
                    : buildExploreHref({
                        service,
                        from,
                        to,
                        signal: "log",
                        filters: logFilters,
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
                    key={`${activity.kind}-${operation.operation ?? "unknown"}-${index}`}
                  >
                    <TableCell>
                      <div className="flex items-center gap-2">
                        <Badge variant="outline">
                          {activityBadgeLabel(activity.kind)}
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
                      {formatCount(operation.count)}
                    </TableCell>
                    <TableCell className="text-right tabular-nums">
                      {formatRate(operation.rate, activity.unit)}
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
                      {filters != null && tracesHref != null ? (
                        <div className="flex items-center gap-1">
                          <Button
                            variant="ghost"
                            size="xs"
                            render={<Link href={tracesHref} />}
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
                              title={logsUnavailableReason(
                                activity,
                                operation,
                                logsAvailable,
                              )}
                            >
                              Logs unavailable
                            </span>
                          )}
                        </div>
                      ) : (
                        <span
                          className="text-xs text-muted-foreground"
                          title="Cannot build an operation-scoped drilldown without complete HTTP method/route, RPC service/method, messaging destination, or span name fields."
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
    </div>
  )
}
