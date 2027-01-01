import { render, screen } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { beforeEach, describe, expect, it } from "vitest"

import {
  Sidebar,
  SidebarProvider,
  SidebarTrigger,
  useSidebar,
} from "./sidebar"

const STORAGE_KEY = "sidebar_open"

function SidebarState() {
  const { open } = useSidebar()
  return (
    <span data-testid="sidebar-state">
      {open ? "expanded" : "collapsed"}
    </span>
  )
}

function renderSidebar() {
  return render(
    <SidebarProvider>
      <SidebarTrigger />
      <SidebarState />
    </SidebarProvider>
  )
}

function sidebarState() {
  return screen.getByTestId("sidebar-state").textContent
}

describe("SidebarProvider — open state persistence", () => {
  beforeEach(() => {
    window.localStorage.clear()
  })

  it("restores the collapsed state from localStorage on mount", () => {
    window.localStorage.setItem(STORAGE_KEY, "false")

    renderSidebar()

    expect(sidebarState()).toBe("collapsed")
  })

  it("persists the collapsed state across remounts", async () => {
    const browser = userEvent.setup()
    const { unmount } = renderSidebar()

    expect(sidebarState()).toBe("expanded")

    await browser.click(
      screen.getByRole("button", { name: /toggle sidebar/i })
    )

    expect(sidebarState()).toBe("collapsed")
    expect(window.localStorage.getItem(STORAGE_KEY)).toBe("false")

    unmount()
    renderSidebar()

    expect(sidebarState()).toBe("collapsed")
  })
})

describe("Sidebar desktop column", () => {
  it("paints the gap column through the full page height", () => {
    const { container } = render(
      <SidebarProvider>
        <Sidebar>
          <div>Sidebar content</div>
        </Sidebar>
      </SidebarProvider>
    )

    const gap = container.querySelector('[data-slot="sidebar-gap"]')
    expect(gap).toHaveClass("h-full", "bg-sidebar", "border-r")
    expect(gap).toHaveClass(
      "group-data-[collapsible=offcanvas]:w-0",
      "group-data-[collapsible=offcanvas]:border-r-0"
    )
  })
})
