// ============================================================================
// Service Type Presentation
// ============================================================================
// Maps backend service type ids to UI labels, icons, accessible names and
// provenance tooltips. Unknown/missing types fall back to the generic icon.

export type ServiceTypeKind = "runtime" | "infrastructure" | "generic"

export interface ServiceTypeDefinition {
  id: string
  label: string
  kind: ServiceTypeKind
  color: string
  accessibleName: string
}

export const SERVICE_TYPE_DEFINITIONS: Record<string, ServiceTypeDefinition> = {
  go: {
    id: "go",
    label: "Go",
    kind: "runtime",
    color: "#00ADD8",
    accessibleName: "Go service",
  },
  java: {
    id: "java",
    label: "Java",
    kind: "runtime",
    color: "#E76F00",
    accessibleName: "Java service",
  },
  python: {
    id: "python",
    label: "Python",
    kind: "runtime",
    color: "#3776AB",
    accessibleName: "Python service",
  },
  nodejs: {
    id: "nodejs",
    label: "Node.js",
    kind: "runtime",
    color: "#5FA04E",
    accessibleName: "Node.js service",
  },
  dotnet: {
    id: "dotnet",
    label: ".NET",
    kind: "runtime",
    color: "#512BD4",
    accessibleName: ".NET service",
  },
  ruby: {
    id: "ruby",
    label: "Ruby",
    kind: "runtime",
    color: "#CC342D",
    accessibleName: "Ruby service",
  },
  php: {
    id: "php",
    label: "PHP",
    kind: "runtime",
    color: "#777BB4",
    accessibleName: "PHP service",
  },
  rust: {
    id: "rust",
    label: "Rust",
    kind: "runtime",
    color: "#CE422B",
    accessibleName: "Rust service",
  },
  nginx: {
    id: "nginx",
    label: "nginx",
    kind: "infrastructure",
    color: "#009639",
    accessibleName: "nginx",
  },
  traefik: {
    id: "traefik",
    label: "Traefik",
    kind: "infrastructure",
    color: "#24A1C1",
    accessibleName: "Traefik",
  },
  envoy: {
    id: "envoy",
    label: "Envoy",
    kind: "infrastructure",
    color: "#7C4DFF",
    accessibleName: "Envoy",
  },
  kafka: {
    id: "kafka",
    label: "Kafka",
    kind: "infrastructure",
    color: "#231F20",
    accessibleName: "Kafka",
  },
  mysql: {
    id: "mysql",
    label: "MySQL",
    kind: "infrastructure",
    color: "#00758F",
    accessibleName: "MySQL",
  },
  postgresql: {
    id: "postgresql",
    label: "PostgreSQL",
    kind: "infrastructure",
    color: "#336791",
    accessibleName: "PostgreSQL",
  },
  mongodb: {
    id: "mongodb",
    label: "MongoDB",
    kind: "infrastructure",
    color: "#47A248",
    accessibleName: "MongoDB",
  },
  redis: {
    id: "redis",
    label: "Redis",
    kind: "infrastructure",
    color: "#DC382D",
    accessibleName: "Redis",
  },
  generic: {
    id: "generic",
    label: "Service",
    kind: "generic",
    color: "#64748B",
    accessibleName: "Unknown service type",
  },
}

export const SERVICE_TYPE_IDS = Object.keys(SERVICE_TYPE_DEFINITIONS)

const SERVICE_TYPE_ALIASES: Record<string, string> = {
  node: "nodejs",
  "node.js": "nodejs",
  postgres: "postgresql",
  mongo: "mongodb",
  ".net": "dotnet",
}

const SOURCE_LABELS: Record<string, string> = {
  otel_sdk: "Detected from OTel SDK language",
  process_runtime: "Detected from OTel process runtime",
  db_attributes: "Detected from DB/protocol attributes",
  db_server_metrics: "Detected from DB server metrics",
  k8s: "Detected from Kubernetes metadata",
  heuristic: "Inferred from service or executable name",
  unknown: "Unknown provenance",
}

export function normalizeServiceType(type?: string | null): string {
  if (typeof type !== "string") return "generic"
  const normalized = type.trim().toLowerCase()
  if (SERVICE_TYPE_DEFINITIONS[normalized]) return normalized
  const alias = SERVICE_TYPE_ALIASES[normalized]
  if (alias && SERVICE_TYPE_DEFINITIONS[alias]) return alias
  return "generic"
}

export function getServiceTypeDefinition(
  type?: string | null,
): ServiceTypeDefinition {
  return SERVICE_TYPE_DEFINITIONS[normalizeServiceType(type)]
}

export function getServiceTypeLabel(type?: string | null): string {
  return getServiceTypeDefinition(type).label
}

export function getServiceTypeAccessibleName(type?: string | null): string {
  return getServiceTypeDefinition(type).accessibleName
}

export function describeServiceTypeSource(source?: string | null): string {
  if (typeof source !== "string" || source.trim() === "") {
    return SOURCE_LABELS.unknown
  }
  const normalized = source.trim().toLowerCase()
  return SOURCE_LABELS[normalized] ?? `Detected from ${source.trim()}`
}

export function getServiceTypeTooltip({
  type,
  typeSource,
  typeConfidence,
}: {
  type?: string | null
  typeSource?: string | null
  typeConfidence?: string | null
}): string {
  const definition = getServiceTypeDefinition(type)
  const sourceLabel = describeServiceTypeSource(typeSource)
  const confidence =
    typeof typeConfidence === "string" && typeConfidence.trim() !== ""
      ? ` (${typeConfidence.trim().toLowerCase()} confidence)`
      : ""
  return `Service type: ${definition.label} · ${sourceLabel}${confidence}`
}
