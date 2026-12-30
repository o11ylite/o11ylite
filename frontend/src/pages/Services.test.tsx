import { render, screen, waitFor } from "@testing-library/react"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { http, HttpResponse } from "msw"
import { setupServer } from "msw/node"
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest"
import * as React from "react"

import type { Service } from "@/types"

const mockServices: Service[] = [
  {
    name: "edge",
    first_seen_at: 1700000000000,
    updated_at: 1700000000000,
    last_seen_at: Date.now() - 10_000,
  },
  {
    name: "orders-api",
    first_seen_at: 1700000001000,
    updated_at: 1700000001000,
    last_seen_at: null,
  },
]

const server = setupServer(
  http.get("/api/services", () => HttpResponse.json(mockServices)),
)

beforeAll(() => server.listen())
afterEach(() => {
  server.resetHandlers()
  window.localStorage.clear()
})
afterAll(() => server.close())

vi.mock("@inertiajs/react", () => ({
  usePage: () => ({ url: "/services", props: {} }),
  router: {
    push: vi.fn(),
    on: vi.fn(),
  },
  Link: ({ children, href }: { children: React.ReactNode; href: string }) =>
    React.createElement("a", { href }, children),
}))

const { default: Services } = await import("./Services")

function renderServices() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  })
  return render(
    <QueryClientProvider client={queryClient}>
      <Services />
    </QueryClientProvider>,
  )
}

describe("Services page", () => {
  it("lists discovered services with links to their detail pages", async () => {
    renderServices()

    expect(await screen.findByRole("link", { name: "edge" })).toHaveAttribute(
      "href",
      "/services/edge",
    )
    expect(screen.getByRole("link", { name: "orders-api" })).toHaveAttribute(
      "href",
      "/services/orders-api",
    )
  })

  it("shows an empty state when no services have been discovered", async () => {
    server.use(http.get("/api/services", () => HttpResponse.json([])))
    renderServices()

    await waitFor(() => {
      expect(screen.getByText(/no services discovered yet/i)).toBeInTheDocument()
    })
  })

  it("shows an error when the services request fails", async () => {
    server.use(
      http.get("/api/services", () =>
        HttpResponse.json({ error: "boom" }, { status: 500 }),
      ),
    )
    renderServices()

    expect(await screen.findByText("Failed to fetch services")).toBeInTheDocument()
  })
})
