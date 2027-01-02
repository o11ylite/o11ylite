import { useMemo, useState, type ReactNode } from "react"
import { Link, router } from "@inertiajs/react"
import {
  Activity,
  AlertTriangle,
  ArrowDown,
  ArrowUp,
  ArrowUpDown,
  CheckCircle2,
  CircleDashed,
  Globe,
  MessageSquare,
  Network,
  RotateCcw,
  Search,
} from "lucide-react"

import { Badge } from "@/components/ui/badge"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover"
import { ServiceTypeBadge } from "@/components/services/service-type-icon"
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
  activityCoverageTooltip,
  buildServiceActivityRows,
  buildServiceHref,
  DEFAULT_SERVICE_ACTIVITY_SORT,
  describeActivityCoverage,
  describeServiceCoverage,
  formatLatency,
  latencyUnit,
  serviceCoverageTooltip,
  sortServiceActivityRows,
  summarizeActivityRate,
  summarizeError,
  type ServiceActivityColumnSortKey,
  type ServiceActivityRow,
  type ServiceActivitySort,
  type ServiceCoverageDisplay,
} from "@/lib/service-overview"
import { cn } from "@/lib/utils"
import type {
  ServiceActivity,
  ServiceActivityKind,
  ServiceSummaryEntry,
} from "@/types"

const ACTIVITY_CHIP: Record<
  ServiceActivityKind,
  { icon: ReactNode; className: string }
> = {
  http_server: {
    icon: <Globe className="size-3" aria-hidden="true" />,
    className:
      "border-sky-500/30 bg-sky-500/10 text-sky-700 dark:text-sky-400",
  },
  rpc_server: {
    icon: <Network className="size-3" aria-hidden="true" />,
    className:
      "border-violet-500/30 bg-violet-500/10 text-violet-700 dark:text-violet-400",
  },
  messaging_consumer: {
    icon: <MessageSquare className="size-3" aria-hidden="true" />,
    className:
      "border-amber-500/30 bg-amber-500/10 text-amber-700 dark:text-amber-400",
  },
  generic: {
    icon: <Activity className="size-3" aria-hidden="true" />,
    className:
      "border-slate-500/30 bg-slate-500/10 text-slate-700 dark:text-slate-300",
  },
}

function ActivityChip({ activity }: { activity: ServiceActivity }) {
  const chip = ACTIVITY_CHIP[activity.kind] ?? ACTIVITY_CHIP.generic
  return (
    <Badge
      variant="outline"
      data-activity-kind={activity.kind}
      title={`${activity.label} activity · ${activity.rate_label} (${activity.unit})`}
      className={cn("gap-1", chip.className)}
    >
      {chip.icon}
      <span>{activity.label}</span>
    </Badge>
  )
}

function CoverageStatusTrigger({
  tooltip,
  className,
  children,
}: {
  tooltip: string
  className?: string
  children: ReactNode
}) {
  return (
    <Popover>
      <PopoverTrigger
        render={
          <button
            type="button"
            className={cn(
              "inline-flex cursor-pointer items-center rounded-md align-middle outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1 focus-visible:ring-offset-background",
              className,
            )}
            aria-label={`Coverage details: ${tooltip}`}
            title={tooltip}
            onClick={(event) => event.stopPropagation()}
          />
        }
      >
        {children}
      </PopoverTrigger>
      <PopoverContent
        align="start"
        className="w-80 text-xs"
        onClick={(event) => event.stopPropagation()}
      >
        <p className="text-sm font-medium">Telemetry coverage</p>
        <p className="text-muted-foreground">{tooltip}</p>
      </PopoverContent>
    </Popover>
  )
}

