import { X } from "lucide-react"

import { useMetricDetailQuery } from "@/hooks/use-metric-detail-query"
import type { MetricDefinition } from "@/types"
import { FieldPicker } from "./field-picker"

/**
 * GroupBy section for metrics mode.
 * Fetches attributes from the first selected metric and presents them as fields.
 */
export function MetricGroupBySection({
  metrics,
  groupBy,
  onChange,
}: {
  metrics: MetricDefinition[]
  groupBy: string[]
  onChange: (groupBy: string[]) => void
}) {
  // Find the first metric with a name selected
  const firstMetricName = metrics.find((m) => m.name)?.name

  const { fields, isLoading } = useMetricDetailQuery(firstMetricName)

  const availableFields = fields.filter((f) => !groupBy.includes(f.name))

  const addGroupBy = (fieldName: string) => {
    if (!groupBy.includes(fieldName)) {
      onChange([...groupBy, fieldName])
    }
  }

  const removeGroupBy = (fieldName: string) => {
    onChange(groupBy.filter((f) => f !== fieldName))
  }

  const renderContent = () => {
    // Show hint when no metric is selected
    if (!firstMetricName) {
      return (
        <span className="text-xs text-muted-foreground italic">
          Select a metric to see available attributes
        </span>
      )
    }

    // Show loading state
    if (isLoading) {
      return (
        <span className="text-xs text-muted-foreground italic">
          Loading...
        </span>
      )
    }

    return (
      <>
        {groupBy.map((fieldName) => (
          <div
            key={fieldName}
            className="flex items-center gap-1 bg-secondary rounded-md px-2 py-1"
          >
            <span className="text-xs">{fieldName}</span>
            <button
              onClick={() => removeGroupBy(fieldName)}
              className="text-muted-foreground hover:text-foreground"
            >
              <X size={12} />
            </button>
          </div>
        ))}
        {availableFields.length > 0 && (
          <FieldPicker
            fields={availableFields}
            value=""
            onSelect={addGroupBy}
            placeholder="+ field"
          />
        )}
      </>
    )
  }

  return (
    <div className="bg-muted/50 rounded-lg p-2">
      <div className="flex flex-wrap items-center gap-1.5">
        <span className="text-[10px] uppercase tracking-wider text-muted-foreground px-1">
          Group by
        </span>
        {renderContent()}
      </div>
    </div>
  )
}
