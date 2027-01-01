import { usePage } from "@inertiajs/react"

import ApplicationLayout from "@/components/layouts/application-layout"
import { ResultsError } from "@/components/results"
import { ServiceCoveragePanel } from "@/components/services/service-coverage"
import { ServiceOverviewCharts } from "@/components/services/service-overview-charts"
import { ServiceOperationsTable } from "@/components/services/service-operations-table"
import { ServiceSummaryCards } from "@/components/services/service-summary-cards"
import { Skeleton } from "@/components/ui/skeleton"
import { useServiceOverview } from "@/hooks/use-service-overview"
import { useTimeRange } from "@/hooks/use-time-range"

export default function ServiceDetail() {
  const { service_name } = usePage<{ service_name: string }>().props
  const { from, to, live } = useTimeRange()
  const { overview, isLoading, error } = useServiceOverview({
    service: service_name,
    from,
    to,
    live,
  })

  const title = [
    { label: "Services", href: "/services" },
    { label: service_name },
  ]

  return (
    <ApplicationLayout title={title} showTimeRange>
      <div className="space-y-4">
        {error instanceof Error ? (
          <ResultsError message={error.message} />
        ) : isLoading || !overview ? (
          <div className="space-y-4" aria-label="Loading service overview">
            <Skeleton className="h-48 w-full" />
            <div className="grid gap-4 md:grid-cols-3">
              <Skeleton className="h-28 w-full" />
              <Skeleton className="h-28 w-full" />
              <Skeleton className="h-28 w-full" />
            </div>
          </div>
        ) : (
          <>
            <div>
              <h1 className="font-mono text-lg font-semibold">{service_name}</h1>
            </div>
            <ServiceCoveragePanel
              overview={overview}
              service={service_name}
              from={from}
              to={to}
            />
            {overview.coverage.status === "ok" && (
              <>
                <ServiceSummaryCards overview={overview} />
                <ServiceOverviewCharts overview={overview} />
                <ServiceOperationsTable
                  overview={overview}
                  service={service_name}
                  from={from}
                  to={to}
                />
              </>
            )}
          </>
        )}
      </div>
    </ApplicationLayout>
  )
}