function CoverageStatusCell({
  display,
  tooltip,
}: {
  display: ServiceCoverageDisplay
  tooltip: string
}) {
  if (display.tone === "ok") {
    return (
      <CoverageStatusTrigger
        tooltip={tooltip}
        className="size-6 justify-center text-emerald-600 dark:text-emerald-400"
      >
        <CheckCircle2 className="size-4" aria-hidden="true" />
      </CoverageStatusTrigger>
    )
  }

  if (display.tone === "warning") {
    return (
      <CoverageStatusTrigger
        tooltip={tooltip}
        className="size-6 justify-center text-amber-600 dark:text-amber-400"
      >
        <AlertTriangle className="size-4" aria-hidden="true" />
      </CoverageStatusTrigger>
    )
  }

  return (
    <CoverageStatusTrigger
      tooltip={tooltip}
      className="size-6 justify-center text-muted-foreground"
    >
      <CircleDashed className="size-4" aria-hidden="true" />
    </CoverageStatusTrigger>
  )
}

function SortableHeader({
  label,
  sortKey,
  sort,
  onSort,
  align = "left",
  className,
  defaultSort = false,
  defaultHint,
  defaultTitle,
}: {
  label: string
  sortKey: ServiceActivityColumnSortKey
  sort: ServiceActivitySort
  onSort: (key: ServiceActivityColumnSortKey) => void
  align?: "left" | "right"
  className?: string
  defaultSort?: boolean
  defaultHint?: string
  defaultTitle?: string
}) {
  const activeDefault = defaultSort && sort.key === "default"
  const active = sort.key === sortKey || activeDefault
  const direction = activeDefault ? "desc" : sort.direction
  const Icon = active
    ? direction === "asc"
      ? ArrowUp
      : ArrowDown
    : ArrowUpDown
  const justify = align === "right" ? "items-end" : "items-start"
  return (
    <TableHead
      aria-sort={
        active ? (direction === "asc" ? "ascending" : "descending") : "none"
      }
      className={cn(align === "right" ? "text-right" : undefined, className)}
    >
      <div className={`inline-flex flex-col gap-0.5 ${justify}`}>
        <div className="inline-flex items-center gap-1">
          <button
            type="button"
            onClick={() => onSort(sortKey)}
            title={activeDefault && defaultTitle ? defaultTitle : `Sort by ${label}`}
            className="inline-flex items-center gap-1 hover:text-foreground"
          >
            {label}
            <Icon className="size-3.5 opacity-50" aria-hidden="true" />
          </button>
          {activeDefault && (
            <span className="rounded-full border px-1.5 text-[10px] font-medium uppercase tracking-wide text-muted-foreground">
              Default
            </span>
          )}
        </div>
        {activeDefault && defaultHint && (
          <span className="text-[10px] font-normal leading-tight text-muted-foreground">
            {defaultHint}
          </span>
        )}
      </div>
    </TableHead>
  )
}

