import { Link } from "@inertiajs/react"

import ApplicationLayout from "@/components/layouts/application-layout"
import { ResultsError } from "@/components/results"
import { Skeleton } from "@/components/ui/skeleton"
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table"
import { useServicesQuery } from "@/hooks/use-services-query"
import { formatRelativeTime, useNow } from "@/lib/datetime"

export default function Services() {
  const { services, isLoading, error } = useServicesQuery({ staleTime: 0 })
  const now = useNow(30_000)

  return (
    <ApplicationLayout title="Services">
      <div className="space-y-4">
        <div>
          <h1 className="text-lg font-semibold">Services</h1>
          <p className="text-sm text-muted-foreground">
            Services discovered from recently ingested telemetry.
          </p>
        </div>

        {error instanceof Error ? (
          <ResultsError message={error.message} />
        ) : isLoading ? (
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
          <div className="rounded-md border">
            <Table>
              <TableHeader>
                <TableRow>
                  <TableHead>Name</TableHead>
                  <TableHead className="w-48">Last Seen</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {services.map((service) => (
                  <TableRow key={service.name}>
                    <TableCell>
                      <Link
                        href={`/services/${encodeURIComponent(service.name)}`}
                        className="font-mono text-sm font-medium hover:underline"
                      >
                        {service.name}
                      </Link>
                    </TableCell>
                    <TableCell className="text-sm text-muted-foreground">
                      {formatRelativeTime(service.last_seen_at ?? null, now)}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </div>
        )}
      </div>
    </ApplicationLayout>
  )
}
