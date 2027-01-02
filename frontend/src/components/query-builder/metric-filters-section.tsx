import { Plus, X } from "lucide-react"

import { Button } from "@/components/ui/button"
import { useMetricDetailQuery } from "@/hooks/use-metric-detail-query"
import { describeFilter, isSimpleFilter } from "@/lib/query-helpers"
import { type QueryFilter, type SimpleFilter, type MetricDefinition } from "@/types"
import { FilterChip } from "./filter-chip"

export function MetricFiltersSection({
  filters,
  onFiltersChange,
  metrics,
}: {
  filters: QueryFilter[]
  onFiltersChange: (filters: QueryFilter[]) => void
  metrics: MetricDefinition[]
}) {
  const firstMetricName = metrics.find((m) => m.name)?.name

  const { fields, isLoading } = useMetricDetailQuery(firstMetricName)

  const addFilter = () => {
    onFiltersChange([...filters, { field: "", op: "=", value: "" }])
  }

  const updateFilter = (index: number, filter: SimpleFilter) => {
    const newFilters = [...filters]
    newFilters[index] = filter
    onFiltersChange(newFilters)
  }

  const removeFilter = (index: number) => {
    onFiltersChange(filters.filter((_: unknown, i: number) => i !== index))
  }

  const renderContent = () => {
    if (!firstMetricName) {
      return (
        <span className="text-xs text-muted-foreground italic">
          Select a metric to see available attributes
        </span>
      )
    }

    if (isLoading) {
      return (
        <span className="text-xs text-muted-foreground italic">
          Loading...
        </span>
      )
    }

    return (
      <>
        {filters.map((filter, i) => (
          <div key={i} className="flex min-w-0 max-w-full items-start">
            {i > 0 && (
              <span className="flex h-7 shrink-0 items-center text-[10px] text-muted-foreground px-1.5">
                and
              </span>
            )}
            {isSimpleFilter(filter) && filter.op !== "not-in" ? (
              <FilterChip
                filter={filter}
                fields={fields}
                onUpdate={(f: SimpleFilter) => updateFilter(i, f)}
                onRemove={() => removeFilter(i)}
              />
            ) : (
              <div
                className="flex min-w-0 max-w-full items-center gap-1 rounded-md border px-2 py-1 text-xs"
                title={describeFilter(filter)}
              >
                <span className="min-w-0 max-w-[420px] truncate font-mono text-[11px]">
                  {describeFilter(filter)}
                </span>
                <Button
                  variant="ghost"
                  size="icon-sm"
                  onClick={() => removeFilter(i)}
                  className="text-muted-foreground hover:text-foreground"
                  aria-label="Remove filter"
                >
                  <X />
                </Button>
              </div>
            )}
          </div>
        ))}
        <Button
          variant="ghost"
          size="icon-sm"
          onClick={addFilter}
          className="text-muted-foreground hover:text-foreground"
          aria-label="Add filter"
        >
          <Plus />
        </Button>
      </>
    )
  }

  return (
    <div className="bg-muted/50 rounded-lg p-2">
      <div className="flex flex-wrap items-center gap-1.5">
        <span className="text-[10px] uppercase tracking-wider text-muted-foreground px-1">
          Where
        </span>
        {renderContent()}
      </div>
    </div>
  )
}
