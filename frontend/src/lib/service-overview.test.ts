import { describe, expect, it } from "vitest"

import { describeServiceCoverage } from "./service-overview"
import type { ServiceOverviewCoverage } from "@/types"

function coverage(overrides: Partial<ServiceOverviewCoverage>): ServiceOverviewCoverage {
  return {
    status: "missing_server_metric",
    server_metric: false,
    traces: false,
    logs: false,
    has_metrics: false,
    route_attrs: null,
    status_codes: null,
    last_activity_at: 1000,
    issues: [],
    ...overrides,
  }
}

describe("describeServiceCoverage", () => {
  it("uses exclusive labels when only traces or logs are present", () => {
    expect(describeServiceCoverage(coverage({ traces: true })).label).toBe(
      "Traces only",
    )
    expect(describeServiceCoverage(coverage({ logs: true })).label).toBe(
      "Logs only",
    )
  })

  it("does not mislabel mixed telemetry as traces/logs only", () => {
    expect(
      describeServiceCoverage(coverage({ traces: true, has_metrics: true })).label,
    ).toBe("Traces + metrics")
    expect(
      describeServiceCoverage(coverage({ logs: true, has_metrics: true })).label,
    ).toBe("Logs + metrics")
    expect(
      describeServiceCoverage(
        coverage({ traces: true, logs: true, has_metrics: true }),
      ).label,
    ).toBe("Traces + logs + metrics")
    expect(
      describeServiceCoverage(coverage({ traces: true, logs: true })).label,
    ).toBe("Traces + logs")
  })

  it("labels non-trace/log metrics as Other metrics", () => {
    expect(describeServiceCoverage(coverage({ has_metrics: true })).label).toBe(
      "Other metrics",
    )
  })
})
