# Alert-rule evaluation state machine

The state machine is data — the source is short and is the best
reference. Read, in order:

- `backend/src/o11ylite/alert_rule/transitions.clj` — the `transitions`
  map itself (keyed `[mode [stored-state presence]]` → effect map) and
  the ns docstring; `step` is the pure generic engine.
- `backend/src/o11ylite/alert_rule/eval.clj` — `step` runs over
  `all-fps = (into (set (keys stored-by-fp)) present-fps)`; ungrouped
  rules inject `fingerprint/empty-fingerprint` (the absence bootstrap);
  `-max-instances-per-rule` = 500.
- `backend/src/o11ylite/alert_rule/instance_store.clj` — SQLite
  `alert_instances`, one row per `(rule_id, fingerprint)`.
- `backend/src/o11ylite/alert_rule/store.clj` — `update!` clears
  instances only when `alert_on` changes.

API-level semantics: `skills/o11ylite/docs/alert-rules.md`.

## Notification delivery

`eval.clj` POSTs a transition on the tick it happens. That alone is not
enough for Alertmanager, which resolves an alert it has not heard about
within `resolve_timeout` (5 minutes by default):

- `notify.clj` never sends a zero `endsAt`. A firing entry gets
  `endsAt = now + 4 x max(resend interval, rule eval interval)` (the
  horizon Prometheus uses); a resolved entry gets its resolve time.
- `resend.clj` runs every `:alert-resend-interval-ms`
  (`O11YLITE_ALERT_RESEND_INTERVAL_MS`, default 1 minute) and once at
  startup (`:run-on-startup?` on the scheduler job). It re-sends every
  firing instance of an enabled rule and every pending resolve.
- Firing alerts are read from `alert_instances`, so labels and
  `started_at` are identical on every send. Resolves are read from
  `alert_resolved_notifications`: the evaluation cycle records a resolve
  there, a re-fire deletes it, and the resend pass drops it once
  `resolved-retention-ms` (15 minutes) has passed. That table is a
  delivery ledger only — the state machine never reads it.

`started_at` is the start of the current firing episode: `eval.clj` sets
it on every transition into `:firing` and keeps the stored value only
while the instance stays firing. Absence rows survive a resolve, so
without that a re-fire would carry the previous episode's `startsAt`.

The mode asymmetry is deliberate: match resolves by deleting the
instance row, absence by keeping it in `:ok`. Do not unify them —
resolved-match history would need new transitions, exclusion from the
500 cap, and a retention sweep. And do not seed instances at rule
create/update time; the empty-fingerprint injection in `eval.clj`
handles the ungrouped case and an earlier seeding helper was removed.
