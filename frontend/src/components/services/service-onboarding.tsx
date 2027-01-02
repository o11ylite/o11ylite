import { useState } from "react"
import { AlertTriangle, ChevronDown, ExternalLink } from "lucide-react"

import { Button, buttonVariants } from "@/components/ui/button"
import {
  Card,
  CardContent,
  CardHeader,
  CardTitle,
} from "@/components/ui/card"
import {
  APPLICATION_SETUP_GUIDE_URL,
  OBI_SETUP_GUIDE_URL,
} from "@/lib/docs-links"
import { activitySourceLabel } from "@/lib/service-overview"
import { cn } from "@/lib/utils"
import type {
  ServiceActivityDetail,
  ServiceActivityKind,
  ServiceOverview,
  ServiceSummaryEntry,
} from "@/types"

const SERVER_METRIC_BY_KIND: Partial<Record<ServiceActivityKind, string>> = {
  http_server: "http.server.request.duration",
  rpc_server: "rpc.server.call.duration",
  messaging_consumer: "messaging.process.duration",
}

function DocsButton({
  href,
  children,
  variant = "outline",
}: {
  href: string
  children: React.ReactNode
  variant?: "default" | "outline"
}) {
  return (
    <a
      href={href}
      target="_blank"
      rel="noreferrer"
      className={buttonVariants({ variant, size: "sm" })}
    >
      {children}
      <ExternalLink className="ml-1 size-3" aria-hidden="true" />
    </a>
  )
}

export function DocsActions({ showObi = true }: { showObi?: boolean }) {
  return (
    <div className="flex flex-wrap gap-2">
      {showObi && (
        <DocsButton href={OBI_SETUP_GUIDE_URL} variant="default">
          OBI setup guide
        </DocsButton>
      )}
      <DocsButton href={APPLICATION_SETUP_GUIDE_URL}>
        Configure SDK / Collector
      </DocsButton>
    </div>
  )
}

export function ServicesEmptyState() {
  return (
    <Card>
      <CardHeader>
        <CardTitle>No services discovered yet</CardTitle>
      </CardHeader>
      <CardContent className="space-y-4 text-sm">
        <p className="text-muted-foreground">
          Services appear after O11yLite receives OTLP telemetry with a{" "}
          <code className="font-mono text-xs">service.name</code> resource
          attribute. The Services view needs server-side RED metrics for HTTP,
          RPC/gRPC, or messaging activity (or traces as a fallback).
        </p>
        <ul className="list-disc space-y-1 pl-5 text-muted-foreground">
          <li>
            <span className="font-medium text-foreground">
              Existing SDK or Collector:
            </span>{" "}
            works if it emits server-side activity metrics such as{" "}
            <code className="font-mono text-xs">
              http.server.request.duration
            </code>
            ,{" "}
            <code className="font-mono text-xs">
              rpc.server.call.duration
            </code>
            , or{" "}
            <code className="font-mono text-xs">
              messaging.process.duration
            </code>
            .
          </li>
          <li>
            <span className="font-medium text-foreground">
              Zero-code on Kubernetes:
            </span>{" "}
            use OpenTelemetry eBPF Instrumentation (OBI) to collect HTTP and
            gRPC metrics and traces without changing application code.
          </li>
        </ul>
        <DocsActions />
      </CardContent>
    </Card>
  )
}

function serviceIsSpansOnly(service: ServiceSummaryEntry): boolean {
  return (
    service.coverage.status === "ok" &&
    service.activities.length > 0 &&
    service.activities.every(
      (activity) =>
        (activity.provenance.source ?? activity.coverage.source) !== "metrics",
    )
  )
}

