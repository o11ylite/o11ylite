import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { TimeSeriesChart } from "@/components/results/time-series/time-series-chart"
import { latencyUnit } from "@/lib/service-overview"
import type { ServiceOverview, TimeSeriesQueryResult } from "@/types"

function rateChartData(overview: ServiceOverview): TimeSeriesQueryResult {
  return {
    bucket_ms: overview.window.bucket_ms,
    start_ms: overview.window.start_ms,
    end_ms: overview.window.end_ms,
    series: [
      {
        labels: {},
        name: "Requests/s",
        data: overview.series.map((point) => ({
          timestamp: point.timestamp,
          value: point.request_rate,
        })),
      },
    ],
  }
}

function latencyChartData(overview: ServiceOverview): TimeSeriesQueryResult | null {
  const unit = latencyUnit(overview.summary, overview.provenance)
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
      data: overview.series.flatMap((point) =>
        point[key] == null
          ? []
          : [{ timestamp: point.timestamp, value: point[key] }],
      ),
    }))
    .filter((series) => series.data.length > 0)

  if (series.length === 0) return null

  return {
    bucket_ms: overview.window.bucket_ms,
    start_ms: overview.window.start_ms,
    end_ms: overview.window.end_ms,
    series,
  }
}

export function ServiceOverviewCharts({ overview }: { overview: ServiceOverview }) {
  if (overview.series.length === 0) return null
  const latency = latencyChartData(overview)

  return (
    <div className="grid gap-4 lg:grid-cols-2">
      <Card>
        <CardHeader>
          <CardTitle className="text-sm font-medium">Request rate over time</CardTitle>
        </CardHeader>
        <CardContent>
          <TimeSeriesChart
            data={rateChartData(overview)}
            containerClassName="h-[220px] w-full px-2 pb-2 pt-1 touch-pan-y"
          />
        </CardContent>
      </Card>

      {latency && (
        <Card>
          <CardHeader>
            <CardTitle className="text-sm font-medium">
              Request latency quantiles over time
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
