import { useId } from "react"
import { router } from "@inertiajs/react"

import {
  buildServiceHref,
  formatCount,
  formatLatency,
  formatRate,
} from "@/lib/service-overview"
import { cn } from "@/lib/utils"
import type { ServiceDependency } from "@/types"

const GRAPH_WIDTH = 920
const ROOT_X = 24
const ROOT_WIDTH = 220
const TARGET_X = 650
const TARGET_WIDTH = 236
const NODE_HEIGHT = 64
const VERTICAL_PADDING = 24
const NODE_GAP = 32
const EDGE_LABEL_WIDTH = 232
const EDGE_LABEL_HEIGHT = 40
const ARROW_SIZE = 10

function truncateServiceName(name: string, maxLength = 24): string {
  if (name.length <= maxLength) return name
  return `${name.slice(0, maxLength - 1)}…`
}

function graphHeight(dependencyCount: number): number {
  const count = Math.max(dependencyCount, 1)
  return (
    VERTICAL_PADDING * 2 + count * NODE_HEIGHT + (count - 1) * NODE_GAP
  )
}

function targetY(index: number): number {
  return VERTICAL_PADDING + index * (NODE_HEIGHT + NODE_GAP)
}

function edgeCallsLabel(dependency: ServiceDependency): string {
  const calls = `${formatCount(dependency.call_count)} ${dependency.call_count === 1 ? "call" : "calls"}`
  if (
    dependency.error_status !== "complete" ||
    dependency.error_count == null
  ) {
    return `${calls} · failed —`
  }
  return `${calls} · ${formatCount(dependency.error_count)} failed`
}

function edgeLatencyLabel(dependency: ServiceDependency): string {
  const latency =
    dependency.latency_status === "missing"
      ? "—"
      : formatLatency(dependency.latency_p50, dependency.latency_unit)
  return `p50 ${latency} · ${formatRate(dependency.call_rate, "calls")}`
}