export function ServicesCoverageNotice({
  services,
}: {
  services: ServiceSummaryEntry[]
}) {
  const [expandedOverride, setExpandedOverride] = useState<boolean | null>(
    null,
  )
  const noActivitySource = services.filter(
    (service) =>
      service.coverage.status === "missing_activity_source" ||
      (service.coverage.status === "ok" && service.activities.length === 0),
  )
  const noTelemetry = services.filter(
    (service) =>
      service.coverage.status === "stale" ||
      service.coverage.status === "no_data",
  )
  const spansOnly = services.filter(serviceIsSpansOnly)

  if (
    noActivitySource.length === 0 &&
    noTelemetry.length === 0 &&
    spansOnly.length === 0
  ) {
    return null
  }

  const allServicesAffected =
    noActivitySource.length + noTelemetry.length + spansOnly.length ===
    services.length
  const expanded = expandedOverride ?? allServicesAffected

  const title =
    noActivitySource.length > 0
      ? noActivitySource.length === services.length
        ? "No services have supported request metrics yet"
        : "Some services have no supported request metrics"
      : noTelemetry.length > 0
        ? noTelemetry.length === services.length
          ? "No telemetry in the selected time range"
          : "Some services have no telemetry in this range"
        : "Some services lack server-side metrics"

  const details: string[] = []
  if (noActivitySource.length > 0) {
    details.push(
      noActivitySource.length === services.length
        ? "Telemetry is present, but no service has server-side HTTP, RPC/gRPC, or messaging metrics (or traces as a fallback) in this range."
        : "Some services have telemetry in range but no server-side HTTP, RPC/gRPC, or messaging metrics (or traces as a fallback).",
    )
  }
  if (noTelemetry.length > 0) {
    if (noActivitySource.length > 0 || spansOnly.length > 0) {
      details.push(
        "Other services have no telemetry in this range; widen the time range if they are still active, or check their OTLP export and service.name.",
      )
    } else {
      details.push(
        noTelemetry.length === services.length
          ? "No telemetry was received for these services in this range. Widen the time range if they are still active, or check their OTLP export and service.name."
          : "Some services have no telemetry in this range; widen the time range or check their OTLP export and service.name.",
      )
    }
  }
  if (spansOnly.length > 0) {
    details.push(
      noActivitySource.length > 0 || noTelemetry.length > 0
        ? "Some services are showing data from traces without server-side metrics."
        : "Some services are showing data from traces because no server-side HTTP, RPC/gRPC, or messaging metrics were found in this range.",
    )
  }

  return (
    <div
      role="status"
      className="rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm"
    >
      <div className="flex items-start gap-2">
        <AlertTriangle
          className="mt-0.5 size-4 shrink-0"
          aria-hidden="true"
        />
        <div className="min-w-0 flex-1 space-y-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <p className="font-medium">{title}</p>
            <Button
              type="button"
              variant="ghost"
              size="xs"
              aria-expanded={expanded}
              aria-controls="services-coverage-notice-details"
              onClick={() => setExpandedOverride(!expanded)}
            >
              {expanded ? "Hide details" : "Coverage details"}
              <ChevronDown
                className={cn(
                  "size-3.5 transition-transform",
                  expanded && "rotate-180",
                )}
                aria-hidden="true"
              />
            </Button>
          </div>
          {expanded && (
            <div
              id="services-coverage-notice-details"
              className="space-y-2"
            >
              <div className="space-y-1">
                {details.map((detail) => (
                  <p key={detail}>{detail}</p>
                ))}
                <p>
                  Existing SDK or Collector instrumentation works if it emits
                  the required server metrics; for zero-code HTTP/gRPC on
                  Kubernetes, use OBI. See the Coverage column for per-service
                  details.
                </p>
              </div>
              <DocsActions />
            </div>
          )}
        </div>
      </div>
    </div>
  )
}

interface GuidanceSection {
  key: string
  title: string
  body: React.ReactNode
}

