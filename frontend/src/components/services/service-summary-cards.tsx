import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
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
