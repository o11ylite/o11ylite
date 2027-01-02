import { useQuery } from "@tanstack/react-query"

import { flattenApiError } from "@/lib/api-error"
import {
  getLiveRefreshInterval,
  resolveTimeRange,
} from "@/hooks/use-time-range"
import type { ServiceOverview } from "@/types"

async function fetchServiceOverview(
  service: string,
  start: number,
  end: number,
): Promise<ServiceOverview> {
  const params = new URLSearchParams({
    start: String(start),
    end: String(end),
  })
  const response = await fetch(
    `/api/services/${encodeURIComponent(service)}/overview?${params.toString()}`,
  )
  if (!response.ok) {
    const errorData = (await response.json().catch(() => null)) as {
      error?: unknown
    } | null
    if (response.status === 404) {
      throw new Error("Service not found")
    }
    throw new Error(
      flattenApiError(errorData?.error, "Failed to fetch service overview"),
    )
  }
  return response.json() as Promise<ServiceOverview>
}

export function useServiceOverview({
  service,
  from,
  to,
  live = false,
  liveInterval,
}: {
  service: string
  from: string
  to: string
  live?: boolean
  liveInterval?: number
}) {
  const query = useQuery({
    queryKey: ["service-overview", service, from, to],
    queryFn: () => {
      const resolved = resolveTimeRange({ from, to })
      return fetchServiceOverview(
        service,
        Math.floor(resolved.from.getTime()),
        Math.floor(resolved.to.getTime()),
      )
    },
    refetchInterval: live
      ? (liveInterval ?? getLiveRefreshInterval(from, to))
      : false,
  })

  return {
    overview: query.data,
    isLoading: query.isLoading,
    error: query.error,
  }
}
