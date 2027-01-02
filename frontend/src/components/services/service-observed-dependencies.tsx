import { Link } from "@inertiajs/react"
import { AlertTriangle, ArrowRight, ExternalLink, Info } from "lucide-react"

import { Badge } from "@/components/ui/badge"
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from "@/components/ui/card"
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table"
import { formatDateTime } from "@/lib/datetime"
import {
  buildServiceHref,
  formatCount,
  formatLatency,
  formatRate,
  formatRatio,
} from "@/lib/service-overview"
import type { ServiceDependency, ServiceObservedDependencies } from "@/types"

import { ServiceDependencyGraph } from "./service-dependency-graph"

const OBI_TRACES_DOCS_URL =
  "https://github.com/o11ylite/o11ylite/blob/main/docs/kubernetes-otel-setup.md#optional-traces-and-context-propagation"

function failedLabel(dependency: ServiceDependency): string {
  if (
    dependency.error_status !== "complete" ||
    dependency.error_count == null ||
    dependency.error_rate == null
  ) {
    return "—"
  }
  return `${formatCount(dependency.error_count)} (${formatRatio(dependency.error_rate)})`
}

function failedTitle(dependency: ServiceDependency): string {
  if (dependency.error_status !== "complete") {
    return `Error status coverage is ${dependency.error_status}; failed calls are hidden.`
  }
  return `${formatCount(dependency.error_count ?? 0)} failed of ${formatCount(dependency.call_count)} observed calls.`
}

function latencyLabel(
  dependency: ServiceDependency,
  value: number | null,
): string {
  if (dependency.latency_status === "missing") return "—"
  return formatLatency(value, dependency.latency_unit)
}

function latencyTitle(
  dependency: ServiceDependency,
  quantile: "p50" | "p90" | "p99",
): string {
  const base = `Caller span duration ${quantile} (observed)`
  if (dependency.latency_status === "complete") return base
  return `${base}; latency available for ${formatCount(dependency.latency_observed_count)} of ${formatCount(dependency.call_count)} observed calls.`
}

function EmptyDependencies({ observed }: { observed: ServiceObservedDependencies }) {
  const missingTraces = observed.empty_reason === "missing_traces"
  const coverage = observed.coverage
  const traceSummary = coverage.traces
    ? `${formatCount(coverage.traces_in_range)} traces and ${formatCount(coverage.spans_in_range)} non-internal spans observed in range.`
    : "No trace spans were observed for this service in range."

  return (
    <div
      role="status"
      className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm"
    >
      {missingTraces ? (
        <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
      ) : (
        <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
      )}
      <div className="space-y-1">
        <p className="font-medium">
          {missingTraces
            ? "No trace spans to derive dependencies from."
            : "No cross-service trace links observed."}
        </p>
        <p>
          {missingTraces
            ? "Enable OBI traces or SDK tracing with context propagation to observe downstream calls."
            : "Traces exist for this service, but no matched parent-child spans cross a service boundary. This may be a leaf service, or trace context is not propagated between services."}
        </p>
        <p className="text-muted-foreground">{traceSummary}</p>
        <p>
          <a
            href={OBI_TRACES_DOCS_URL}
            target="_blank"
            rel="noreferrer"
            className="inline-flex items-center gap-1 font-medium underline underline-offset-4"
          >
            OBI traces and context propagation
            <ExternalLink className="size-3" aria-hidden="true" />
          </a>
        </p>
      </div>
    </div>
  )
}