export function ServicesOverviewTable({
  services,
  from,
  to,
  liveParam,
}: {
  services: ServiceSummaryEntry[]
  from: string
  to: string
  liveParam?: boolean
}) {
  const [search, setSearch] = useState("")
  const [sort, setSort] = useState<ServiceActivitySort>(
    DEFAULT_SERVICE_ACTIVITY_SORT,
  )
  const now = useNow(30_000)

  const rows = useMemo<ServiceActivityRow[]>(
    () => buildServiceActivityRows(services),
    [services],
  )

  const filtered = useMemo(() => {
    const query = search.trim().toLowerCase()
    const matching = query
      ? rows.filter((row) => row.service.name.toLowerCase().includes(query))
      : rows
    return sortServiceActivityRows(matching, sort)
  }, [rows, search, sort])

  const handleSort = (key: ServiceActivityColumnSortKey) => {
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
          {filtered.length} of {rows.length} activity rows
        </span>
        {sort.key !== "default" && (
          <Button
            type="button"
            variant="ghost"
            size="xs"
            onClick={() => setSort(DEFAULT_SERVICE_ACTIVITY_SORT)}
            title="Sort by activity volume (highest first), then last seen (most recent first)"
          >
            <RotateCcw aria-hidden="true" />
            Default order
          </Button>
        )}
      </div>

      <div className="rounded-md border">
        <Table>
          <TableHeader>
            <TableRow>
              <SortableHeader
                label="Service"
                sortKey="name"
                sort={sort}
                onSort={handleSort}
                className="max-w-72 min-w-48"
              />
              <SortableHeader
                label="Rate"
                sortKey="rate"
                sort={sort}
                onSort={handleSort}
                align="right"
                defaultSort
                defaultHint="volume, then recent"
                defaultTitle="Default order: highest activity volume first, then most recently seen. Click to sort by Rate."
              />
              <SortableHeader
                label="Error rate"
                sortKey="error_rate"
                sort={sort}
                onSort={handleSort}
                align="right"
              />
              <SortableHeader
                label="Latency p99"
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
              filtered.map((row) => {
                const { service, activity } = row
                const href = buildServiceHref(
                  service.name,
                  from,
                  to,
                  liveParam,
                  activity?.kind,
                )
                const coverageDisplay = activity
                  ? describeActivityCoverage(activity, service.coverage)
                  : describeServiceCoverage(service.coverage)
                const coverageTooltip = activity
                  ? activityCoverageTooltip(activity, service.coverage)
                  : serviceCoverageTooltip(service.coverage)
                const rateDisplay = activity
                  ? summarizeActivityRate(activity)
                  : null
                const errorDisplay = activity ? summarizeError(activity) : null
                const unit = activity
                  ? latencyUnit(activity.summary, activity.provenance)
                  : "s"
                const latencyTitle = activity
                  ? activity.summary.latency_p99 == null
                    ? "No latency data"
                    : `${activity.latency_label} p50 ${formatLatency(activity.summary.latency_p50, unit)} · ${activity.latency_label} p90 ${formatLatency(activity.summary.latency_p90, unit)} · ${activity.latency_label} p99 ${formatLatency(activity.summary.latency_p99, unit)}`
                  : "No activity source"

                return (
                  <TableRow
                    key={row.key}
                    className="cursor-pointer"
                    onClick={() => router.visit(href)}
                  >
                    <TableCell className="max-w-72 min-w-48 whitespace-normal">
                      <div className="flex flex-col items-start gap-1">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <Link
                            href={href}
                            onClick={(event) => event.stopPropagation()}
                            className="wrap-anywhere font-mono text-sm font-medium hover:underline"
                          >
                            {service.name}
                          </Link>
                          {activity ? (
                            <ActivityChip activity={activity} />
                          ) : (
                            <span className="text-xs text-muted-foreground">
                              No activity
                            </span>
                          )}
                        </div>
                        <ServiceTypeBadge
                          type={service.type}
                          typeSource={service.type_source}
                          typeConfidence={service.type_confidence}
                        />
                      </div>
                    </TableCell>
                    <TableCell className="text-right">
                      {rateDisplay ? (
                        <>
                          <div className="tabular-nums">{rateDisplay.value}</div>
                          <div className="text-xs text-muted-foreground">
                            {rateDisplay.detail}
                          </div>
                        </>
                      ) : (
                        <span className="text-muted-foreground">—</span>
                      )}
                    </TableCell>
                    <TableCell
                      className="text-right"
                      title={errorDisplay?.secondary}
                    >
                      {errorDisplay ? (
                        <>
                          <div className="tabular-nums">{errorDisplay.value}</div>
                          <div className="text-xs text-muted-foreground">
                            {errorDisplay.detail}
                          </div>
                        </>
                      ) : (
                        <span className="text-muted-foreground">—</span>
                      )}
                    </TableCell>
                    <TableCell className="text-right" title={latencyTitle}>
                      <div className="tabular-nums">
                        {activity
                          ? formatLatency(activity.summary.latency_p99, unit)
                          : "—"}
                      </div>
                    </TableCell>
                    <TableCell>
                      <CoverageStatusCell
                        display={coverageDisplay}
                        tooltip={coverageTooltip}
                      />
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
