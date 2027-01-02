import { render, screen, within } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { beforeEach, describe, expect, it, vi } from "vitest"

import type { ManagedService } from "@/types"

const { mockRouter } = vi.hoisted(() => ({
  mockRouter: {
    delete: vi.fn<
      (
        path: string,
        options: { data: { services: string[] }; onSuccess?: () => void },
      ) => void
    >(),
  },
}))

vi.mock("@inertiajs/react", () => ({
  router: mockRouter,
}))

const { ServicesTab } = await import("./services-tab")

const services: ManagedService[] = [
  {
    name: "api",
    last_seen_at: Date.now(),
    metric_count: 2,
    event_field_count: 3,
  },
  {
    name: "bogus-pod",
    last_seen_at: Date.now(),
    metric_count: 0,
    event_field_count: 0,
  },
]

describe("ServicesTab", () => {
  beforeEach(() => {
    mockRouter.delete.mockClear()
  })

  it("confirms before deleting selected services", async () => {
    const user = userEvent.setup()
    render(<ServicesTab services={services} />)

    await user.click(screen.getAllByRole("checkbox")[1])
    await user.click(screen.getByRole("button", { name: /delete/i }))

    const dialog = screen.getByRole("dialog")
    expect(within(dialog).getByText("Delete 1 service?")).toBeInTheDocument()

    await user.click(within(dialog).getByRole("button", { name: /delete/i }))

    expect(mockRouter.delete).toHaveBeenCalledTimes(1)
    const deleteCall = mockRouter.delete.mock.calls[0]
    expect(deleteCall[0]).toBe("/system/data-management/services")
    expect(deleteCall[1].data).toEqual({ services: ["api"] })
    expect(deleteCall[1].onSuccess).toBeTypeOf("function")
  })

  it("keeps selected services in the mutation payload when filtered out", async () => {
    const user = userEvent.setup()
    render(<ServicesTab services={services} />)

    await user.click(screen.getAllByRole("checkbox")[2])
    await user.type(screen.getByRole("textbox"), "api")

    expect(screen.getByText("1 selected")).toBeInTheDocument()
    await user.click(screen.getByRole("button", { name: /delete/i }))

    const dialog = screen.getByRole("dialog")
    expect(within(dialog).getByText("bogus-pod")).toBeInTheDocument()
    await user.click(within(dialog).getByRole("button", { name: /delete/i }))

    expect(mockRouter.delete).toHaveBeenCalledTimes(1)
    const deleteCall = mockRouter.delete.mock.calls[0]
    expect(deleteCall[1].data).toEqual({ services: ["bogus-pod"] })
  })
})
