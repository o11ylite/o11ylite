import { useMemo, useState } from "react"
import { Link, router } from "@inertiajs/react"
import { ArrowDown, ArrowUp, ArrowUpDown, Search } from "lucide-react"

import { Badge } from "@/components/ui/badge"
import { Input } from "@/components/ui/input"
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table"
import { formatDateTime, formatRelativeTime, useNow } from "@/lib/datetime"
import {
  buildServiceHref,
  canDisplayErrorMetrics,
  coverageSortRank,
  describeServiceCoverage,
  formatCount,
  formatLatency,
  formatRate,
  formatRatio,
  type CoverageTone,
} from "@/lib/service-overview"
import { cn } from "@/lib/utils"
import type { ServiceSummaryEntry } from "@/types"

type SortKey =
  | "name"
  | "request_rate"
  | "error_5xx_ratio"
  | "latency_p99"
  | "coverage"
  | "last_telemetry_at"

type SortDirection = "asc" | "desc"

interface SortState {
  key: SortKey
  direction: SortDirection
}

const DEFAULT_SORT: SortState = { key: "name", direction: "asc" }

function sortValue(service: ServiceSummaryEntry, key: SortKey): string | number | null {
  switch (key) {
    case "name":
      return service.name.toLowerCase()
    case "request_rate":
      return service.summary.request_rate
    case "error_5xx_ratio":
      return canDisplayErrorMetrics(service.coverage)
        ? service.summary.error_5xx_ratio
        : null
    case "latency_p99":
      return service.summary.latency_p99
    case "coverage":
      return coverageSortRank(service.coverage.status)
    case "last_telemetry_at":
      return service.last_telemetry_at
  }
}

function compareServices(a: ServiceSummaryEntry, b: ServiceSummaryEntry, sort: SortState): number {
  const av = sortValue(a, sort.key)
  const bv = sortValue(b, sort.key)
  if (av == null && bv == null) return a.name.localeCompare(b.name)
  if (av == null) return 1
  if (bv == null) return -1
  const cmp =
    typeof av === "number" && typeof bv === "number"
      ? av - bv
      : String(av).localeCompare(String(bv))
  if (cmp === 0) return a.name.localeCompare(b.name)
  return sort.direction === "asc" ? cmp : -cmp
}

function coverageBadgeClass(tone: CoverageTone): string {
  switch (tone) {
    case "ok":
      return "border-emerald-500/30 bg-emerald-500/10 text-emerald-700 dark:text-emerald-400"
    case "warning":
      return "border-amber-500/30 bg-amber-500/10 text-amber-700 dark:text-amber-400"
    default:
      return "text-muted-foreground"
  }
}

function requestRateCell(service: ServiceSummaryEntry): { value: string; detail: string } {
  if (service.summary.request_rate == null) {
    return {
      value: "—",
      detail: service.coverage.server_metric ? "No requests in range" : "No server metric",
    }
  }
  return {
    value: formatRate(service.summary.request_rate),
    detail: `${formatCount(service.summary.requests)} requests`,
  }
}

function errorRatioCell(service: ServiceSummaryEntry): { value: string; detail: string } {
  if (!canDisplayErrorMetrics(service.coverage)) {
    return {
      value: "—",
      detail: service.coverage.server_metric
        ? "Status codes incomplete"
        : "No server metric",
    }
  }
  if (service.summary.error_5xx_ratio == null || service.summary.error_5xx_count == null) {
    return {
      value: "—",
      detail: service.summary.requests === 0 ? "No requests in range" : "No 5xx data",
    }
  }
  return {
    value: formatRatio(service.summary.error_5xx_ratio),
    detail: `${formatCount(service.summary.error_5xx_count)} 5xx`,
  }
}

function SortableHeader({
  label,
  sortKey,
  sort,
  onSort,
  align = "left",
}: {
  label: string
  sortKey: SortKey
  sort: SortState
  onSort: (key: SortKey) => void
  align?: "left" | "right"
}) {
  const active = sort.key === sortKey
  const Icon = active
    ? sort.direction === "asc"
      ? ArrowUp
      : ArrowDown
    : ArrowUpDown
  return (
    <TableHead
      aria-sort={active ? (sort.direction === "asc" ? "ascending" : "descending") : "none"}
      className={align === "right" ? "text-right" : undefined}
    >
      <button
        type="button"
        onClick={() => onSort(sortKey)}
        title={`Sort by ${label}`}
        className="inline-flex items-center gap-1 hover:text-foreground"
      >
        {label}
        <Icon className="size-3.5 opacity-50" aria-hidden="true" />
      </button>
    </TableHead>
  )
}

