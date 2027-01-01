import apacheKafkaLogo from "@/assets/service-types/apachekafka.svg"
import dotnetLogo from "@/assets/service-types/dotnet.svg"
import envoyProxyLogo from "@/assets/service-types/envoyproxy.svg"
import goLogo from "@/assets/service-types/go.svg"
import mongodbLogo from "@/assets/service-types/mongodb.svg"
import mysqlLogo from "@/assets/service-types/mysql.svg"
import nginxLogo from "@/assets/service-types/nginx.svg"
import nodejsLogo from "@/assets/service-types/nodedotjs.svg"
import openjdkLogo from "@/assets/service-types/openjdk.svg"
import phpLogo from "@/assets/service-types/php.svg"
import postgresqlLogo from "@/assets/service-types/postgresql.svg"
import pythonLogo from "@/assets/service-types/python.svg"
import redisLogo from "@/assets/service-types/redis.svg"
import rubyLogo from "@/assets/service-types/ruby.svg"
import rustLogo from "@/assets/service-types/rust.svg"
import traefikLogo from "@/assets/service-types/traefikproxy.svg"
import {
  getServiceTypeAccessibleName,
  getServiceTypeDefinition,
  getServiceTypeTooltip,
} from "@/lib/service-types"
import { cn } from "@/lib/utils"

const SERVICE_TYPE_LOGOS: Record<string, string> = {
  go: goLogo,
  java: openjdkLogo,
  python: pythonLogo,
  nodejs: nodejsLogo,
  dotnet: dotnetLogo,
  ruby: rubyLogo,
  php: phpLogo,
  rust: rustLogo,
  nginx: nginxLogo,
  traefik: traefikLogo,
  envoy: envoyProxyLogo,
  kafka: apacheKafkaLogo,
  mysql: mysqlLogo,
  postgresql: postgresqlLogo,
  mongodb: mongodbLogo,
  redis: redisLogo,
}

function GenericServiceGlyph() {
  return (
    <svg
      viewBox="0 0 24 24"
      className="size-[72%]"
      aria-hidden="true"
      focusable="false"
    >
      <g fill="none" stroke="#fff" strokeWidth="1.6" strokeLinejoin="round">
        <path d="M12 5.3l6 3.2v7.4L12 19l-6-3.1V8.5z" />
        <path d="M6.2 8.7L12 11.8l5.8-3.1M12 11.8V19" strokeWidth="1.3" />
      </g>
    </svg>
  )
}

function ServiceTypeMark({ type }: { type?: string | null }) {
  const definition = getServiceTypeDefinition(type)
  const logo = SERVICE_TYPE_LOGOS[definition.id]

  return (
    <span
      className="flex size-full items-center justify-center rounded-[5px] ring-1 ring-foreground/10"
      style={{ backgroundColor: definition.color }}
    >
      {logo ? (
        <img
          src={logo}
          alt=""
          aria-hidden="true"
          draggable={false}
          className="size-[72%] select-none"
          style={{ filter: "brightness(0) invert(1)" }}
        />
      ) : (
        <GenericServiceGlyph />
      )}
    </span>
  )
}

export function ServiceTypeIcon({
  type,
  typeSource,
  typeConfidence,
  className,
  decorative = false,
}: {
  type?: string | null
  typeSource?: string | null
  typeConfidence?: string | null
  className?: string
  decorative?: boolean
}) {
  const definition = getServiceTypeDefinition(type)
  const classes = cn("inline-flex shrink-0", className ?? "size-4")

  if (decorative) {
    return (
      <span
        aria-hidden="true"
        data-service-type={definition.id}
        className={classes}
      >
        <ServiceTypeMark type={type} />
      </span>
    )
  }

  return (
    <span
      role="img"
      aria-label={getServiceTypeAccessibleName(type)}
      title={getServiceTypeTooltip({ type, typeSource, typeConfidence })}
      data-service-type={definition.id}
      className={classes}
    >
      <ServiceTypeMark type={type} />
    </span>
  )
}

export function ServiceTypeBadge({
  type,
  typeSource,
  typeConfidence,
  className,
}: {
  type?: string | null
  typeSource?: string | null
  typeConfidence?: string | null
  className?: string
}) {
  const definition = getServiceTypeDefinition(type)
  return (
    <span
      role="img"
      aria-label={getServiceTypeAccessibleName(type)}
      title={getServiceTypeTooltip({ type, typeSource, typeConfidence })}
      data-service-type={definition.id}
      className={cn(
        "inline-flex w-fit items-center gap-1 rounded-md border border-border/70 bg-muted/40 px-1.5 py-0.5 text-xs font-medium text-muted-foreground",
        className,
      )}
    >
      <ServiceTypeIcon type={type} decorative className="size-4" />
      <span>{definition.label}</span>
    </span>
  )
}
