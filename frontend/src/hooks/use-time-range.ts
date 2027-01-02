import { usePage, router } from "@inertiajs/react"
import { useMemo, useCallback } from "react"

// ============================================================================
// Types
// ============================================================================

/**
 * Time range represented as DSL strings.
 * - Relative: "now", "now-5m", "now-1h", "now-7d"
 * - Absolute: ISO timestamp "2024-01-01T00:00:00Z"
 */
export interface TimeRange {
  from: string
  to: string
}

export interface ResolvedTimeRange {
  from: Date
  to: Date
}

// ============================================================================
// Constants
// ============================================================================

export const DEFAULT_TIME_RANGE: TimeRange = { from: "now-15m", to: "now" }

export const LIVE_MIN_REFRESH_INTERVAL = 3_000
export const LIVE_MAX_REFRESH_INTERVAL = 15_000

const FIVE_MINUTES_MS = 5 * 60_000
const FIFTEEN_MINUTES_MS = 15 * 60_000
const ONE_HOUR_MS = 60 * 60_000

// ============================================================================
// Time string parsing & resolution
// ============================================================================

const RELATIVE_TIME_PATTERN = /^now(-(\d+)([mhd]))?$/

const UNIT_TO_MS: Record<string, number> = {
  m: 60_000,
  h: 3_600_000,
  d: 86_400_000,
}

/**
 * Checks if a time string is a relative time expression (now, now-5m, etc.)
 */
export function isRelativeTime(value: string): boolean {
  return RELATIVE_TIME_PATTERN.test(value)
}

/**
 * Resolves a time string to a Date.
 * - "now" -> current time
 * - "now-5m" -> 5 minutes ago
 * - "now-1h" -> 1 hour ago
 * - "now-7d" -> 7 days ago
 * - ISO string -> parsed as Date
 */
export function resolveTimeString(value: string, now: Date = new Date()): Date {
  if (value === "now") {
    return now
  }

  const match = value.match(RELATIVE_TIME_PATTERN)
  if (match) {
    const amount = match[2] ? parseInt(match[2], 10) : 0
    const unit = match[3]
    const ms = UNIT_TO_MS[unit] ?? 0
    return new Date(now.getTime() - amount * ms)
  }

  // Assume ISO timestamp
  const date = new Date(value)
  if (isNaN(date.getTime())) {
    throw new Error(`Invalid time string: ${value}`)
  }
  return date
}

/**
 * Resolves a TimeRange to actual Date objects.
 * Uses a single "now" reference for consistency between from and to.
 */
export function resolveTimeRange(range: TimeRange): ResolvedTimeRange {
  const now = new Date()
  return {
    from: resolveTimeString(range.from, now),
    to: resolveTimeString(range.to, now),
  }
}

// ============================================================================
// Live refresh
// ============================================================================

/**
 * Whether live refresh can be active for a given "to" value. Live mode only
 * makes sense while the upper bound follows the current time.
 */
export function isLiveAvailable(to: string): boolean {
  return to === "now"
}

/**
 * Refresh interval for live mode based on the selected range length.
 * Shorter ranges refresh more often, bounded between 3s and 15s:
 * - <= 5m: 3s
 * - <= 15m: 5s
 * - <= 1h: 10s
 * - > 1h: 15s
 */
export function getLiveRefreshInterval(from: string, to: string): number {
  const { from: fromDate, to: toDate } = resolveTimeRange({ from, to })
  const durationMs = toDate.getTime() - fromDate.getTime()

  if (durationMs <= FIVE_MINUTES_MS) return LIVE_MIN_REFRESH_INTERVAL
  if (durationMs <= FIFTEEN_MINUTES_MS) return 5_000
  if (durationMs <= ONE_HOUR_MS) return 10_000
  return LIVE_MAX_REFRESH_INTERVAL
}

// ============================================================================
// URL helpers
// ============================================================================

interface ParsedTimeRange extends TimeRange {
  /** True unless the URL explicitly opts out with live=false. */
  livePreference: boolean
  /** Explicit live URL value, preserved when building links. */
  liveParam?: boolean
}

