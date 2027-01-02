import { Fragment, type ReactNode, useEffect, useRef } from "react"
import { Link } from "@inertiajs/react"
import { PanelRightIcon } from "lucide-react"

import { useLocalStorage } from "@/hooks/use-local-storage"
import { AppSidebar } from "@/components/app-sidebar"
import { TimeRangeSelector } from "@/components/time-range-selector"
import { Button } from "@/components/ui/button"
import { CollapsiblePanel } from "@/components/collapsible-panel"
import { Separator } from "@/components/ui/separator"
import { Toaster } from "@/components/ui/sonner"
import {
  SidebarInset,
  SidebarProvider,
  SidebarTrigger,
} from "@/components/ui/sidebar"
import {
  Breadcrumb,
  BreadcrumbItem,
  BreadcrumbLink,
  BreadcrumbList,
  BreadcrumbPage,
  BreadcrumbSeparator,
} from "@/components/ui/breadcrumb"

type BreadcrumbEntry = { label: string; href?: string }

export default function ApplicationLayout({
  children,
  title,
  showTimeRange = false,
  liveRefresh = false,
  rightPanel,
  fillViewport = false,
}: {
  children: ReactNode
  title?: string | BreadcrumbEntry[]
  showTimeRange?: boolean
  /** Whether the page polls data in live mode (shows the Live toggle). */
  liveRefresh?: boolean
  rightPanel?: ReactNode
  fillViewport?: boolean
}) {
  const [rightPanelOpen, setRightPanelOpen] = useLocalStorage(
    "right_panel_open",
    false
  )

  // A panel that appears on demand (e.g. a span selected on the trace page)
  // should pop open even if the user had previously collapsed the panel.
  const hadRightPanel = useRef(!!rightPanel)
  useEffect(() => {
    const appearing = !!rightPanel && !hadRightPanel.current
    hadRightPanel.current = !!rightPanel
    if (appearing && !rightPanelOpen) {
      setRightPanelOpen(true)
    }
  }, [rightPanel, rightPanelOpen, setRightPanelOpen])

  const rightPanelTrigger = rightPanel && (
    <>
      <Separator orientation="vertical" className="h-4" />
      <Button
        variant="ghost"
        size="icon"
        onClick={() => setRightPanelOpen((open) => !open)}
      >
        <PanelRightIcon />
        <span className="sr-only">Toggle Right Panel</span>
      </Button>
    </>
  )

  return (
    <SidebarProvider>
      <AppSidebar />
      <SidebarInset
        className={fillViewport ? "min-w-0 h-svh overflow-hidden" : "min-w-0"}
      >
        <header className="flex h-16 shrink-0 items-center gap-2 border-b px-4">
          <SidebarTrigger className="-ml-1" />
          <Separator orientation="vertical" className="mr-2 h-4" />
          <Breadcrumb className="min-w-0 flex-1 overflow-hidden">
            <BreadcrumbList className="min-w-0 flex-nowrap">
              {typeof title === "string" || title === undefined ? (
                <BreadcrumbItem className="min-w-0">
                  <BreadcrumbPage
                    className="truncate font-semibold"
                    title={typeof title === "string" ? title : undefined}
                  >
                    {title ?? "Home"}
                  </BreadcrumbPage>
                </BreadcrumbItem>
              ) : (
                title.map((entry, i) => {
                  const isLast = i === title.length - 1
                  return (
                    <Fragment key={i}>
                      {i > 0 && <BreadcrumbSeparator />}
                      <BreadcrumbItem className={isLast ? "min-w-0" : "shrink-0"}>
                        {isLast ? (
                          <BreadcrumbPage
                            className="truncate font-semibold"
                            title={entry.label}
                          >
                            {entry.label}
                          </BreadcrumbPage>
                        ) : (
                          <BreadcrumbLink render={<Link href={entry.href} />}>
                            {entry.label}
                          </BreadcrumbLink>
                        )}
                      </BreadcrumbItem>
                    </Fragment>
                  )
                })
              )}
            </BreadcrumbList>
          </Breadcrumb>
          <div className="ml-auto flex h-full shrink-0 items-center gap-2">
            {showTimeRange && (
              <TimeRangeSelector showLiveToggle={liveRefresh} />
            )}
            {rightPanelTrigger}
          </div>
        </header>
        <div
          className={
            fillViewport
              ? "flex min-h-0 flex-1 items-stretch overflow-hidden"
              : "flex flex-1 items-start"
          }
        >
          <main className="flex min-h-[600px] min-w-0 flex-1 flex-col gap-4 p-4 [&>*]:flex-1">
            {children}
          </main>
          {rightPanel && (
            <CollapsiblePanel
              open={rightPanelOpen}
              width="20rem"
              className="sticky top-0 max-h-[calc(100vh)] overflow-y-auto border-l bg-background"
            >
              {rightPanel}
            </CollapsiblePanel>
          )}
        </div>
      </SidebarInset>
      <Toaster />
    </SidebarProvider>
  )
}