export function ServicesOverviewTable({
  services,
  from,
  to,
  live,
}: {
  services: ServiceSummaryEntry[]
  from: string
  to: string
  live?: boolean
}) {
  const [search, setSearch] = useState("")
  const [sort, setSort] = useState<SortState>(DEFAULT_SORT)
  const now = useNow(30_000)

  const filtered = useMemo(() => {
    const query = search.trim().toLowerCase()
    const matching = query
      ? services.filter((service) => service.name.toLowerCase().includes(query))
      : services
    return [...matching].sort((a, b) => compareServices(a, b, sort))
  }, [services, search, sort])

  const handleSort = (key: SortKey) => {
    setSort((current) =>
      current.key === key
        ? { key, direction: current.direction === "asc" ? "desc" : "asc" }
        : { key, direction: "asc" },
    )
  }

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-3">
        <div className="relative w-full max-w-xs">
          <Search
            className="pointer-events-none absolute left-2.5 top-1/2 size-4 -translate-y-1/2 text-muted-foreground"
            aria-hidden="true"
          />
          <Input
            value={search}
            onChange={(event) => setSearch(event.target.value)}
            placeholder="Search services..."
            aria-label="Search services"
            className="pl-8"
          />
        </div>
        <span className="text-xs text-muted-foreground">
          {filtered.length} of {services.length} services
        </span>
      </div>

      <div className="rounded-md border">
        <Table>
          <TableHeader>
            <TableRow>
              <SortableHeader label="Service" sortKey="name" sort={sort} onSort={handleSort} />
              <SortableHeader
                label="Request rate"
                sortKey="request_rate"
                sort={sort}
                onSort={handleSort}
                align="right"
              />
              <SortableHeader
                label="5xx ratio"
                sortKey="error_5xx_ratio"
                sort={sort}
                onSort={handleSort}
                align="right"
              />
              <SortableHeader
                label="p99"
                sortKey="latency_p99"
                sort={sort}
                onSort={handleSort}
                align="right"
              />
              <SortableHeader
                label="Coverage"
                sortKey="coverage"
                sort={sort}
                onSort={handleSort}
              />
              <SortableHeader
                label="Last seen"
                sortKey="last_telemetry_at"
                sort={sort}
                onSort={handleSort}
                align="right"
              />
            </TableRow>
          </TableHeader>
          <TableBody>
            {filtered.length === 0 ? (
              <TableRow>
                <TableCell
                  colSpan={6}
                  className="py-8 text-center text-muted-foreground"
                >
                  No services match your search.
                </TableCell>
              </TableRow>
            ) : (
              filtered.map((service) => {
                const href = buildServiceHref(service.name, from, to, live)
                const coverage = describeServiceCoverage(service.coverage)
                const requests = requestRateCell(service)
                const errors = errorRatioCell(service)
                const latencyTitle =
                  service.summary.latency_p99 == null
                    ? "No latency data"
                    : `p50 ${formatLatency(service.summary.latency_p50, service.summary.latency_unit)} · p90 ${formatLatency(service.summary.latency_p90, service.summary.latency_unit)} · p99 ${formatLatency(service.summary.latency_p99, service.summary.latency_unit)}`

                return (
                  <TableRow
                    key={service.name}
                    className="cursor-pointer"
                    onClick={() => router.visit(href)}
                  >
                    <TableCell>
                      <Link
                        href={href}
                        onClick={(event) => event.stopPropagation()}
                        className="font-mono text-sm font-medium hover:underline"
                      >
                        {service.name}
                      </Link>
                    </TableCell>
                    <TableCell className="text-right">
                      <div className="tabular-nums">{requests.value}</div>
                      <div className="text-xs text-muted-foreground">
                        {requests.detail}
                      </div>
                    </TableCell>
                    <TableCell className="text-right">
                      <div className="tabular-nums">{errors.value}</div>
                      <div className="text-xs text-muted-foreground">
                        {errors.detail}
                      </div>
                    </TableCell>
                    <TableCell className="text-right" title={latencyTitle}>
                      <div className="tabular-nums">
                        {formatLatency(
                          service.summary.latency_p99,
                          service.summary.latency_unit,
                        )}
                      </div>
                    </TableCell>
                    <TableCell>
                      <div className="flex flex-col items-start gap-1">
                        <Badge
                          variant="outline"
                          className={cn(coverageBadgeClass(coverage.tone))}
                        >
                          {coverage.label}
                        </Badge>
                        {coverage.detail && (
                          <span className="text-xs text-muted-foreground">
                            {coverage.detail}
                          </span>
                        )}
                      </div>
                    </TableCell>
                    <TableCell className="text-right">
                      {service.last_telemetry_at == null ? (
                        <span className="text-muted-foreground">—</span>
                      ) : (
                        <span
                          className="text-sm text-muted-foreground"
                          title={formatDateTime(service.last_telemetry_at)}
                        >
                          {formatRelativeTime(service.last_telemetry_at, now)}
                        </span>
                      )}
                    </TableCell>
                  </TableRow>
                )
              })
            )}
          </TableBody>
        </Table>
      </div>
    </div>
  )
}
