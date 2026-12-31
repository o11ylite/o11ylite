import ApplicationLayout from "@/components/layouts/application-layout"
import { ResultsError } from "@/components/results"
import { ServicesOverviewTable } from "@/components/services/services-overview-table"
import { Skeleton } from "@/components/ui/skeleton"
import { useServicesSummary } from "@/hooks/use-services-summary"
import { useTimeRange } from "@/hooks/use-time-range"

export default function Services() {
  const { from, to, live } = useTimeRange()
  const { data, isLoading, error } = useServicesSummary({ from, to, live })
  const services = data?.services ?? []

  return (
    <ApplicationLayout title="Services" showTimeRange>
      <div className="space-y-4">
        <div>
          <h1 className="text-lg font-semibold">Services</h1>
          <p className="text-sm text-muted-foreground">
            Per-activity RED signals — requests, messages, and operations — with
            error rate, latency p99, and telemetry coverage. Activity kinds are
            shown separately and never summed.
          </p>
        </div>

        {error instanceof Error ? (
          <ResultsError message={error.message} />
        ) : isLoading || !data ? (
          <div className="space-y-2" aria-label="Loading services">
            <Skeleton className="h-10 w-full" />
            <Skeleton className="h-10 w-full" />
            <Skeleton className="h-10 w-full" />
          </div>
        ) : services.length === 0 ? (
          <div className="rounded-md border px-4 py-10 text-center text-sm text-muted-foreground">
            No services discovered yet. Send OTLP telemetry with a
            <span className="font-mono"> service.name</span> resource attribute.
          </div>
        ) : (
          <ServicesOverviewTable
            services={services}
            from={from}
            to={to}
            live={live}
          />
        )}
      </div>
    </ApplicationLayout>
  )
}
