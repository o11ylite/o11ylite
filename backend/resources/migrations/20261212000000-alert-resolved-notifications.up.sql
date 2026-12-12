-- Resolved alert notifications awaiting re-delivery to Alertmanager.
-- A resolve is re-sent on every resend pass until its retention window
-- passes, so one lost POST cannot leave the alert firing in Alertmanager.
-- One row per (rule_id, fingerprint): written on a resolve transition,
-- removed on re-fire, on rule delete (cascade) and once the window passes.
CREATE TABLE IF NOT EXISTS alert_resolved_notifications (
  rule_id      TEXT NOT NULL REFERENCES alert_rules(id) ON DELETE CASCADE,
  fingerprint  TEXT NOT NULL,            -- hash of canonical group-by pairs; '' for no group-by
  labels       TEXT NOT NULL,            -- JSON object of group-by column -> value
  value        TEXT,                     -- JSON of the instance's last value (value annotation)

  started_at   INTEGER,                  -- epoch ms, when firing began (Alertmanager startsAt)
  resolved_at  INTEGER NOT NULL,         -- epoch ms, when it resolved (Alertmanager endsAt)

  PRIMARY KEY (rule_id, fingerprint)
);
