# Changelog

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
