import { render, screen } from "@testing-library/react"
import { describe, expect, it, vi } from "vitest"

import { HavingSection } from "./having-section"

const refs = [{ id: "A", label: "count(*)" }]

describe("HavingSection", () => {
  it("syncs the value input when the external condition changes", () => {
    const onChange = vi.fn()
    const { rerender } = render(
      <HavingSection
        having={{ ref: "A", op: ">", value: 0 }}
        refs={refs}
        onChange={onChange}
      />
    )

    const input = screen.getByPlaceholderText("value")
    expect(input).toHaveValue(0)

    rerender(
      <HavingSection
        having={{ ref: "A", op: ">", value: 42 }}
        refs={refs}
        onChange={onChange}
      />
    )

    expect(input).toHaveValue(42)
  })
})
