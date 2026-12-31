import { useQuery } from "@tanstack/react-query"

import { flattenApiError } from "@/lib/api-error"
import { resolveTimeRange, LIVE_REFRESH_INTERVAL } from "@/hooks/use-time-range"
import type { ServicesSummaryResponse } from "@/types"

async function fetchServicesSummary(
  start: number,
  end: number,
): Promise<ServicesSummaryResponse> {
  const params = new URLSearchParams({
    start: String(start),
    end: String(end),
  })
  const response = await fetch(`/api/services/summary?${params.toString()}`)
  if (!response.ok) {
    const errorData = (await response.json().catch(() => null)) as {
      error?: unknown
    } | null
    throw new Error(
      flattenApiError(errorData?.error, "Failed to fetch services summary"),
    )
  }
  return response.json() as Promise<ServicesSummaryResponse>
}

export function useServicesSummary({
  from,
  to,
  live = false,
}: {
  from: string
  to: string
  live?: boolean
}) {
  const query = useQuery({
    queryKey: ["services-summary", from, to],
    queryFn: () => {
      const resolved = resolveTimeRange({ from, to })
      return fetchServicesSummary(
        Math.floor(resolved.from.getTime()),
        Math.floor(resolved.to.getTime()),
      )
    },
    refetchInterval: live ? LIVE_REFRESH_INTERVAL : false,
  })

  return {
    data: query.data,
    isLoading: query.isLoading,
    error: query.error,
  }
}
