# Changelog

## Unreleased

### Added

- **Dashboard view** auto-created on the database with five widgets: Runs by Status (donut), Duration by Pipeline (stacked column), Run volume (weekly), Failed tasks (monthly), and Avg duration (weekly). Business/Enterprise workspaces render the widgets in-tab; free-tier workspaces still see the tab (the API accepts the create) but the contents are gated by Notion's plan rules.
- **Per-process details table** — replaces the previous flat bulleted list with a 3-column table (Process · Outcomes · Avg duration). Count chips are color-coded (green succeeded, red-bold failed, blue cached; zero counts fade to gray) so problems pop visually. Avg duration is computed from each task's `realtime` trace field, falling back to `duration`.
- **Errors section richer layout** — each failed task is now a collapsible toggle titled with a semantic icon (🧠 OOM likely / ⏰ timeout / 🛑 signalled / ❌ generic) plus the process name, exit code, and duration. Inside each toggle: a compact metadata table (Task · Attempt · Exit · Duration · Work dir) and the stderr code block. Collapsed by default so a 30-failure run doesn't drown the page.
- **Overview path code blocks** — Project / Work / Output dirs moved out of the Overview table into standalone `plain text` code blocks. This gives each path a hover "copy" button in the Notion UI (table cells don't support embedded code blocks).
- **Retry-with-backoff** in `DefaultNotionClient`: HTTP 429 (honouring `Retry-After`, capped at 60s), 502/503/504, and network `IOException`s are retried up to 3× with exponential backoff (500ms → 1s → 2s, capped at 10s) and ±50% jitter to avoid thundering-herd behavior when multiple runs share a token. Permanent failures (401/403/other 4xx) short-circuit as before.
- **`preferredChart` config key** (`status` | `duration`) to pick which standalone chart view is emitted alongside the database.
- **Demo validation pipelines** — `validation/demo/rnaseq/` and `validation/demo/variants/` each with subworkflows, tunable `--samples`, `--sleep`, `--fail_at` params for populating richer demonstration databases.

### Changed

- Standalone chart views reduced from two to one. The non-preferred breakdown already appears as a Dashboard widget on paid plans; avoiding the duplicate keeps the tab bar tidy for all users.
- `RunState.perProcess` value type changed from `int[3]` (succeeded/failed/cached) to `long[5]` (+ duration sum + sample count) to support the new per-process avg-duration column.
- `FailedTask` gained `taskName`, `attempt`, and `durationMillis` fields — all populated from the `TraceRecord` on failure capture.
- Nextflow version emoji in the Overview table changed from ⚡ to 🍏.

### Fixed

- `DefaultNotionClient` now retries transient network `IOException`s and 5xx responses instead of bubbling them through the fail-safe catch on the first hit. Previous behavior: log at `debug`, drop the live-update tick. New behavior: three retries with jitter, final reconciliation at `onFlowComplete` always wins.

### Documentation

- README gains a Screenshots section (see `docs/screenshots/README.md` for the capture matrix), an Error icon legend, and a Reliability & rate limits section covering retries + multi-user scaling.

## 0.1.0

Initial release.

- Tracks Nextflow workflow runs as pages in a Notion database
- Auto-creates a `Nextflow Runs` database as a child of a configured parent page on first use
- Live status callout (Running / Succeeded / Failed / Cancelled) with progress counts, elapsed time, ETA
- Overview section with pipeline name, version, revision, launcher, start time, work dir, output dir
- Per-process task breakdown, command line, and configuration available in collapsible toggles
- Error section with copy-friendly code blocks (one per failed task) — only appears on failure
- Numeric database properties (Duration, task counts) designed to support Notion database views, boards, timelines, and (on Business/Enterprise plans) dashboards with charts
- Auto-detects Seqera Platform integration — includes a bookmark link if Tower is enabled, otherwise silently omitted
- Throttled API updates to stay within Notion's 3 req/sec limit; fail-safe: plugin errors never fail a workflow
