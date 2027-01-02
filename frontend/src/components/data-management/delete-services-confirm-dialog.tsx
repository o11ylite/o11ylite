import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog"
import { Button } from "@/components/ui/button"

export function DeleteServicesConfirmDialog({
  open,
  services,
  onConfirm,
  onCancel,
}: {
  open: boolean
  services: string[]
  onConfirm: () => void
  onCancel: () => void
}) {
  return (
    <Dialog open={open} onOpenChange={(v) => !v && onCancel()}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>Delete {services.length} service{services.length > 1 ? "s" : ""}?</DialogTitle>
          <DialogDescription>
            This will permanently delete the telemetry data, metadata, and catalog entries
            for {services.length > 1 ? "these services" : "this service"}.
            Incoming telemetry will re-create {services.length > 1 ? "them" : "it"}.
          </DialogDescription>
        </DialogHeader>
        <div className="max-h-40 overflow-y-auto rounded-md border bg-muted/50 p-2">
          <ul className="space-y-1">
            {services.map((service) => (
              <li key={service} className="font-mono text-sm">{service}</li>
            ))}
          </ul>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onCancel}>Cancel</Button>
          <Button variant="destructive" onClick={onConfirm}>Delete</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
