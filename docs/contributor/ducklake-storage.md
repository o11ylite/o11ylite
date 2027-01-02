# DuckLake storage

The source carries the rationale. Read, in order:

- `backend/src/o11ylite/store/ducklake.clj` — tiered compaction
  (`compaction-tiers`), `with-both-writers` lock ordering, the catalog
  jobs (checkpoint, snapshot cleanup, inlined-data flush), retention
  error isolation, and the
  header comment on why the small tier must stay a single unbounded
  pass (merge memory is O(files scanned)).
- `backend/src/o11ylite/store/ducklake_repair.clj` — temporary startup
  catalog integrity sweep (`repair-corrupt-data-files!`).
- `backend/src/o11ylite/components/duckdb_pool.clj` — one root
  connection, `.duplicate()` handles, writer pool size 1 per table.
- `backend/src/o11ylite/store/init.clj` and
  `components/core_config.clj` (`:metrics-partition-buckets`) —
  partition fan-out.

One fact the source does not state: there is deliberately NO
process-local schema cache. PR #169 deleted `:cache/events-schema`;
consumers call `schema/fetch-event-fields` directly. Do not reintroduce
one.

The startup sweep edits the DuckLake metadata catalog directly before
`ATTACH`. The bundled DuckLake extension has no remove-file function yet,
so it emulates a whole-file drop (data file row, per-file stats, table
stats, global column stats). It checks that the top-level data directory,
resolved table directories, and parent directories of repairable files are
available before touching metadata, aborts on filesystem I/O errors, and
recomputes table stats from remaining live files plus stored inlined rows
(DuckLake's `table_stats.record_count` is the gross total-ever-inserted count;
delete files are subtracted at read time). It is intentionally guarded to
DuckLake 1.x metadata and swallowed on failure; revisit it when DuckDB's
bundled DuckLake exposes `ducklake_remove_data_files` (upstream
`duckdb/ducklake#1927`) and then delete the manual catalog editing.
