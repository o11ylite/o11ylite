import { useQuery } from "@tanstack/react-query"

import { flattenApiError } from "@/lib/api-error"
import {
  getLiveRefreshInterval,
  resolveTimeRange,
} from "@/hooks/use-time-range"
import type { ServicesSummaryResponse } from "@/types"

async function fetchServicesSummary(
  start: number,
  end: number,
): Promise<ServicesSummaryResponse> {
  const params = new URLSearchParams({
    start: String(start),
    end: String(end),
  })
  const response = await fetch(`/api/services/summary?${params.toString()}`, {
    cache: "no-store",
  })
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
  liveInterval,
}: {
  from: string
  to: string
  live?: boolean
  liveInterval?: number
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
    refetchInterval: live
      ? (liveInterval ?? getLiveRefreshInterval(from, to))
      : false,
  })

  return {
    data: query.data,
    isLoading: query.isLoading,
    error: query.error,
  }
}
