import { describe, it, expect } from "vitest"
import {
  buildFilterExpr,
  queryStateFromEntity,
  queryStateToPayload,
} from "./query-helpers"

describe("buildFilterExpr", () => {
  it("keeps exists filters even without a value", () => {
    expect(
      buildFilterExpr([{ field: "attr.host", op: "exists", value: "" }]),
    ).toEqual({ field: "attr.host", op: "exists", value: "" })
  })

  it("drops filters that are missing a field or value", () => {
    expect(
      buildFilterExpr([
        { field: "", op: "=", value: "x" },
        { field: "service", op: "=", value: "" },
      ]),
    ).toBeUndefined()
  })

  it("preserves compound OR filters alongside simple filters", () => {
    expect(
      buildFilterExpr([
        { field: "service", op: "=", value: "edge" },
        {
          or: [
            { field: "attr.messaging.system.name", op: "=", value: "kafka" },
            { field: "attr.messaging.system", op: "=", value: "kafka" },
          ],
        },
      ]),
    ).toEqual({
      and: [
        { field: "service", op: "=", value: "edge" },
        {
          or: [
            { field: "attr.messaging.system.name", op: "=", value: "kafka" },
            { field: "attr.messaging.system", op: "=", value: "kafka" },
          ],
        },
      ],
    })
    expect(
      buildFilterExpr([
        {
          or: [
            { field: "span.kind", op: "=", value: "consumer" },
            { field: "attr.messaging.operation.type", op: "=", value: "process" },
          ],
        },
      ]),
    ).toEqual({
      or: [
        { field: "span.kind", op: "=", value: "consumer" },
        { field: "attr.messaging.operation.type", op: "=", value: "process" },
      ],
    })
    expect(
      buildFilterExpr([{ or: [{ field: "", op: "=", value: "x" }] }]),
    ).toBeUndefined()
  })
})

describe("queryStateFromEntity", () => {
  it("defaults missing visualization to time_series for metrics mode", () => {
    const state = queryStateFromEntity({
      query_mode: "metrics",
      query: {
        metrics: [{ id: "A", name: "x", agg: "last" }],
        group_by: ["attr.tier"],
      },
    })

    expect(state.visualization).toEqual({ type: "time_series" })
  })

  it("preserves extra fields on a valid metrics time_series visualization", () => {
    const state = queryStateFromEntity({
      query_mode: "metrics",
      query: {
        metrics: [{ id: "A", name: "x", agg: "last" }],
        visualization: { type: "time_series", bucket_ms: 60000, overlay: true },
      },
    })

    expect(state.visualization).toEqual({
      type: "time_series",
      bucket_ms: 60000,
      overlay: true,
    })
  })

  it("forces time_series for metrics mode even if stored visualization is table", () => {
    const state = queryStateFromEntity({
      query_mode: "metrics",
      query: {
        metrics: [{ id: "A", name: "x", agg: "last" }],
        visualization: { type: "table" },
      },
    })

    expect(state.visualization).toEqual({ type: "time_series" })
  })

  it("defaults missing visualization to table for events mode", () => {
    const state = queryStateFromEntity({
      query_mode: "events",
      query: {},
    })

    expect(state.visualization).toEqual({ type: "table" })
  })

  it("preserves explicit visualization for events mode", () => {
    const state = queryStateFromEntity({
      query_mode: "events",
      query: { visualization: { type: "time_series" } },
    })

    expect(state.visualization).toEqual({ type: "time_series" })
  })
})

describe("queryStateToPayload", () => {
  it("coerces metrics-mode payload visualization to time_series", () => {
    const payload = queryStateToPayload({
      mode: "metrics",
      filters: [],
      aggregations: [],
      groupBy: [],
      metrics: [{ id: "A", name: "x", agg: "last" }],
      formulas: [],
      visualization: { type: "table" },
    })

    expect(payload.visualization).toEqual({ type: "time_series" })
  })

  it("preserves events-mode visualization in payload", () => {
    const payload = queryStateToPayload({
      mode: "events",
      filters: [],
      aggregations: [{ id: "A", field: "*", function: "count" }],
      groupBy: [],
      metrics: [],
      formulas: [],
      visualization: { type: "table" },
    })

    expect(payload.visualization).toEqual({ type: "table" })
  })

  it("persists formulas in metrics-mode payload (so notebook cells round-trip)", () => {
    const payload = queryStateToPayload({
      mode: "metrics",
      filters: [],
      aggregations: [],
      groupBy: [],
      metrics: [{ id: "A", name: "mem.free", agg: "last" }],
      formulas: [{ id: "F1", expr: "A * 100", name: "scaled" }],
      visualization: { type: "time_series" },
    })

    expect(payload.formulas).toEqual([
      { id: "F1", expr: "A * 100", name: "scaled" },
    ])
  })

  it("omits empty formulas array from payload", () => {
    const payload = queryStateToPayload({
      mode: "metrics",
      filters: [],
      aggregations: [],
      groupBy: [],
      metrics: [{ id: "A", name: "mem.free", agg: "last" }],
      formulas: [],
      visualization: { type: "time_series" },
    })

    expect(payload).not.toHaveProperty("formulas")
  })

  it("persists hidden_metrics in visualization (round-trips through notebook cells)", () => {
    const payload = queryStateToPayload({
      mode: "metrics",
      filters: [],
      aggregations: [],
      groupBy: [],
      metrics: [{ id: "A", name: "mem.free", agg: "last" }],
      formulas: [],
      visualization: { type: "time_series", hidden_metrics: ["A"] },
    })

    expect(payload.visualization).toEqual({
      type: "time_series",
      hidden_metrics: ["A"],
    })
  })
})
