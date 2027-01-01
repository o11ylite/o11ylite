import { describe, expect, it } from "vitest"

import docsMarkdown from "../../../docs/kubernetes-otel-setup.md?raw"
import {
  APPLICATION_SETUP_GUIDE_URL,
  OBI_SETUP_GUIDE_URL,
} from "./docs-links"

function headingAnchors(markdown: string): Set<string> {
  const anchors = new Set<string>()
  for (const line of markdown.split("\n")) {
    const match = /^#{1,6}\s+(.+?)\s*$/.exec(line)
    if (!match) continue
    const slug = match[1]
      .toLowerCase()
      .replace(/[^a-z0-9\s-]/g, "")
      .trim()
      .replace(/\s+/g, "-")
    anchors.add(slug)
  }
  return anchors
}

describe("docs links", () => {
  it("point to existing anchors in the Kubernetes OTel setup guide", () => {
    const anchors = headingAnchors(docsMarkdown)

    for (const url of [OBI_SETUP_GUIDE_URL, APPLICATION_SETUP_GUIDE_URL]) {
      expect(url).toMatch(
        /^https:\/\/github\.com\/o11ylite\/o11ylite\/blob\/main\/docs\/kubernetes-otel-setup\.md#/,
      )
      const anchor = new URL(url).hash.slice(1)
      expect(anchors.has(anchor)).toBe(true)
    }
  })
})
