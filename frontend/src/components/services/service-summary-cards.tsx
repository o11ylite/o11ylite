import { AlertTriangle, ExternalLink } from "lucide-react"

import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { APPLICATION_SETUP_GUIDE_URL } from "@/lib/docs-links"
import {
  formatLatency,
  latencyUnit,
  signalInfo,
  summarizeActivityRate,
  summarizeError,
} from "@/lib/service-overview"
import type { ServiceActivityDetail } from "@/types"

import { RedSignalInfo } from "./red-signal-info"

export function ServiceSummaryCards({
  activity,
}: {
  activity: ServiceActivityDetail
}) {
  const { summary, provenance } = activity
  const unit = latencyUnit(summary, provenance)
  const rate = summarizeActivityRate(activity)
  const errors = summarizeError(activity)
  const errorCoverageNote =
    activity.coverage.error_status === "partial"
      ? "Some operations do not report error status, so error rate is hidden."
      : activity.coverage.error_status === "missing"
        ? "Error status is not reported, so error metrics are hidden."
        : null

  return (
    <div className="grid gap-4 md:grid-cols-3">
      <Card>
        <CardHeader>
          <div className="flex items-center gap-1">
            <CardTitle className="text-sm font-medium text-muted-foreground">
              {activity.rate_label}
            </CardTitle>
            <RedSignalInfo info={signalInfo(activity, "rate")} />
          </div>
        </CardHeader>
        <CardContent className="space-y-1">
          <div className="text-2xl font-semibold tabular-nums">
            {rate.value}
          </div>
          <p className="text-xs text-muted-foreground">{rate.detail}</p>
        </CardContent>
      </Card>

      <Card>
        <CardHeader>
          <div className="flex items-center gap-1">
            <CardTitle className="text-sm font-medium text-muted-foreground">
              Error rate
            </CardTitle>
            <RedSignalInfo info={signalInfo(activity, "error")} />
          </div>
        </CardHeader>
        <CardContent className="space-y-1">
          <div className="text-2xl font-semibold tabular-nums">
            {errors.value}
          </div>
          <p className="text-xs text-muted-foreground">{errors.detail}</p>
          {errors.secondary && (
            <p className="text-xs text-muted-foreground">{errors.secondary}</p>
          )}
          {errorCoverageNote && (
            <p className="flex items-start gap-1.5 text-xs text-amber-700 dark:text-amber-400">
              <AlertTriangle
                className="mt-0.5 size-3.5 shrink-0"
                aria-hidden="true"
              />
              <span>
                {errorCoverageNote}{" "}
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
        </CardContent>
      </Card>

      <Card>
        <CardHeader>
          <div className="flex items-center gap-1">
            <CardTitle className="text-sm font-medium text-muted-foreground">
              {activity.latency_label}
            </CardTitle>
            <RedSignalInfo info={signalInfo(activity, "latency")} />
          </div>
        </CardHeader>
        <CardContent>
          <dl className="grid grid-cols-3 gap-2 text-sm">
            <div>
              <dt className="text-xs text-muted-foreground">Latency p50</dt>
              <dd className="font-semibold tabular-nums">
                {formatLatency(summary.latency_p50, unit)}
              </dd>
            </div>
            <div>
              <dt className="text-xs text-muted-foreground">Latency p90</dt>
              <dd className="font-semibold tabular-nums">
                {formatLatency(summary.latency_p90, unit)}
              </dd>
            </div>
            <div>
              <dt className="text-xs text-muted-foreground">Latency p99</dt>
              <dd className="font-semibold tabular-nums">
                {formatLatency(summary.latency_p99, unit)}
              </dd>
            </div>
          </dl>
        </CardContent>
      </Card>
    </div>
  )
}
