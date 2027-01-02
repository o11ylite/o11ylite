import { act } from "@testing-library/react"
import type { QueryClient } from "@tanstack/react-query"
import { vi } from "vitest"

export function advanceTimers(ms: number) {
  act(() => {
    vi.advanceTimersByTime(ms)
  })
}

// Only Date and intervals are faked in polling tests, so MSW responses and
// React Query notifications still flush through real timers.
export async function flushPromises() {
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 0))
  })
}

export async function flushUntil(predicate: () => boolean) {
  for (let i = 0; i < 50; i++) {
    if (predicate()) return
    await flushPromises()
  }
  throw new Error("Condition not met after flushing promises")
}

export async function settleQuery(queryClient: QueryClient) {
  await flushUntil(() => queryClient.isFetching() === 0)
  await flushPromises()
}
