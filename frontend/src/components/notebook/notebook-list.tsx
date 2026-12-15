import { Link, router } from "@inertiajs/react"
import { Pencil, Trash2 } from "lucide-react"

import { Button } from "@/components/ui/button"
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table"
import { formatRelativeTime, useNow } from "@/lib/datetime"
import type { Notebook } from "@/types"

function handleDelete(id: string, name: string) {
  if (!confirm(`Delete notebook "${name}"?`)) return
  router.delete(`/notebooks/${id}`)
}

export function NotebookList({ notebooks }: { notebooks: Notebook[] }) {
  const now = useNow(60_000)

  return (
    <div className="rounded-md border">
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>Name</TableHead>
            <TableHead className="w-[80px]">Cells</TableHead>
            <TableHead className="w-[120px]">Updated</TableHead>
            <TableHead className="w-[80px]" />
          </TableRow>
        </TableHeader>
        <TableBody>
          {notebooks.map((nb) => (
            <TableRow key={nb.id}>
              <TableCell>
                <Link
                  href={`/notebooks/${nb.id}`}
                  className="block hover:underline"
                >
                  <span className="font-medium">{nb.name}</span>
                  {nb.description && (
                    <p className="text-xs text-muted-foreground truncate max-w-[400px]">
                      {nb.description}
                    </p>
                  )}
                </Link>
              </TableCell>
              <TableCell className="text-muted-foreground text-sm">
                {nb.cell_count ?? 0}
              </TableCell>
              <TableCell className="text-muted-foreground text-sm">
                {formatRelativeTime(nb.updated_at, now)}
              </TableCell>
              <TableCell>
                <div className="flex items-center gap-1">
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    render={<Link href={`/notebooks/${nb.id}/edit`} />}
                  >
                    <Pencil size={14} />
                  </Button>
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    onClick={() => handleDelete(nb.id, nb.name)}
                  >
                    <Trash2 size={14} />
                  </Button>
                </div>
              </TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  )
}
