import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { TimeSeriesChart } from "@/components/results/time-series/time-series-chart"
import { latencyUnit } from "@/lib/service-overview"
import type {
  ServiceActivityDetail,
  ServiceOverview,
  TimeSeriesQueryResult,
} from "@/types"

function rateChartData(
  activity: ServiceActivityDetail,
  window: ServiceOverview["window"],
): TimeSeriesQueryResult {
  return {
    bucket_ms: window.bucket_ms,
    start_ms: window.start_ms,
    end_ms: window.end_ms,
    series: [
      {
        labels: {},
        name: `${activity.unit}/s`,
        data: activity.series.map((point) => ({
          timestamp: point.timestamp,
          value: point.rate,
        })),
      },
    ],
  }
}

function latencyChartData(
  activity: ServiceActivityDetail,
  window: ServiceOverview["window"],
): TimeSeriesQueryResult | null {
  const unit = latencyUnit(activity.summary, activity.provenance)
  const quantiles = [
    { key: "latency_p50", name: "Latency p50" },
    { key: "latency_p90", name: "Latency p90" },
    { key: "latency_p99", name: "Latency p99" },
  ] as const

  const series = quantiles
    .map(({ key, name }) => ({
      labels: {},
      name,
      unit,
      data: activity.series.flatMap((point) =>
        point[key] == null
          ? []
          : [{ timestamp: point.timestamp, value: point[key] }],
      ),
    }))
    .filter((series) => series.data.length > 0)

  if (series.length === 0) return null

  return {
    bucket_ms: window.bucket_ms,
    start_ms: window.start_ms,
    end_ms: window.end_ms,
    series,
  }
}

export function ServiceOverviewCharts({
  activity,
  window,
}: {
  activity: ServiceActivityDetail
  window: ServiceOverview["window"]
}) {
  if (activity.series.length === 0) return null
  const latency = latencyChartData(activity, window)

  return (
    <div className="grid gap-4 lg:grid-cols-2">
      <Card>
        <CardHeader>
          <CardTitle className="text-sm font-medium">
            {activity.rate_label} over time
          </CardTitle>
        </CardHeader>
        <CardContent>
          <TimeSeriesChart
            data={rateChartData(activity, window)}
            containerClassName="h-[220px] w-full px-2 pb-2 pt-1 touch-pan-y"
          />
        </CardContent>
      </Card>

      {latency && (
        <Card>
          <CardHeader>
            <CardTitle className="text-sm font-medium">
              {activity.latency_label} quantiles over time
            </CardTitle>
          </CardHeader>
          <CardContent>
            <TimeSeriesChart
              data={latency}
              containerClassName="h-[220px] w-full px-2 pb-2 pt-1 touch-pan-y"
            />
          </CardContent>
        </Card>
      )}
    </div>
  )
}
