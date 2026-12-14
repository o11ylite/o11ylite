import { describe, it, expect } from "vitest"

import { buildEventsPayload, buildMetricsPayload } from "./use-query-execution"
import type { QueryBuilderState } from "@/types"

const baseMetricsState: QueryBuilderState = {
  mode: "metrics",
  filters: [],
  aggregations: [],
  groupBy: [],
  metrics: [
    { id: "A", name: "mem.free", agg: "last" },
    { id: "B", name: "mem.total", agg: "last" },
  ],
  formulas: [],
  visualization: { type: "time_series" },
}

describe("buildMetricsPayload", () => {
  it("omits formulas when empty", () => {
    const payload = buildMetricsPayload(baseMetricsState)
    expect(payload).not.toBeNull()
    expect(payload!).not.toHaveProperty("formulas")
  })

  it("includes formulas when present", () => {
    const payload = buildMetricsPayload({
      ...baseMetricsState,
      formulas: [{ id: "F1", expr: "A / B * 100", name: "free %", unit: "%" }],
    })
    expect(payload!.formulas).toEqual([
      { id: "F1", expr: "A / B * 100", name: "free %", unit: "%" },
    ])
  })

  it("drops formulas with empty/whitespace-only expr (don't 400 mid-typing)", () => {
    const payload = buildMetricsPayload({
      ...baseMetricsState,
      formulas: [
        { id: "F1", expr: "" },
        { id: "F2", expr: "   " },
        { id: "F3", expr: "A / B" },
      ],
    })
    expect(payload!.formulas).toEqual([{ id: "F3", expr: "A / B" }])
  })

  it("omits formulas key entirely when all formulas are empty", () => {
    const payload = buildMetricsPayload({
      ...baseMetricsState,
      formulas: [{ id: "F1", expr: "" }],
    })
    expect(payload!).not.toHaveProperty("formulas")
  })

  it("returns null when no valid metrics even if formulas present", () => {
    expect(
      buildMetricsPayload({
        ...baseMetricsState,
        metrics: [],
        formulas: [{ id: "F1", expr: "1 + 2" }],
      })
    ).toBeNull()
  })
})

describe("buildEventsPayload", () => {
  const baseEventsState: QueryBuilderState = {
    mode: "events",
    filters: [],
    aggregations: [],
    groupBy: [],
    metrics: [],
    formulas: [],
    visualization: { type: "table" },
  }

  it("omits render-only table visualization fields from the request", () => {
    const payload = buildEventsPayload({
      ...baseEventsState,
      visualization: {
        type: "table",
        displayed_fields: ["timestamp", "service"],
        sort: { field: "timestamp", order: "desc" },
      },
    })
    expect(payload!.visualization).toEqual({
      type: "table",
      sort: { field: "timestamp", order: "desc" },
    })
  })

  it("omits render-only time series fields from the request", () => {
    const payload = buildEventsPayload({
      ...baseEventsState,
      aggregations: [{ id: "A", field: "*", function: "count" }],
      visualization: {
        type: "time_series",
        overlay: true,
        render_as: "bar",
      },
    })
    expect(payload!.visualization).toEqual({ type: "time_series" })
  })
})
