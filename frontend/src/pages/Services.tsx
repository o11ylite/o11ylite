import ApplicationLayout from "@/components/layouts/application-layout"
import { ResultsError } from "@/components/results"
import {
  ServicesCoverageNotice,
  ServicesEmptyState,
} from "@/components/services/service-onboarding"
import { ServicesOverviewTable } from "@/components/services/services-overview-table"
import { Skeleton } from "@/components/ui/skeleton"
import { useServicesSummary } from "@/hooks/use-services-summary"
import { useTimeRange } from "@/hooks/use-time-range"

export default function Services() {
  const { from, to, live, liveInterval, liveParam } = useTimeRange()
  const { data, isLoading, error } = useServicesSummary({
    from,
    to,
    live,
    liveInterval,
  })
  const services = data?.services ?? []

  return (
    <ApplicationLayout title="Services" showTimeRange liveRefresh>
      <div className="space-y-4">
        <div>
          <h1 className="text-lg font-semibold">Services</h1>
          <p className="text-sm text-muted-foreground">
            Per-activity RED signals — request rate, error rate, and latency
            p99 across HTTP, RPC/gRPC, and messaging. Each row is one service
            activity (services with no activity appear once). A service with
            multiple activities appears in multiple rows, and metrics are
            never summed across activities.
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
          <ServicesEmptyState />
        ) : (
          <div className="space-y-3">
            <ServicesCoverageNotice services={services} />
            <ServicesOverviewTable
              services={services}
              from={from}
              to={to}
              liveParam={liveParam}
            />
          </div>
        )}
      </div>
    </ApplicationLayout>
  )
}
