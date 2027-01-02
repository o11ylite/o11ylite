# Implementation pitfalls

Stack-specific traps that are likely to recur. Each entry names the file
that owns the behaviour.

## Closed query schemas reject unregistered keys

Most query schemas in `store/{events,metrics}/query_schema.clj` are
`[:map {:closed true}]`: an unregistered frontend key 400s with
`disallowed key`. Render-only persistent state must be registered
`[:optional true]` in the closed map AND added to `Visualization` in
`frontend/src/types/index.ts` (cf. `hidden_metrics`).

## Frontend traps

- Root `frontend/tsconfig.json` sets `"files": []` (project references),
  so plain `tsc --noEmit` checks nothing. Always `npx tsc -b --noEmit`
  from `frontend/`.
- Inertia re-mounts the layout per visit, so uncontrolled toggle state
  resets on navigation. Persist with `@/hooks/use-local-storage`
  (`useLocalStorage`), key `o11ylite.<surface>.<thing>` (cf.
  `components/ui/sidebar.tsx`).
- Attribute field grouping: import `groupAttributeFields` from
  `frontend/src/lib/group-fields.ts`; do not reimplement.

## Metrics integration tests and time

Derive fixture `:time-ns` and query `:time_range` from one `bucket-time`
(see `backend/test/o11ylite/integration/api/metric_query_test.clj`).
Hardcoded epochs silently return empty series.

## Histogram boundaries with a leading zero

OBI defaults explicit bucket boundaries to start at `0`, while the stable OTel
HTTP semantic conventions and the Java agent omit it (OTLP allows either).
For non-negative measurements a leading zero only splits off an empty or
near-empty first bucket. `store/metrics/histogram.clj` canonicalizes
boundaries by dropping a leading zero, and `normalize-counts` merges the
first two buckets. Each point carries its own explicit bounds from parsing;
ingest requires finite strictly increasing bounds and validates bounds/count
structure and boundary compatibility, rejects incompatible points through
partial success with bounded diagnostics, and normalizes accepted bucket
counts to canonical layout before temporality so normalizer state and stored
rows always share one layout. Metadata stores canonical boundaries; legacy
stored leading-zero layouts are not supported. Cumulative histograms retain
the original leading-zero counts as a reset-detection hint, because a restart
can lower the split zero bucket while increasing the merged canonical bucket.
Do not compare raw boundary vectors with `=`.

## API error conventions

A missing or unknown field is a validation error — return 400 and let
the frontend render it via `ResultsError`
(`components/results/results-error.tsx`). Do not introduce HTTP 200 +
embedded `data.error` "soft error" responses for validation-class
failures.

## Migrations

Migrations ship tables and indexes only. No data backfills for state the
runtime repopulates (`alert_instances` rows re-mint every eval tick);
backfill only durable, unrecoverable state.

## Renovate Java bumps

Renovate raises only the Dockerfile runtime stage
(`eclipse-temurin:N-jre-noble`); the build stage is a different image it
cannot pair, so a runtime-only bump desyncs build/runtime majors and
reddens CI. Merge a coordinated sibling PR bumping `mise.toml`,
both Dockerfile stages, and the `DEVELOPMENT.md` Java reference, then
close Renovate's PR as superseded.
