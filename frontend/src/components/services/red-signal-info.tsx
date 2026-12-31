import { Info } from "lucide-react"

import { Button } from "@/components/ui/button"
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover"
import type { SignalInfo } from "@/lib/service-overview"

export function RedSignalInfo({ info }: { info: SignalInfo }) {
  return (
    <Popover>
      <PopoverTrigger
        render={
          <Button
            variant="ghost"
            size="icon-xs"
            aria-label={`${info.title} definition`}
            title={`${info.title} definition`}
          />
        }
      >
        <Info className="size-3.5" aria-hidden="true" />
      </PopoverTrigger>
      <PopoverContent align="start" className="w-80 text-xs">
        <p className="text-sm font-medium">{info.title}</p>
        <p className="text-muted-foreground">{info.definition}</p>
        {info.details.filter(Boolean).map((detail) => (
          <p key={detail} className="text-muted-foreground">
            {detail}
          </p>
        ))}
      </PopoverContent>
    </Popover>
  )
}