export function ServiceObservedDependencies({
  observed,
  from,
  to,
  liveParam,
}: {
  observed?: ServiceObservedDependencies | null
  from: string
  to: string
  liveParam?: boolean
}) {
  if (!observed) return null

  const dependencies = observed.dependencies
  const coverage = observed.coverage
  const provenance = observed.provenance
  const hasPartialErrors = dependencies.some(
    (dependency) => dependency.error_status !== "complete",
  )
  const hasPartialLatency = dependencies.some(
    (dependency) => dependency.latency_status === "partial",
  )

  return (
    <Card role="region" aria-labelledby="observed-dependencies-title">
      <CardHeader>
        <div className="flex flex-wrap items-center gap-2">
          <CardTitle id="observed-dependencies-title">
            Observed dependencies
          </CardTitle>
          {dependencies.length > 0 && (
            <Badge variant="outline">Observed traces</Badge>
          )}
        </div>
        <CardDescription>
          Downstream services observed from parent-child trace spans. Observed
          trace evidence, not full request traffic.
        </CardDescription>
      </CardHeader>
      <CardContent className="space-y-4">
        {dependencies.length === 0 ? (
          <EmptyDependencies observed={observed} />
        ) : (
          <>
            <p className="text-xs text-muted-foreground">
              {formatCount(coverage.cross_service_edges)} observed{" "}
              {coverage.cross_service_edges === 1 ? "edge" : "edges"} across{" "}
              {formatCount(coverage.traces_in_range)} traces ·{" "}
              {formatCount(coverage.spans_in_range)} non-internal spans in range
            </p>
            <ServiceDependencyGraph
              sourceService={dependencies[0].source_service}
              dependencies={dependencies}
              from={from}
              to={to}
              liveParam={liveParam}
            />
            <h3 className="text-xs font-medium uppercase tracking-wide text-muted-foreground">
              Dependency details
            </h3>
            <div className="rounded-md border">
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>Dependency</TableHead>
                    <TableHead>Direction</TableHead>
                    <TableHead className="text-right">Observed calls</TableHead>
                    <TableHead className="text-right">Failed</TableHead>
                    <TableHead className="text-right">Call p50</TableHead>
                    <TableHead className="text-right">Call p90</TableHead>
                    <TableHead className="text-right">Call p99</TableHead>
                    <TableHead>Last observed</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {dependencies.map((dependency) => {
                    const href = buildServiceHref(
                      dependency.target_service,
                      from,
                      to,
                      liveParam,
                    )
                    return (
                      <TableRow
                        key={`${dependency.source_service}->${dependency.target_service}`}
                      >
                        <TableCell>
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className="font-mono text-xs text-muted-foreground">
                              {dependency.source_service}
                            </span>
                            <ArrowRight
                              className="size-3 text-muted-foreground"
                              aria-hidden="true"
                            />
                            <span className="sr-only">to</span>
                            <Link
                              href={href}
                              className="font-mono text-sm font-medium hover:underline"
                            >
                              {dependency.target_service}
                            </Link>
                          </div>
                        </TableCell>
                        <TableCell>
                          <Badge variant="outline">
                            {dependency.direction === "outbound"
                              ? "Outbound"
                              : dependency.direction}
                          </Badge>
                        </TableCell>
                        <TableCell className="text-right">
                          <div className="tabular-nums">
                            {formatCount(dependency.call_count)}
                          </div>
                          <div className="text-xs text-muted-foreground">
                            {formatRate(dependency.call_rate, "calls")}
                          </div>
                        </TableCell>
                        <TableCell
                          className="text-right tabular-nums"
                          title={failedTitle(dependency)}
                        >
                          {failedLabel(dependency)}
                        </TableCell>
                        <TableCell
                          className="text-right tabular-nums"
                          title={latencyTitle(dependency, "p50")}
                        >
                          {latencyLabel(dependency, dependency.latency_p50)}
                        </TableCell>
                        <TableCell
                          className="text-right tabular-nums"
                          title={latencyTitle(dependency, "p90")}
                        >
                          {latencyLabel(dependency, dependency.latency_p90)}
                        </TableCell>
                        <TableCell
                          className="text-right tabular-nums"
                          title={latencyTitle(dependency, "p99")}
                        >
                          {latencyLabel(dependency, dependency.latency_p99)}
                        </TableCell>
                        <TableCell>
                          {dependency.last_observed_at == null ? (
                            <span className="text-muted-foreground">—</span>
                          ) : (
                            <span
                              className="text-sm text-muted-foreground"
                              title={formatDateTime(dependency.last_observed_at)}
                            >
                              {formatDateTime(dependency.last_observed_at)}
                            </span>
                          )}
                        </TableCell>
                      </TableRow>
                    )
                  })}
                </TableBody>
              </Table>
            </div>
            {hasPartialErrors && (
              <p className="text-xs text-muted-foreground">
                Failed calls are hidden for dependencies without complete span
                status coverage.
              </p>
            )}
            {hasPartialLatency && (
              <p className="text-xs text-muted-foreground">
                Latency for some dependencies covers only observed calls with a
                recorded span duration.
              </p>
            )}
          </>
        )}
        <p className="text-xs text-muted-foreground">
          Evidence: trace parent-child spans (observed
          {provenance.approximate ? ", not extrapolated" : ""}). Client metrics
          and server.address are not used because proxies can forward the Host
          header.
        </p>
      </CardContent>
    </Card>
  )
}
