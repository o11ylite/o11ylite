import { act, renderHook } from "@testing-library/react"
import { beforeEach, describe, expect, it, vi } from "vitest"

const inertia = vi.hoisted(() => ({
  url: "https://localhost/services?from=now-15m&to=now",
  push: vi.fn(),
}))

vi.mock("@inertiajs/react", () => ({
  usePage: () => ({ url: inertia.url, props: {} }),
  router: {
    push: inertia.push,
  },
}))

import {
  getLiveRefreshInterval,
  isLiveAvailable,
  useTimeRange,
} from "./use-time-range"

function setUrl(pathWithQuery: string) {
  inertia.url = `https://localhost${pathWithQuery}`
  window.history.replaceState({}, "", pathWithQuery)
}

function getPushedUrl() {
  const call = inertia.push.mock.calls[0]?.[0] as { url: string } | undefined
  expect(call).toBeDefined()
  return new URL(call!.url, "https://localhost")
}

beforeEach(() => {
  inertia.push.mockReset()
  setUrl("/services?from=now-15m&to=now")
})

describe("getLiveRefreshInterval", () => {
  it.each([
    ["now-5m", "now", 3_000],
    ["now-6m", "now", 5_000],
    ["now-15m", "now", 5_000],
    ["now-16m", "now", 10_000],
    ["now-1h", "now", 10_000],
    ["now-2h", "now", 15_000],
    ["now-7d", "now", 15_000],
  ])("maps %s -> %s to %ims", (from, to, expected) => {
    expect(getLiveRefreshInterval(from, to)).toBe(expected)
  })

  it("uses the same mapping for absolute ranges", () => {
    expect(
      getLiveRefreshInterval(
        "2026-01-01T00:00:00.000Z",
        "2026-01-01T00:05:00.000Z",
      ),
    ).toBe(3_000)
    expect(
      getLiveRefreshInterval(
        "2026-01-01T00:00:00.000Z",
        "2026-01-01T01:00:00.000Z",
      ),
    ).toBe(10_000)
  })
})

describe("isLiveAvailable", () => {
  it("is available only when To is now", () => {
    expect(isLiveAvailable("now")).toBe(true)
    expect(isLiveAvailable("now-5m")).toBe(false)
    expect(isLiveAvailable("2026-01-01T00:00:00.000Z")).toBe(false)
  })
})