function coverageGuidance(
  overview: ServiceOverview,
  activity?: ServiceActivityDetail | null,
): { sections: GuidanceSection[]; showObi: boolean } {
  const { coverage } = overview
  const sections: GuidanceSection[] = []
  let showObi = true

  if (coverage.status === "missing_activity_source") {
    sections.push({
      key: "activity-source",
      title: "No supported RED activity found",
      body: (
        <>
          The Services view reads server-side{" "}
          <code className="font-mono text-xs">
            http.server.request.duration
          </code>
          ,{" "}
          <code className="font-mono text-xs">
            rpc.server.call.duration
          </code>
          , or{" "}
          <code className="font-mono text-xs">
            messaging.process.duration
          </code>{" "}
          metrics, or falls back to observed traces. Existing SDK or
          Collector instrumentation works if it emits those server-side metrics
          with the required request attributes; for zero-code HTTP/gRPC on
          Kubernetes, use OBI.
        </>
      ),
    })
  } else if (coverage.status === "no_data") {
    sections.push({
      key: "telemetry",
      title: "Send telemetry for this service",
      body: (
        <>
          No OTLP telemetry was received for this service in this range. Check
          that it exports telemetry with a{" "}
          <code className="font-mono text-xs">service.name</code> resource
          attribute and sends server-side HTTP, RPC/gRPC, or messaging metrics
          (or traces as a fallback). Existing SDK or Collector instrumentation works if
          it emits the required server metrics; for zero-code HTTP/gRPC on
          Kubernetes, use OBI.
        </>
      ),
    })
  } else if (coverage.status === "stale") {
    sections.push({
      key: "telemetry",
      title: "No telemetry in this range",
      body: (
        <>
          Widen the time range if the service still exports telemetry;
          otherwise check its OTLP export. The Services view needs server-side
          HTTP, RPC/gRPC, or messaging metrics (or traces as a fallback). Existing SDK
          or Collector instrumentation works if it emits the required server
          metrics; for zero-code HTTP/gRPC on Kubernetes, use OBI.
        </>
      ),
    })
  } else {
    const source = activity
      ? (activity.provenance.source ?? activity.coverage.source)
      : null
    if (activity && source === "spans") {
      const metric = SERVER_METRIC_BY_KIND[activity.kind]
      if (activity.kind === "generic") {
        sections.push({
          key: "server-metrics",
          title: "No server-side metric for these spans",
          body: (
            <>
              Showing {activity.label} from {activitySourceLabel(activity)}. No
              server-side activity metric was found, and these server spans are
              not classified as HTTP, RPC/gRPC, or messaging. Emit HTTP,
              RPC/gRPC, or messaging server metrics from your existing SDK or
              Collector, or use OBI for zero-code HTTP/gRPC on Kubernetes.
            </>
          ),
        })
      } else if (metric) {
        showObi = activity.kind !== "messaging_consumer"
        sections.push({
          key: "server-metrics",
          title: `Add server-side ${activity.label} metrics`,
          body: (
            <>
              Showing {activity.label} from {activitySourceLabel(activity)}{" "}
              because no <code className="font-mono text-xs">{metric}</code>{" "}
              metric was found in this range. Counts from traces are approximate
              and not extrapolated. Emit{" "}
              <code className="font-mono text-xs">{metric}</code> from your
              existing SDK or Collector to get complete metrics
              {showObi
                ? ", or use OBI for zero-code HTTP/gRPC on Kubernetes."
                : ". OBI covers HTTP/gRPC traffic only."}
            </>
          ),
        })
      }
    }
    if (!coverage.traces) {
      sections.push({
        key: "traces",
        title: "Traces are missing",
        body: (
          <>
            No traces were found for this service in this range, so trace
            drilldowns and latest-trace links are unavailable. Enable OTLP
            tracing in your existing SDK or Collector; on Kubernetes, OBI can
            also export traces for HTTP/gRPC without code changes.
          </>
        ),
      })
    }
  }

  return { sections, showObi }
}

export function ServiceCoverageGuidance({
  overview,
  activity,
}: {
  overview: ServiceOverview
  activity?: ServiceActivityDetail | null
}) {
  const { sections, showObi } = coverageGuidance(overview, activity)
  if (sections.length === 0) return null

  return (
    <section
      aria-label="Service setup guidance"
      className="space-y-3 text-sm"
    >
      <div className="space-y-3">
        {sections.map((section) => (
          <div key={section.key} className="space-y-1">
            <p className="font-medium">{section.title}</p>
            <p className="text-muted-foreground">{section.body}</p>
          </div>
        ))}
      </div>
      <DocsActions showObi={showObi} />
    </section>
  )
}
