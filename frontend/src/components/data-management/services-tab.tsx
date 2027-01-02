import { useMemo, useState } from "react"
import { router } from "@inertiajs/react"
import { Trash2 } from "lucide-react"

import { Button } from "@/components/ui/button"
import { Checkbox } from "@/components/ui/checkbox"
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table"
import { formatRelativeTime, useNow } from "@/lib/datetime"
import type { ManagedService } from "@/types"

import { DeleteServicesConfirmDialog } from "./delete-services-confirm-dialog"
import { SearchInput } from "./shared"
import { useSelection } from "./use-selection"

const LIVE_UPDATE_INTERVAL_MS = 30_000

export function ServicesTab({ services }: { services: ManagedService[] }) {
  const [search, setSearch] = useState("")
  const [deleteServices, setDeleteServices] = useState<string[] | null>(null)
  const now = useNow(LIVE_UPDATE_INTERVAL_MS)

  const filtered = useMemo(
    () => services.filter((s) => s.name.toLowerCase().includes(search.toLowerCase())),
    [services, search],
  )

  const { selected, toggle, toggleAll, clear, allSelected, someSelected } =
    useSelection(filtered)

  const selectedNames = useMemo(
    () => services.filter((s) => selected.has(s.name)).map((s) => s.name),
    [services, selected],
  )

  const handleDeleteConfirm = () => {
    if (!deleteServices) return
    router.delete("/system/data-management/services", {
      data: { services: deleteServices },
      onSuccess: () => {
        setDeleteServices(null)
        clear()
      },
    })
  }

  return (
    <div className="space-y-3">
      <SearchInput value={search} onChange={setSearch} placeholder="Filter services..." />

      {selectedNames.length > 0 && (
        <div className="flex items-center gap-2 rounded-md border bg-muted/50 px-3 py-2">
          <span className="text-sm text-muted-foreground">
            {selectedNames.length} selected
          </span>
          <div className="ml-auto flex gap-2">
            <Button variant="destructive" size="sm" onClick={() => setDeleteServices(selectedNames)}>
              <Trash2 className="mr-1" size={14} />
              Delete
            </Button>
          </div>
        </div>
      )}

      <Table>
        <TableHeader>
          <TableRow>
            <TableHead className="w-10">
              <Checkbox
                checked={allSelected}
                indeterminate={someSelected}
                onCheckedChange={toggleAll}
              />
            </TableHead>
            <TableHead>Name</TableHead>
            <TableHead className="w-28 text-right">Metrics</TableHead>
            <TableHead className="w-32 text-right">Event Fields</TableHead>
            <TableHead className="w-40">Last Seen</TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {filtered.length === 0 ? (
            <TableRow>
              <TableCell colSpan={5} className="text-center text-muted-foreground py-8">
                {search ? "No services match your search." : "No services."}
              </TableCell>
            </TableRow>
          ) : (
            filtered.map((service) => (
              <TableRow key={service.name}>
                <TableCell>
                  <Checkbox
                    checked={selected.has(service.name)}
                    onCheckedChange={() => toggle(service.name)}
                  />
                </TableCell>
                <TableCell className="font-mono text-sm">{service.name}</TableCell>
                <TableCell className="text-right tabular-nums text-sm text-muted-foreground">
                  {service.metric_count}
                </TableCell>
                <TableCell className="text-right tabular-nums text-sm text-muted-foreground">
                  {service.event_field_count}
                </TableCell>
                <TableCell className="text-sm text-muted-foreground">
                  {formatRelativeTime(service.last_seen_at, now)}
                </TableCell>
              </TableRow>
            ))
          )}
        </TableBody>
      </Table>

      <DeleteServicesConfirmDialog
        open={deleteServices !== null}
        services={deleteServices ?? []}
        onConfirm={handleDeleteConfirm}
        onCancel={() => setDeleteServices(null)}
      />
    </div>
  )
}
