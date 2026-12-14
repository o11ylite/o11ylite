import { Plus } from "lucide-react"

import { Button } from "@/components/ui/button"
import { useMetricsListQuery } from "@/hooks/use-metrics-list-query"
import { getNextMetricId } from "@/lib/metric-query-helpers"
import type { MetricDefinition, MetricType } from "@/types"
import { MetricRow } from "./metric-row"

// ============================================================================
// Component
// ============================================================================

export function MetricsSection({
  metrics,
  hiddenIds,
  onMetricsChange,
  onHiddenChange,
}: {
  metrics: MetricDefinition[]
  hiddenIds: string[]
  onMetricsChange: (metrics: MetricDefinition[]) => void
  onHiddenChange: (hiddenIds: string[]) => void
}) {
  const { metrics: metricsList } = useMetricsListQuery()

  // Build a lookup map for metric types
  const metricTypeMap = new Map<string, MetricType>(
    metricsList.map((m) => [m.name, m.metric_type])
  )

  const hiddenSet = new Set(hiddenIds)

  const toggleHidden = (id: string) => {
    onHiddenChange(
      hiddenSet.has(id) ? hiddenIds.filter((x) => x !== id) : [...hiddenIds, id],
    )
  }

  const addMetric = () => {
    const newMetric: MetricDefinition = {
      id: getNextMetricId(metrics),
      name: "",
      agg: "avg", // default, will be updated when metric is selected
    }
    onMetricsChange([...metrics, newMetric])
  }

  const updateMetric = (index: number, updated: MetricDefinition) => {
    const newMetrics = [...metrics]
    newMetrics[index] = updated
    onMetricsChange(newMetrics)
  }

  const removeMetric = (index: number) => {
    const removedId = metrics[index]?.id
    onMetricsChange(metrics.filter((_, i) => i !== index))
    // Also drop the hidden flag for the removed id, if any.
    if (removedId && hiddenSet.has(removedId)) {
      onHiddenChange(hiddenIds.filter((x) => x !== removedId))
    }
  }

  const canAddMore = metrics.length < 26

  return (
    <div className="bg-muted/50 rounded-lg p-2 space-y-2">
      <div className="flex items-center justify-between">
        <span className="text-[10px] uppercase tracking-wider text-muted-foreground px-1">
          Metrics
        </span>
      </div>

      {metrics.length === 0 ? (
        <div className="text-center py-4">
          <p className="text-sm text-muted-foreground mb-2">
            Add a metric to start building your query
          </p>
          <Button variant="outline" size="sm" onClick={addMetric}>
            <Plus className="mr-1" />
            Add Metric
          </Button>
        </div>
      ) : (
        <>
          <div className="space-y-2">
            {metrics.map((metric, index) => (
              <MetricRow
                key={metric.id}
                metric={metric}
                metricType={metricTypeMap.get(metric.name) ?? null}
                hidden={hiddenSet.has(metric.id)}
                onUpdate={(updated) => updateMetric(index, updated)}
                onToggleHidden={() => toggleHidden(metric.id)}
                onRemove={() => removeMetric(index)}
              />
            ))}
          </div>

          {canAddMore && (
            <Button
              variant="ghost"
              size="sm"
              onClick={addMetric}
              className="text-muted-foreground hover:text-foreground"
            >
              <Plus className="mr-1" />
              Add Metric
            </Button>
          )}
        </>
      )}
    </div>
  )
}