export function ServiceDependencyGraph({
  sourceService,
  dependencies,
  from,
  to,
  liveParam,
}: {
  sourceService: string
  dependencies: ServiceDependency[]
  from: string
  to: string
  liveParam?: boolean
}) {
  const titleId = useId()
  const descriptionId = useId()
  const height = graphHeight(dependencies.length)
  const rootY = (height - NODE_HEIGHT) / 2
  const rootCenterY = rootY + NODE_HEIGHT / 2
  const rootRight = ROOT_X + ROOT_WIDTH
  const edgeLabelX = (rootRight + TARGET_X) / 2
  const hasIncompleteErrors = dependencies.some(
    (dependency) => dependency.error_status !== "complete",
  )
  const edges = dependencies.map((dependency, index) => {
    const y = targetY(index)
    const targetCenterY = y + NODE_HEIGHT / 2
    const labelY = (rootCenterY + targetCenterY) / 2
    const hasFailed =
      dependency.error_status === "complete" &&
      (dependency.error_count ?? 0) > 0
    const incompleteErrors = dependency.error_status !== "complete"
    const href = buildServiceHref(
      dependency.target_service,
      from,
      to,
      liveParam,
    )
    const path = [
      `M ${rootRight} ${rootCenterY}`,
      `C ${rootRight + 90} ${rootCenterY},`,
      `${TARGET_X - 90} ${targetCenterY},`,
      `${TARGET_X - ARROW_SIZE + 2} ${targetCenterY}`,
    ].join(" ")
    return {
      dependency,
      y,
      targetCenterY,
      labelY,
      hasFailed,
      incompleteErrors,
      href,
      path,
      callLabel: edgeCallsLabel(dependency),
      latencyLabel: edgeLatencyLabel(dependency),
    }
  })

  return (
    <figure className="space-y-2">
      <div className="overflow-x-auto rounded-md border bg-muted/20 p-2">
        <svg
          role="group"
          aria-labelledby={titleId}
          aria-describedby={descriptionId}
          viewBox={`0 0 ${GRAPH_WIDTH} ${height}`}
          className="h-auto w-full min-w-[680px]"
        >
          <title id={titleId}>Observed dependency graph</title>
          <desc id={descriptionId}>
            {`${sourceService} has ${dependencies.length} observed downstream ${
              dependencies.length === 1 ? "dependency" : "dependencies"
            } from observed traces.`}
          </desc>

          {edges.map(
            ({
              dependency,
              targetCenterY,
              hasFailed,
              incompleteErrors,
              path,
            }) => (
              <g key={`edge-${dependency.target_service}`} aria-hidden="true">
                <path
                  d={path}
                  fill="none"
                  strokeWidth={hasFailed ? 2 : 1.5}
                  strokeDasharray={incompleteErrors ? "5 5" : undefined}
                  className={
                    hasFailed
                      ? "stroke-destructive"
                      : "stroke-muted-foreground"
                  }
                />
                <polygon
                  points={[
                    `${TARGET_X - 2},${targetCenterY}`,
                    `${TARGET_X - 2 - ARROW_SIZE},${targetCenterY - 5}`,
                    `${TARGET_X - 2 - ARROW_SIZE},${targetCenterY + 5}`,
                  ].join(" ")}
                  className={
                    hasFailed ? "fill-destructive" : "fill-muted-foreground"
                  }
                />
              </g>
            ),
          )}

          {edges.map(
            ({
              dependency,
              y,
              labelY,
              hasFailed,
              href,
              callLabel,
              latencyLabel,
            }) => (
              <g key={`node-${dependency.target_service}`}>
                <g>
                  <rect
                    x={edgeLabelX - EDGE_LABEL_WIDTH / 2}
                    y={labelY - EDGE_LABEL_HEIGHT / 2}
                    width={EDGE_LABEL_WIDTH}
                    height={EDGE_LABEL_HEIGHT}
                    rx={8}
                    strokeWidth={1}
                    className="fill-card stroke-border"
                  />
                  <text
                    x={edgeLabelX}
                    y={labelY - 4}
                    textAnchor="middle"
                    className={cn(
                      "font-mono text-[11px] font-medium",
                      hasFailed ? "fill-destructive" : "fill-foreground",
                    )}
                  >
                    {callLabel}
                  </text>
                  <text
                    x={edgeLabelX}
                    y={labelY + 12}
                    textAnchor="middle"
                    className="fill-muted-foreground font-mono text-[10px]"
                  >
                    {latencyLabel}
                  </text>
                </g>
                <g
                  role="link"
                  tabIndex={0}
                  aria-label={`Open ${dependency.target_service} service details`}
                  onClick={() => router.visit(href)}
                  onKeyDown={(event) => {
                    if (event.key === "Enter" || event.key === " ") {
                      event.preventDefault()
                      router.visit(href)
                    }
                  }}
                  className="group cursor-pointer focus-visible:outline-none"
                >
                  <rect
                    x={TARGET_X}
                    y={y}
                    width={TARGET_WIDTH}
                    height={NODE_HEIGHT}
                    rx={10}
                    strokeWidth={hasFailed ? 1.5 : 1}
                    className={cn(
                      "fill-card transition-colors group-hover:stroke-primary group-focus-visible:stroke-ring",
                      hasFailed ? "stroke-destructive" : "stroke-border",
                    )}
                  />
                  <text
                    x={TARGET_X + 16}
                    y={y + 27}
                    className="fill-card-foreground font-mono text-[13px] font-semibold"
                  >
                    {truncateServiceName(dependency.target_service)}
                  </text>
                  <text
                    x={TARGET_X + 16}
                    y={y + 46}
                    className="fill-muted-foreground text-[11px]"
                  >
                    Downstream · target
                  </text>
                  {hasFailed && (
                    <circle
                      cx={TARGET_X + TARGET_WIDTH - 18}
                      cy={y + 20}
                      r={4}
                      className="fill-destructive"
                      aria-hidden="true"
                    />
                  )}
                </g>
              </g>
            ),
          )}

          <g aria-label={`Source service ${sourceService}`}>
            <rect
              x={ROOT_X}
              y={rootY}
              width={ROOT_WIDTH}
              height={NODE_HEIGHT}
              rx={10}
              strokeWidth={1.5}
              className="fill-secondary stroke-primary"
            />
            <text
              x={ROOT_X + 16}
              y={rootY + 27}
              className="fill-secondary-foreground font-mono text-[13px] font-semibold"
            >
              {truncateServiceName(sourceService)}
            </text>
            <text
              x={ROOT_X + 16}
              y={rootY + 46}
              className="fill-muted-foreground text-[11px]"
            >
              This service · source
            </text>
          </g>
        </svg>
      </div>
      <figcaption className="text-xs text-muted-foreground">
        Arrows point from caller to downstream service. Select a downstream
        node to open its service detail.
        {hasIncompleteErrors && " Dashed edges mark incomplete error coverage."}
      </figcaption>
    </figure>
  )
}
