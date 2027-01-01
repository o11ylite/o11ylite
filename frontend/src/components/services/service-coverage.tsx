import { useState } from "react"
import { Link } from "@inertiajs/react"
import { AlertTriangle, ChevronDown, ExternalLink, Info } from "lucide-react"

import {
  DocsActions,
  ServiceCoverageGuidance,
} from "@/components/services/service-onboarding"
import { Badge } from "@/components/ui/badge"
import { Button } from "@/components/ui/button"
import { formatDateTime } from "@/lib/datetime"
import {
  activitySourceLabel,
  buildExploreHref,
  buildServiceTraceHref,
  describeSignalSource,
  protocolLabel,
} from "@/lib/service-overview"
import { cn } from "@/lib/utils"
import type {
  ServiceActivityDetail,
  ServiceCoverageStatus,
  ServiceOverview,
} from "@/types"

const amberBadgeClass =
  "border-amber-500/40 bg-amber-500/10 text-amber-700 dark:text-amber-400"
const mutedBadgeClass = "text-muted-foreground"

function friendlyStatusLabel(status: ServiceCoverageStatus): string {
  switch (status) {
    case "ok":
      return "Activity available"
    case "missing_activity_source":
      return "Setup needed"
    case "stale":
      return "Stale"
    case "no_data":
      return "No data"
  }
}

function isSampledActivity(activity: ServiceActivityDetail | null | undefined) {
  return (
    activity != null &&
    (activity.coverage.source === "spans" ||
      activity.provenance.source === "spans")
  )
}

interface CoverageNotice {
  title: string
  body: string
  showObi: boolean
}

