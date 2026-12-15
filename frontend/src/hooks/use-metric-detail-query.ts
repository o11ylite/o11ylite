import { useQuery } from "@tanstack/react-query"
import type { Field, MetricDetail } from "@/types"

async function fetchMetricDetail(metricName: string): Promise<MetricDetail> {
  const response = await fetch(`/api/metrics/${encodeURIComponent(metricName)}`)
  if (!response.ok) {
    throw new Error("Failed to fetch metric details")
  }
  return response.json() as Promise<MetricDetail>
}

export function useMetricDetailQuery(metricName: string | undefined) {
  const { data: metricDetail, isLoading, error } = useQuery({
    queryKey: ["metric-detail", metricName],
    queryFn: () => fetchMetricDetail(metricName!),
    enabled: !!metricName,
    staleTime: 5 * 60 * 1000,
  })

  const fields: Field[] = (metricDetail?.attributes ?? []).map((attr) => ({
    name: attr,
    type: "string" as const,
  }))

  return { metricDetail, fields, isLoading, error }
}
