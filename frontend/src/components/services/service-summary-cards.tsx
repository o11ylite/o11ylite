import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import {
  formatCount,
  formatLatency,
  formatRate,
  formatRatio,
} from "@/lib/service-overview"
import type { ServiceOverview } from "@/types"

export function ServiceSummaryCards({ overview }: { overview: ServiceOverview }) {
  const { summary, metric } = overview
  const unit = metric.unit ?? summary.latency_unit
  const statusCodesIncomplete =
    overview.coverage.status_codes !== null &&
    overview.coverage.status_codes !== "complete"

  return (
    <div className="grid gap-4 md:grid-cols-3">
      <Card>
        <CardHeader>
          <CardTitle className="text-sm font-medium text-muted-foreground">
            Request rate
          </CardTitle>
        </CardHeader>
        <CardContent className="space-y-1">
          <div className="text-2xl font-semibold tabular-nums">
            {formatRate(summary.request_rate)}
          </div>
          <p className="text-xs text-muted-foreground">
            {formatCount(summary.requests)} requests in range
          </p>
        </CardContent>
      </Card>

      <Card>
        <CardHeader>
          <CardTitle className="text-sm font-medium text-muted-foreground">
            HTTP 5xx
          </CardTitle>
        </CardHeader>
        <CardContent className="space-y-1">
          <div className="text-2xl font-semibold tabular-nums">
            {statusCodesIncomplete
              ? "—"
              : formatRatio(summary.error_5xx_ratio)}
          </div>
          <p className="text-xs text-muted-foreground">
            {statusCodesIncomplete
              ? "Status code coverage incomplete"
              : `${formatCount(summary.error_5xx_count)} 5xx responses`}
          </p>
        </CardContent>
      </Card>

      <Card>
        <CardHeader>
          <CardTitle className="text-sm font-medium text-muted-foreground">
            Latency
          </CardTitle>
        </CardHeader>
        <CardContent>
          <dl className="grid grid-cols-3 gap-2 text-sm">
            <div>
              <dt className="text-xs text-muted-foreground">p50</dt>
              <dd className="font-semibold tabular-nums">
                {formatLatency(summary.latency_p50, unit)}
              </dd>
            </div>
            <div>
              <dt className="text-xs text-muted-foreground">p90</dt>
              <dd className="font-semibold tabular-nums">
                {formatLatency(summary.latency_p90, unit)}
              </dd>
            </div>
            <div>
              <dt className="text-xs text-muted-foreground">p99</dt>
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