function coverageNotice(
  overview: ServiceOverview,
  activity?: ServiceActivityDetail | null,
): CoverageNotice | null {
  const { coverage } = overview
  switch (coverage.status) {
    case "missing_activity_source":
      return {
        title: "No supported request metrics or spans",
        body: "Telemetry is present, but no server-side HTTP, RPC/gRPC, or messaging metrics or spans were found. Request rate, error rate, and latency are unavailable. Install OBI for zero-code HTTP/gRPC metrics, or configure your SDK/Collector to emit server-side metrics.",
        showObi: true,
      }
    case "no_data":
      return {
        title: "No telemetry in this time range",
        body: "No OTLP telemetry was received for this service. Check that it exports telemetry with a service.name resource attribute and sends server-side metrics.",
        showObi: true,
      }
    case "stale":
      return {
        title: "No telemetry in this time range",
        body: coverage.last_activity_at
          ? `Last activity was ${formatDateTime(coverage.last_activity_at)}. Widen the time range if the service is still active, or check its OTLP export and service.name.`
          : "This service has telemetry outside the selected time range. Widen the time range if it is still active, or check its OTLP export and service.name.",
        showObi: true,
      }
  }

  if (!activity) return null

  if (isSampledActivity(activity)) {
    const showObi = activity.kind !== "messaging_consumer"
    if (activity.kind === "generic") {
      return {
        title: "Showing sampled server spans",
        body: "Counts and latency are approximate and not extrapolated. These server spans are not classified as HTTP, RPC/gRPC, or messaging. Emit server-side metrics from your SDK/Collector, or use OBI for zero-code HTTP/gRPC on Kubernetes.",
        showObi: true,
      }
    }
    if (activity.kind === "messaging_consumer") {
      return {
        title: "Showing sampled consumer spans",
        body: "Counts and processing latency are approximate and not extrapolated because no messaging metrics were found. Emit server-side messaging metrics from your SDK/Collector for complete data.",
        showObi: false,
      }
    }
    return {
      title: "Showing sampled server spans",
      body: "Counts and latency are approximate and not extrapolated because no server-side request metrics were found for this activity. Emit server-side metrics from your SDK/Collector, or use OBI for zero-code HTTP/gRPC on Kubernetes.",
      showObi,
    }
  }

  return null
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
  const [showDetails, setShowDetails] = useState(false)
  const { coverage, latest_trace } = overview
  const tracesHref = buildExploreHref({ service, from, to, signal: "span" })
  const logsHref = buildExploreHref({ service, from, to, signal: "log" })
  const traceFrom = new Date(overview.window.start_ms).toISOString()
  const traceTo = new Date(overview.window.end_ms).toISOString()
  const notice = coverageNotice(overview, activity)
  const sampled = isSampledActivity(activity)
  const operationAttrsIncomplete =
    activity != null && activity.coverage.operation_attrs !== "complete"
  const errorStatusIncomplete =
    activity != null && activity.coverage.error_status !== "complete"
  const hasCoverageGaps =
    notice != null ||
    coverage.status !== "ok" ||
    !coverage.traces ||
    !coverage.logs ||
    sampled ||
    operationAttrsIncomplete ||
    errorStatusIncomplete
  const provenanceSummary = activity ? (
    <>
      Source: {describeSignalSource(activity.provenance, activity.kind)}
      {activity.provenance.protocols.length > 0 &&
        ` · Protocols: ${activity.provenance.protocols
          .map(protocolLabel)
          .join(", ")}`}
      {activity.provenance.source_latency_units.length > 0 &&
        ` · Source latency units: ${activity.provenance.source_latency_units.join(", ")}`}
    </>
  ) : (
    <>Source: No activity source</>
  )

  return (
    <div className="space-y-3">
      {notice && (
        <div
          role="status"
          className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm"
        >
          <AlertTriangle
            className="mt-0.5 size-4 shrink-0"
            aria-hidden="true"
          />
          <div className="min-w-0 flex-1 space-y-2">
            <div className="space-y-1">
              <p className="font-medium">{notice.title}</p>
              <p>{notice.body}</p>
            </div>
            <DocsActions showObi={notice.showObi} />
          </div>
        </div>
      )}

      <div className="flex flex-wrap items-center justify-between gap-2">
        <Button
          type="button"
          variant="ghost"
          size="xs"
          aria-expanded={showDetails}
          aria-controls="service-coverage-details"
          title={
            hasCoverageGaps
              ? "Some telemetry signals are missing. View coverage details."
              : "View telemetry coverage and source details"
          }
          onClick={() => setShowDetails((open) => !open)}
        >
          <Info className="size-3.5" aria-hidden="true" />
          Coverage details
          {hasCoverageGaps && (
            <span
              className="size-1.5 rounded-full bg-amber-500"
              aria-hidden="true"
            />
          )}
          <ChevronDown
            className={cn(
              "size-3.5 transition-transform",
              showDetails && "rotate-180",
            )}
            aria-hidden="true"
          />
        </Button>
        <div className="flex flex-wrap items-center gap-1">
          <Button
            variant="ghost"
            size="sm"
            render={<Link href={tracesHref} />}
          >
            Browse traces
            <ExternalLink className="ml-1 size-3" aria-hidden="true" />
          </Button>
          <Button
            variant="ghost"
            size="sm"
            render={<Link href={logsHref} />}
          >
            Browse logs
            <ExternalLink className="ml-1 size-3" aria-hidden="true" />
          </Button>
          {latest_trace && (
            <Button
              variant="ghost"
              size="sm"
              render={
                <Link
                  href={buildServiceTraceHref(
                    latest_trace.trace_id,
                    traceFrom,
                    traceTo,
                  )}
                />
              }
            >
              Open latest trace
            </Button>
          )}
        </div>
      </div>

      {showDetails && (
        <section
          id="service-coverage-details"
          aria-label="Telemetry coverage details"
          className="space-y-3 rounded-md border bg-muted/20 px-3 py-3 text-sm"
        >
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-sm font-medium">Telemetry coverage</h2>
            <Badge
              variant="outline"
              className={cn(
                "font-normal",
                coverage.status === "ok"
                  ? mutedBadgeClass
                  : coverage.status === "no_data"
                    ? mutedBadgeClass
                    : amberBadgeClass,
              )}
            >
              {friendlyStatusLabel(coverage.status)}
            </Badge>
          </div>
          <dl className="grid gap-x-6 gap-y-1 sm:grid-cols-2">
            <div className="flex flex-wrap gap-x-1.5">
              <dt className="text-muted-foreground">Coverage status:</dt>
              <dd>{coverage.status}</dd>
            </div>
            <div className="flex flex-wrap gap-x-1.5">
              <dt className="text-muted-foreground">Activity source:</dt>
              <dd>
                {activity
                  ? activitySourceLabel(activity)
                  : "No activity source"}
              </dd>
            </div>
            <div className="flex flex-wrap gap-x-1.5">
              <dt className="text-muted-foreground">Traces:</dt>
              <dd>{coverage.traces ? "Available" : "Missing"}</dd>
            </div>
            <div className="flex flex-wrap gap-x-1.5">
              <dt className="text-muted-foreground">Logs:</dt>
              <dd>{coverage.logs ? "Available" : "Missing"}</dd>
            </div>
            {activity && (
              <>
                <div className="flex flex-wrap gap-x-1.5">
                  <dt className="text-muted-foreground">Operation attrs:</dt>
                  <dd>{activity.coverage.operation_attrs}</dd>
                </div>
                <div className="flex flex-wrap gap-x-1.5">
                  <dt className="text-muted-foreground">Error status:</dt>
                  <dd>{activity.coverage.error_status}</dd>
                </div>
              </>
            )}
          </dl>
          <p className="text-sm text-muted-foreground">{provenanceSummary}</p>
          {operationAttrsIncomplete && (
            <p className="text-xs text-muted-foreground">
              Some operations are missing HTTP method/route, RPC service/method,
              messaging destination, or span name. Partial identities keep the
              fields that are available; only operations with no operation
              identity appear under “Unknown operation”.
            </p>
          )}
          {errorStatusIncomplete && (
            <p className="text-xs text-muted-foreground">
              {activity?.coverage.error_status === "partial"
                ? "Some operations are missing error status attributes; error count and rate are hidden because partial coverage would undercount failures."
                : "Some operations are missing error status attributes; error metrics are omitted rather than reported as zero."}
            </p>
          )}
          <ServiceCoverageGuidance overview={overview} activity={activity} />
        </section>
      )}
    </div>
  )
}