/**
 * Parses time range from a URL string.
 */
function parseTimeRangeFromUrl(
  url: string,
  defaultRange: TimeRange,
): ParsedTimeRange {
  let urlObj: URL
  try {
    urlObj = new URL(url, window.location.origin)
  } catch {
    return {
      ...defaultRange,
      livePreference: true,
      liveParam: undefined,
    }
  }

  const liveValue = urlObj.searchParams.get("live")
  const liveParam =
    liveValue === "false" ? false : liveValue === "true" ? true : undefined
  const livePreference = liveParam !== false
  const from = urlObj.searchParams.get("from")
  const to = urlObj.searchParams.get("to")

  if (!from || !to) {
    return { ...defaultRange, livePreference, liveParam }
  }

  try {
    resolveTimeString(from)
    resolveTimeString(to)
  } catch {
    return { ...defaultRange, livePreference, liveParam }
  }

  return { from, to, livePreference, liveParam }
}

/**
 * Navigates to a new URL without triggering a full page reload.
 */
function navigateWithParams(params: URLSearchParams): void {
  const newUrl = `${window.location.pathname}?${params.toString()}`

  // router.visit(replace: true) behave differently to this, not sure if it's a bug
  // we are not too sure if it should be replace or push, maybe it's case by case. let's see
  router.push({
    url: newUrl,
    preserveState: true,
    preserveScroll: true,
  })
}

/**
 * Updates only the time range URL params, preserving live and all other params.
 */
function updateUrlRange(range: TimeRange): void {
  const params = new URLSearchParams(window.location.search)
  params.set("from", range.from)
  params.set("to", range.to)
  navigateWithParams(params)
}

/**
 * Updates only the live URL param, preserving from/to and all other params.
 */
function updateUrlLive(enabled: boolean): void {
  const params = new URLSearchParams(window.location.search)
  params.set("live", enabled ? "true" : "false")
  navigateWithParams(params)
}

// ============================================================================
// Hook
// ============================================================================

interface UseTimeRangeOptions {
  defaultRange?: TimeRange
}

/**
 * Hook for managing time range state via URL query parameters.
 *
 * The URL is the source of truth - no React state needed.
 * Uses Inertia's usePage() to reactively read the current URL.
 *
 * @example
 * ```tsx
 * const { from, to, live, liveInterval, setRange, setLive, resolve } = useTimeRange()
 *
 * // Set a preset
 * setRange({ from: "now-1h", to: "now" })
 *
 * // Toggle live refresh (does not change from/to)
 * setLive(false)
 *
 * // When making API calls, resolve to get current timestamps
 * const { from: fromDate, to: toDate } = resolve()
 * ```
 */
export function useTimeRange(options: UseTimeRangeOptions = {}) {
  const { defaultRange = DEFAULT_TIME_RANGE } = options

  // usePage() re-renders when URL changes via Inertia navigation
  const { url } = usePage()

  const timeRange = useMemo(
    () => parseTimeRangeFromUrl(url, defaultRange),
    [url, defaultRange]
  )

  const setRange = useCallback((range: TimeRange) => {
    updateUrlRange(range)
  }, [])

  const setLive = useCallback((enabled: boolean) => {
    updateUrlLive(enabled)
  }, [])

  const resolve = useCallback((): ResolvedTimeRange => {
    return resolveTimeRange(timeRange)
  }, [timeRange])

  const liveAvailable = isLiveAvailable(timeRange.to)
  const live = liveAvailable && timeRange.livePreference
  const liveInterval = getLiveRefreshInterval(timeRange.from, timeRange.to)

  return {
    from: timeRange.from,
    to: timeRange.to,
    /** Effective live state: preference enabled and To is "now". */
    live,
    /** Whether the selected range can use live refresh (To is "now"). */
    liveAvailable,
    /** Explicit live URL value for preserving opt-in/opt-out in links. */
    liveParam: timeRange.liveParam,
    /** Refresh interval in ms derived from the selected range length. */
    liveInterval,
    setRange,
    setLive,
    resolve,
  }
}
