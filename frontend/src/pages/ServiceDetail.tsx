import { useState } from "react"
import { usePage } from "@inertiajs/react"

import ApplicationLayout from "@/components/layouts/application-layout"
import { ResultsError } from "@/components/results"
import { ServiceCoveragePanel } from "@/components/services/service-coverage"
import { ServiceObservedDependencies } from "@/components/services/service-observed-dependencies"
import { ServiceOverviewCharts } from "@/components/services/service-overview-charts"
import { ServiceOperationsTable } from "@/components/services/service-operations-table"
import { ServiceSummaryCards } from "@/components/services/service-summary-cards"
import { ServiceTypeBadge } from "@/components/services/service-type-icon"
import { Button } from "@/components/ui/button"
import { Skeleton } from "@/components/ui/skeleton"
import { useServiceOverview } from "@/hooks/use-service-overview"
import { useTimeRange } from "@/hooks/use-time-range"

function activityKindFromUrl(url: string): string | null {
  try {
    return new URL(url, "https://localhost").searchParams.get("activity")
  } catch {
    return null
  }
}

export default function ServiceDetail() {
  const page = usePage<{ service_name: string }>()
  const { service_name } = page.props
  const { from, to, live, liveInterval, liveParam } = useTimeRange()
  const [selectedKind, setSelectedKind] = useState<string | null>(() =>
    activityKindFromUrl(page.url),
  )
  const { overview, isLoading, error } = useServiceOverview({
    service: service_name,
    from,
    to,
    live,
    liveInterval,
  })

  const selectedActivity =
    overview?.activities.find((activity) => activity.kind === selectedKind) ??
    overview?.activities[0]

  const title = [
    { label: "Services", href: "/services" },
    { label: service_name },
  ]

  return (
    <ApplicationLayout title={title} showTimeRange liveRefresh>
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
            <div className="flex flex-wrap items-center gap-2">
              <h1 className="font-mono text-lg font-semibold">{service_name}</h1>
              <ServiceTypeBadge
                type={overview.type}
                typeSource={overview.type_source}
                typeConfidence={overview.type_confidence}
              />
            </div>
            <ServiceCoveragePanel
              overview={overview}
              activity={selectedActivity}
              service={service_name}
              from={from}
              to={to}
            />
            <ServiceObservedDependencies
              observed={overview.observed_dependencies}
              from={from}
              to={to}
              liveParam={liveParam}
            />
            {overview.coverage.status === "ok" && selectedActivity && (
              <>
                {overview.activities.length > 1 && (
                  <div
                    className="flex flex-wrap items-center gap-2"
                    role="group"
                    aria-label="Service activities"
                  >
                    {overview.activities.map((activity) => (
                      <Button
                        key={activity.kind}
                        type="button"
                        size="sm"
                        variant={
                          activity.kind === selectedActivity.kind
                            ? "default"
                            : "outline"
                        }
                        aria-pressed={activity.kind === selectedActivity.kind}
                        onClick={() => setSelectedKind(activity.kind)}
                      >
                        {activity.label}
                      </Button>
                    ))}
                  </div>
                )}
                <ServiceSummaryCards activity={selectedActivity} />
                <ServiceOverviewCharts
                  activity={selectedActivity}
                  window={overview.window}
                />
                <ServiceOperationsTable
                  activity={selectedActivity}
                  service={service_name}
                  from={from}
                  to={to}
                  logsAvailable={overview.coverage.logs}
                />
              </>
            )}
          </>
        )}
      </div>
    </ApplicationLayout>
  )
}
