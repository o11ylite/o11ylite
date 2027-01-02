import { useEffect, useReducer } from "react"
import { render, screen } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"

const inertia = vi.hoisted(() => ({
  url: "https://localhost/services?from=now-15m&to=now",
  push: vi.fn(),
  onUrlChange: null as (() => void) | null,
}))

vi.mock("@inertiajs/react", () => ({
  usePage: () => ({ url: inertia.url, props: {} }),
  router: {
    push: (opts: { url: string }) => {
      inertia.push(opts)
      const existing = new URL(inertia.url)
      const next = new URL(opts.url, existing.origin)
      inertia.url = next.toString()
      window.history.replaceState({}, "", `${next.pathname}${next.search}`)
      inertia.onUrlChange?.()
    },
  },
}))

import { TimeRangeSelector } from "./time-range-selector"

function setUrl(pathWithQuery: string) {
  inertia.url = `https://localhost${pathWithQuery}`
  window.history.replaceState({}, "", pathWithQuery)
}

function getPushedUrl(index = 0) {
  const call = inertia.push.mock.calls[index]?.[0] as
    | { url: string }
    | undefined
  expect(call).toBeDefined()
  return new URL(call!.url, "https://localhost")
}

function SelectorWithUrlSync({
  showLiveToggle = true,
}: {
  showLiveToggle?: boolean
}) {
  const [, forceUpdate] = useReducer((x: number) => x + 1, 0)

  useEffect(() => {
    inertia.onUrlChange = forceUpdate
    return () => {
      inertia.onUrlChange = null
    }
  }, [])

  return <TimeRangeSelector showLiveToggle={showLiveToggle} />
}

function renderSelector(showLiveToggle = true) {
  return render(<SelectorWithUrlSync showLiveToggle={showLiveToggle} />)
}

beforeEach(() => {
  inertia.push.mockReset()
  inertia.onUrlChange = null
  setUrl("/services?from=now-15m&to=now")
})

afterEach(() => {
  window.history.replaceState({}, "", "/")
})

