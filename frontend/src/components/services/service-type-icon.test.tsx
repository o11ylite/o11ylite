import { render, screen } from "@testing-library/react"
import { describe, expect, it } from "vitest"

import {
  SERVICE_TYPE_DEFINITIONS,
  SERVICE_TYPE_IDS,
  getServiceTypeAccessibleName,
  getServiceTypeDefinition,
  getServiceTypeLabel,
  getServiceTypeTooltip,
  normalizeServiceType,
} from "@/lib/service-types"
import { ServiceTypeBadge, ServiceTypeIcon } from "./service-type-icon"

const REQUIRED_TYPES = [
  "go",
  "java",
  "python",
  "nodejs",
  "dotnet",
  "nginx",
  "traefik",
  "mysql",
  "postgresql",
  "mongodb",
  "redis",
  "kafka",
  "generic",
]

describe("service type mapping", () => {
  it("defines labels and accessible names for common types", () => {
    for (const type of REQUIRED_TYPES) {
      expect(SERVICE_TYPE_DEFINITIONS[type]).toBeDefined()
      expect(SERVICE_TYPE_IDS).toContain(type)
    }
    expect(getServiceTypeLabel("go")).toBe("Go")
    expect(getServiceTypeAccessibleName("go")).toBe("Go service")
    expect(getServiceTypeLabel("dotnet")).toBe(".NET")
    expect(getServiceTypeAccessibleName("dotnet")).toBe(".NET service")
    expect(getServiceTypeLabel("nginx")).toBe("nginx")
    expect(getServiceTypeAccessibleName("nginx")).toBe("nginx")
    expect(getServiceTypeLabel("postgresql")).toBe("PostgreSQL")
  })

  it("normalizes case, whitespace, aliases, and unknown values", () => {
    expect(normalizeServiceType("  Go ")).toBe("go")
    expect(normalizeServiceType("postgres")).toBe("postgresql")
    expect(normalizeServiceType("node")).toBe("nodejs")
    expect(normalizeServiceType("mystery")).toBe("generic")
    expect(normalizeServiceType("")).toBe("generic")
    expect(normalizeServiceType(null)).toBe("generic")
    expect(normalizeServiceType(undefined)).toBe("generic")
  })

  it("describes provenance for tooltips", () => {
    expect(
      getServiceTypeTooltip({
        type: "go",
        typeSource: "otel_sdk",
        typeConfidence: "high",
      }),
    ).toBe("Service type: Go · Detected from OTel SDK language (high confidence)")
    expect(
      getServiceTypeTooltip({
        type: "nginx",
        typeSource: "k8s",
        typeConfidence: "medium",
      }),
    ).toBe("Service type: nginx · Detected from Kubernetes metadata (medium confidence)")
    expect(getServiceTypeTooltip({ type: "unknown-type" })).toContain(
      "Unknown provenance",
    )
  })
})

describe("ServiceTypeIcon", () => {
  it("renders a local logo for every supported type and SVG fallback for generic", () => {
    render(
      <div>
        {SERVICE_TYPE_IDS.map((type) => (
          <ServiceTypeIcon key={type} type={type} />
        ))}
      </div>,
    )
    for (const type of SERVICE_TYPE_IDS) {
      const definition = getServiceTypeDefinition(type)
      const icon = screen.getByRole("img", { name: definition.accessibleName })
      expect(icon).toHaveAttribute("data-service-type", type)
      if (type === "generic") {
        expect(icon.querySelector("svg")).toBeInTheDocument()
      } else {
        const logo = icon.querySelector("img")
        expect(logo).toBeInTheDocument()
        expect(logo?.getAttribute("src")).toMatch(
          /^(data:image\/svg\+xml|.*\.svg)/,
        )
      }
    }
  })

  it("falls back to the generic icon and label for missing or unknown types", () => {
    const { rerender } = render(<ServiceTypeIcon type="mystery" />)
    const unknownIcon = screen.getByRole("img", {
      name: "Unknown service type",
    })
    expect(unknownIcon).toHaveAttribute("data-service-type", "generic")
    expect(unknownIcon.querySelector("svg")).toBeInTheDocument()
    expect(unknownIcon).toHaveAttribute("title", expect.stringContaining("Unknown provenance"))

    rerender(<ServiceTypeBadge type={undefined} />)
    expect(
      screen.getByRole("img", { name: "Unknown service type" }),
    ).toHaveAttribute("data-service-type", "generic")
    expect(screen.getByText("Service")).toBeInTheDocument()
  })

  it("renders badge label, accessible name, and provenance tooltip", () => {
    render(
      <ServiceTypeBadge
        type="python"
        typeSource="process_runtime"
        typeConfidence="high"
      />,
    )
    const badge = screen.getByRole("img", { name: "Python service" })
    expect(badge).toHaveTextContent("Python")
    expect(badge).toHaveAttribute(
      "title",
      "Service type: Python · Detected from OTel process runtime (high confidence)",
    )
  })
})
