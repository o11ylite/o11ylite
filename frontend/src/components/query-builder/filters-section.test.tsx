import { render, screen } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { describe, expect, it, vi } from "vitest"

import { FiltersSection } from "./filters-section"

const fields = [
  { name: "meta.signal_type", type: "string" as const },
  { name: "service", type: "string" as const },
]

describe("FiltersSection", () => {
  it("removes a simple filter via its remove button", async () => {
    const user = userEvent.setup()
    const onFiltersChange = vi.fn()

    render(
      <FiltersSection
        filters={[
          { field: "meta.signal_type", op: "=", value: "log" },
          { field: "service", op: "=", value: "o11ylite" },
        ]}
        fields={fields}
        onFiltersChange={onFiltersChange}
      />
    )

    const removeButtons = screen.getAllByRole("button", {
      name: "Remove filter",
    })
    await user.click(removeButtons[0])

    expect(onFiltersChange).toHaveBeenCalledWith([
      { field: "service", op: "=", value: "o11ylite" },
    ])
  })
})
