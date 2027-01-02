import { useState } from "react"

export function useSelection<T extends { name: string }>(items: T[]) {
  const [selected, setSelected] = useState<Set<string>>(new Set())
  const itemNames = items.map((i) => i.name)
  const visibleSelectedCount = itemNames.reduce(
    (count, name) => (selected.has(name) ? count + 1 : count),
    0,
  )

  const toggle = (name: string) => {
    setSelected((prev) => {
      const next = new Set(prev)
      if (next.has(name)) next.delete(name)
      else next.add(name)
      return next
    })
  }

  const toggleAll = () => {
    setSelected((prev) => {
      const next = new Set(prev)
      const allVisibleSelected =
        itemNames.length > 0 && itemNames.every((name) => prev.has(name))
      for (const name of itemNames) {
        if (allVisibleSelected) next.delete(name)
        else next.add(name)
      }
      return next
    })
  }

  const clear = () => setSelected(new Set())

  const allSelected = itemNames.length > 0 && visibleSelectedCount === itemNames.length
  const someSelected = visibleSelectedCount > 0 && visibleSelectedCount < itemNames.length

  return { selected, toggle, toggleAll, clear, allSelected, someSelected }
}
