---
name: o11ylite-release
description: Cut and publish an O11yLite release through Buildkite
---

# Release O11yLite

Releases are cut from `main` by the Buildkite pipeline `o11ylite-ci` (org `zhming0`). Each main build runs the backend, frontend, and chart jobs, then waits at a manual `:rocket: Release` block.

## Cut the release

1. Open the latest passing `main` build at https://buildkite.com/zhming0/o11ylite-ci. Note its commit; the release tags that commit.
2. Check the changes since the last release in that build's commit. If any requires an install or configuration change, make sure `UPGRADING.md` at that commit has a section for it under `## Unreleased`. If the guide needs a correction, merge it, wait for a newer passing `main` build that includes it, and release that build instead.
3. Unblock `:rocket: Release` (UI, API, or Buildkite MCP: `list_builds` → `list_jobs` → `unblock_job`). Unblocking runs the pipeline upload step for `.buildkite/pipeline.release.yml`.
4. Wait for all four release steps to pass:
   - `Calculate version` — CalVer `YYYY.M.D-1HHMMSS` in UTC; the leading `1` keeps the time from having leading zeros. Stored as `release-version` meta-data.
   - `Build & Push` — multi-arch image to `ghcr.io/o11ylite/o11ylite:<version>` and `:latest`. Takes about 10 minutes.
   - `Create GitHub release` — tags the build commit, pushes the tag, creates the release with generated notes and a link to `UPGRADING.md`.
   - `Package & Push Chart` — stamps the version into `chart/o11ylite/Chart.yaml`, pushes `oci://ghcr.io/o11ylite/charts/o11ylite:<version>`.
5. Get the version from the `Calculate version` log (`Version: ...`) or the new GitHub release.
6. If `UPGRADING.md` at the tagged commit has an `## Unreleased` section, rename that heading to `## <version>` and open a PR on `main`. Version only the entries included in that release; leave any newer entries under `## Unreleased`. Merge it before the next release. The release note links to the change heading, so the tag's copy still works.

The release pipeline commits nothing, so `main` does not change during the release. Do not tag or create the GitHub release by hand; the pipeline owns both. The version heading is the separate follow-up PR above.

## Write the release note

The pipeline writes the base note: the generated change list, the upgrading guide link, the Docker image, and the full-changelog link. Keep the generated list and full-changelog link.

Write highlights about the release, not its pull requests. Add a bullet when the release:

- adds a capability or changes behavior users will reach for;
- fixes several things in one area — name the area, not each fix.

Breaking changes and their migration steps live in `UPGRADING.md`. A breaking change always gets an `[!IMPORTANT]` block in the release note that says what to do and links to its `UPGRADING.md` section at the release tag. The base note also links to `UPGRADING.md` as a whole.

Skip highlights when the release only has refactors, CI, docs, or routine dependency bumps. A single small fix is not a highlight, however visible: it is already in `## What's Changed`.

Each bullet is one line: an emoji and the user-visible result, with no adjectives, no "now you can", and no PR title. One or two bullets is normal; three is the maximum.

Put the highlight at the top of the note, above `## What's Changed`, as a GitHub alert:

> [!NOTE]
> **✨ Highlights**
> - 📈 Added histogram quantile and rate queries.
> - 🛠️ Stability fixes for DuckLake retention and corrupt-file recovery.

Use `[!IMPORTANT]` instead for a breaking change:

> [!IMPORTANT]
> **⚠️ Breaking**
> - 🔐 `O11YLITE_OLD_SETTING` is removed; use `O11YLITE_NEW_SETTING` instead. [Upgrade guide](https://github.com/o11ylite/o11ylite/blob/<version>/UPGRADING.md#change-heading)

To prepend it to the pipeline's note:

```bash
VERSION=<version>
gh release view "$VERSION" --repo o11ylite/o11ylite --json body --jq .body > base-notes.md
{
  cat <<'EOF'
> [!NOTE]
> **✨ Highlights**
> - ...
EOF
  echo
  cat base-notes.md
} > notes.md
gh release edit "$VERSION" --repo o11ylite/o11ylite --notes-file notes.md
```

Do not add any other prose above the generated note.

## Verify

```bash
gh release view <version> --repo o11ylite/o11ylite
docker manifest inspect ghcr.io/o11ylite/o11ylite:<version>
helm show chart oci://ghcr.io/o11ylite/charts/o11ylite --version <version>
```

Report the release URL. If a step fails, read that job's log before retrying; a retry reuses the same version.