describe("useTimeRange live semantics", () => {
  it("defaults live on when To is now and derives the interval", () => {
    const { result } = renderHook(() => useTimeRange())

    expect(result.current.from).toBe("now-15m")
    expect(result.current.to).toBe("now")
    expect(result.current.live).toBe(true)
    expect(result.current.liveAvailable).toBe(true)
    expect(result.current.liveParam).toBeUndefined()
    expect(result.current.liveInterval).toBe(5_000)
  })

  it("honors explicit live=false and live=true URL values", () => {
    setUrl("/services?from=now-5m&to=now&live=false")
    const optedOut = renderHook(() => useTimeRange())
    expect(optedOut.result.current.live).toBe(false)
    expect(optedOut.result.current.liveAvailable).toBe(true)
    expect(optedOut.result.current.liveParam).toBe(false)
    expect(optedOut.result.current.liveInterval).toBe(3_000)

    setUrl("/services?from=now-5m&to=now&live=true")
    const optedIn = renderHook(() => useTimeRange())
    expect(optedIn.result.current.live).toBe(true)
    expect(optedIn.result.current.liveParam).toBe(true)
    expect(optedIn.result.current.liveInterval).toBe(3_000)
  })

  it("keeps default range and live opt-out when from/to are absent", () => {
    setUrl("/services?live=false")
    const { result } = renderHook(() => useTimeRange())

    expect(result.current.from).toBe("now-15m")
    expect(result.current.to).toBe("now")
    expect(result.current.live).toBe(false)
    expect(result.current.liveParam).toBe(false)
  })

  it("disables effective live for fixed To even when live=true is in the URL", () => {
    setUrl(
      "/services?from=2026-01-01T00:00:00.000Z&to=2026-01-01T01:00:00.000Z&live=true",
    )
    const { result } = renderHook(() => useTimeRange())

    expect(result.current.live).toBe(false)
    expect(result.current.liveAvailable).toBe(false)
    expect(result.current.liveParam).toBe(true)
    expect(result.current.liveInterval).toBe(10_000)
  })

  it("disables effective live when To is a past relative time", () => {
    setUrl("/services?from=now-10m&to=now-5m")
    const { result } = renderHook(() => useTimeRange())

    expect(result.current.live).toBe(false)
    expect(result.current.liveAvailable).toBe(false)
    expect(result.current.liveInterval).toBe(3_000)
  })

  it("setRange changes only from/to and preserves live and other params", () => {
    setUrl("/services?from=now-1h&to=now&live=false&activity=http_server")
    const { result } = renderHook(() => useTimeRange())

    act(() => {
      result.current.setRange({ from: "now-6h", to: "now" })
    })

    const url = getPushedUrl()
    expect(url.pathname).toBe("/services")
    expect(url.searchParams.get("from")).toBe("now-6h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.get("live")).toBe("false")
    expect(url.searchParams.get("activity")).toBe("http_server")
    expect(inertia.push.mock.calls[0][0]).toMatchObject({
      preserveState: true,
      preserveScroll: true,
    })
  })

  it("setRange does not add a live param when none was present", () => {
    setUrl("/services?from=now-15m&to=now&q=abc")
    const { result } = renderHook(() => useTimeRange())

    act(() => {
      result.current.setRange({ from: "now-1h", to: "now" })
    })

    const url = getPushedUrl()
    expect(url.searchParams.get("from")).toBe("now-1h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.has("live")).toBe(false)
    expect(url.searchParams.get("q")).toBe("abc")
  })

  it("setLive toggles only live and preserves the selected range and other params", () => {
    setUrl("/services?from=now-1h&to=now&activity=http_server")
    const { result, rerender } = renderHook(() => useTimeRange())

    act(() => {
      result.current.setLive(false)
    })

    let url = getPushedUrl()
    expect(url.pathname).toBe("/services")
    expect(url.searchParams.get("from")).toBe("now-1h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.get("live")).toBe("false")
    expect(url.searchParams.get("activity")).toBe("http_server")

    // Simulate Inertia applying the pushed URL, then toggle back on.
    setUrl(`/services${url.search}`)
    inertia.push.mockReset()
    rerender()
    expect(result.current.live).toBe(false)

    act(() => {
      result.current.setLive(true)
    })

    url = getPushedUrl()
    expect(url.searchParams.get("from")).toBe("now-1h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.get("live")).toBe("true")
    expect(url.searchParams.get("activity")).toBe("http_server")
  })

  it("keeps the on/off preference consistently across fixed and To=now ranges", () => {
    setUrl(
      "/services?from=2026-01-01T00:00:00.000Z&to=2026-01-01T01:00:00.000Z",
    )
    const { result, rerender } = renderHook(() => useTimeRange())

    expect(result.current.live).toBe(false)
    expect(result.current.liveAvailable).toBe(false)

    // Default preference is on, so returning to To=now turns live back on.
    setUrl("/services?from=now-15m&to=now")
    rerender()
    expect(result.current.live).toBe(true)

    // An explicit opt-out stays off after visiting a fixed range and back.
    setUrl("/services?from=now-15m&to=now&live=false")
    rerender()
    expect(result.current.live).toBe(false)

    setUrl(
      "/services?from=2026-01-01T00:00:00.000Z&to=2026-01-01T01:00:00.000Z&live=false",
    )
    rerender()
    expect(result.current.live).toBe(false)
    expect(result.current.liveAvailable).toBe(false)

    setUrl("/services?from=now-15m&to=now&live=false")
    rerender()
    expect(result.current.live).toBe(false)
  })
})