describe("TimeRangeSelector live mode", () => {
  it("shows live as a selector state with a switch inside the popover and no Live 5 mins preset", async () => {
    const user = userEvent.setup()
    renderSelector()

    const trigger = screen.getByRole("button", { name: "Last 15 minutes" })
    expect(trigger).toHaveAttribute("title", "Live refresh every 5s")
    expect(
      screen.queryByRole("button", { name: /Live refresh/ }),
    ).not.toBeInTheDocument()

    await user.click(trigger)

    const liveSwitch = screen.getByRole("switch", {
      name: "Live refresh on, every 5s",
    })
    expect(liveSwitch).toBeChecked()
    expect(screen.getByText("every 5s")).toBeInTheDocument()
    expect(
      screen.getByText(
        "Refreshes automatically without changing the selected range.",
      ),
    ).toBeInTheDocument()
    expect(screen.queryByText(/Live 5 mins/)).not.toBeInTheDocument()
    expect(
      screen.getByRole("button", { name: "Last 5 minutes" }),
    ).toBeInTheDocument()
  })

  it.each([
    ["now-5m", "Last 5 minutes", "3s"],
    ["now-15m", "Last 15 minutes", "5s"],
    ["now-1h", "Last 1 hour", "10s"],
    ["now-24h", "Last 24 hours", "15s"],
  ])("shows the adaptive interval for %s (%s)", async (from, label, interval) => {
    const user = userEvent.setup()
    setUrl(`/services?from=${from}&to=now`)
    renderSelector()

    const trigger = screen.getByRole("button", { name: label })
    expect(trigger).toHaveAttribute("title", `Live refresh every ${interval}`)
    await user.click(trigger)
    expect(
      screen.getByRole("switch", {
        name: `Live refresh on, every ${interval}`,
      }),
    ).toBeChecked()
    expect(screen.getByText(`every ${interval}`)).toBeInTheDocument()
  })

  it("toggling live off and on only changes live, preserving range and other params", async () => {
    const user = userEvent.setup()
    setUrl("/services?from=now-1h&to=now&activity=http_server")
    renderSelector()

    const trigger = screen.getByRole("button", { name: "Last 1 hour" })
    expect(trigger).toHaveAttribute("title", "Live refresh every 10s")
    await user.click(trigger)

    await user.click(
      screen.getByRole("switch", { name: "Live refresh on, every 10s" }),
    )

    let url = getPushedUrl()
    expect(url.pathname).toBe("/services")
    expect(url.searchParams.get("from")).toBe("now-1h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.get("activity")).toBe("http_server")
    expect(url.searchParams.get("live")).toBe("false")

    expect(
      screen.getByRole("switch", { name: "Live refresh off" }),
    ).not.toBeChecked()
    expect(
      screen.getByText(
        "Turn on to refresh automatically without changing the selected range.",
      ),
    ).toBeInTheDocument()
    // Range label is unchanged, only the selector live state changes.
    expect(screen.getByTitle("Live refresh off")).toBeInTheDocument()

    await user.click(
      screen.getByRole("switch", { name: "Live refresh off" }),
    )
    url = getPushedUrl(1)
    expect(url.searchParams.get("from")).toBe("now-1h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.get("activity")).toBe("http_server")
    expect(url.searchParams.get("live")).toBe("true")
    expect(
      screen.getByRole("switch", { name: "Live refresh on, every 10s" }),
    ).toBeChecked()
  })

  it("changing a preset keeps live on and preserves other params", async () => {
    const user = userEvent.setup()
    setUrl("/services?from=now-15m&to=now&live=true&activity=http_server")
    renderSelector()

    await user.click(screen.getByRole("button", { name: "Last 15 minutes" }))
    await user.click(screen.getByRole("button", { name: "Last 1 hour" }))

    const url = getPushedUrl()
    expect(url.searchParams.get("from")).toBe("now-1h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.get("live")).toBe("true")
    expect(url.searchParams.get("activity")).toBe("http_server")

    const trigger = await screen.findByRole("button", { name: "Last 1 hour" })
    expect(trigger).toHaveAttribute("title", "Live refresh every 10s")
    await user.click(trigger)
    expect(
      screen.getByRole("switch", { name: "Live refresh on, every 10s" }),
    ).toBeChecked()
  })

  it("changing a preset when live is opted out preserves live=false", async () => {
    const user = userEvent.setup()
    setUrl("/services?from=now-15m&to=now&live=false")
    renderSelector()

    await user.click(screen.getByRole("button", { name: "Last 15 minutes" }))
    await user.click(screen.getByRole("button", { name: "Last 5 minutes" }))

    const url = getPushedUrl()
    expect(url.searchParams.get("from")).toBe("now-5m")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.get("live")).toBe("false")

    const trigger = screen.getByRole("button", { name: "Last 5 minutes" })
    expect(trigger).toHaveAttribute("title", "Live refresh off")
    await user.click(trigger)
    expect(
      screen.getByRole("switch", { name: "Live refresh off" }),
    ).not.toBeChecked()
  })

  it("applying a custom To=now range keeps live on and updates the interval", async () => {
    const user = userEvent.setup()
    setUrl("/services?from=now-15m&to=now")
    renderSelector()

    await user.click(screen.getByRole("button", { name: "Last 15 minutes" }))
    const fromInput = screen.getByLabelText("From")
    const toInput = screen.getByLabelText("To")
    await user.clear(fromInput)
    await user.type(fromInput, "now-2h")
    await user.clear(toInput)
    await user.type(toInput, "now")
    await user.click(screen.getByRole("button", { name: "Apply" }))

    const url = getPushedUrl()
    expect(url.searchParams.get("from")).toBe("now-2h")
    expect(url.searchParams.get("to")).toBe("now")
    expect(url.searchParams.has("live")).toBe(false)

    const trigger = await screen.findByRole("button", {
      name: "now-2h - now",
    })
    expect(trigger).toHaveAttribute("title", "Live refresh every 15s")
    await user.click(trigger)
    expect(
      screen.getByRole("switch", { name: "Live refresh on, every 15s" }),
    ).toBeChecked()
  })

  it("disables live and explains why when a custom To is not now", async () => {
    const user = userEvent.setup()
    setUrl("/services?from=now-1h&to=now")
    renderSelector()

    await user.click(screen.getByRole("button", { name: "Last 1 hour" }))
    const fromInput = screen.getByLabelText("From")
    const toInput = screen.getByLabelText("To")
    await user.clear(fromInput)
    await user.type(fromInput, "now-2h")
    await user.clear(toInput)
    await user.type(toInput, "now-30m")
    await user.click(screen.getByRole("button", { name: "Apply" }))

    const url = getPushedUrl()
    expect(url.searchParams.get("from")).toBe("now-2h")
    expect(url.searchParams.get("to")).toBe("now-30m")
    expect(url.searchParams.has("live")).toBe(false)

    const trigger = await screen.findByRole("button", {
      name: "now-2h - now-30m",
    })
    expect(trigger).toHaveAttribute(
      "title",
      "Set To to now to enable live refresh",
    )
    await user.click(trigger)

    const liveSwitch = screen.getByRole("switch", {
      name: "Live refresh off, set To to now",
    })
    expect(liveSwitch).toHaveAttribute("aria-disabled", "true")
    expect(liveSwitch).not.toBeChecked()
    expect(
      screen.getByText(
        "Set To to now to enable live refresh. Your selected range is unchanged.",
      ),
    ).toBeInTheDocument()
    await user.click(liveSwitch)
    expect(inertia.push).toHaveBeenCalledTimes(1)
  })

  it("disables live for an absolute To even if live=true was in the URL", async () => {
    const user = userEvent.setup()
    setUrl(
      "/services?from=now-1h&to=2026-01-01T01:00:00.000Z&live=true",
    )
    renderSelector()

    const trigger = screen.getByTitle(
      "Set To to now to enable live refresh",
    )
    await user.click(trigger)
    const liveSwitch = screen.getByRole("switch", {
      name: "Live refresh off, set To to now",
    })
    expect(liveSwitch).toHaveAttribute("aria-disabled", "true")
    expect(liveSwitch).not.toBeChecked()
  })

  it("hides the live state on pages that do not poll", async () => {
    const user = userEvent.setup()
    setUrl("/trace/abc?from=now-15m&to=now")
    renderSelector(false)

    const trigger = screen.getByRole("button", { name: "Last 15 minutes" })
    expect(trigger).not.toHaveAttribute("title")
    expect(screen.queryByTitle(/Live refresh/)).not.toBeInTheDocument()

    await user.click(trigger)
    expect(
      await screen.findByRole("button", { name: "Last 5 minutes" }),
    ).toBeInTheDocument()
    expect(screen.queryByRole("switch")).not.toBeInTheDocument()
    expect(screen.queryByText(/Live refresh/)).not.toBeInTheDocument()
  })
})
