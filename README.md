# nf-notion

Track [Nextflow](https://www.nextflow.io) workflow runs as live-updating pages in [Notion](https://www.notion.so).

**Audience.** Bench scientists, PIs, and team leads who want a glance-able, link-shareable view of pipeline runs without reading Nextflow logs. A single parent page in your Notion workspace becomes the hub; the plugin auto-creates a _Nextflow Runs_ database under it and writes one row per run.

**Design goals.**

- Minimal config: two lines in `nextflow.config` is the happy path.
- Never fail a workflow: every API call is wrapped; a broken Notion integration will only produce warnings in `.nextflow.log`.
- Chart-ready schema: the auto-created database has numeric properties for duration and task counts, so you can build Notion database views, timelines, and (on Business/Enterprise plans) a pre-wired Dashboard with trend widgets.
- Resilient under load: HTTP 429 rate-limits, 5xx server errors, and transient network failures are retried with exponential backoff and jitter (see [Reliability & rate limits](#reliability--rate-limits)).
- No new dependencies: uses Nextflow's bundled HTTP and JSON.

## Screenshots

<!-- Drop PNGs into docs/screenshots/ to replace the broken image links below.
     See docs/screenshots/README.md for the capture instructions + demo matrix. -->

| | |
|---|---|
| ![Runs database](docs/screenshots/runs-database.png) | ![Dashboard](docs/screenshots/dashboard.png) |
| *The `Nextflow Runs` database — one row per run, colored by status.* | *The auto-built Dashboard tab with 5 widgets (Business/Enterprise plans).* |
| ![Single-run page](docs/screenshots/run-page.png) | ![Errors section](docs/screenshots/run-page-failure.png) |
| *A single run page: status callout, Overview, copyable paths, live progress bar.* | *Errors section: one collapsible toggle per failed task with a semantic icon ([legend](#error-icon-legend)).* |

## What you get

Every run creates a page with:

- A live **status callout** at the top (Running / Succeeded / Failed / Cancelled) with task progress and elapsed time.
- An **Overview** table: pipeline, revision, Nextflow version, launcher, start time.
- **Path code blocks** for Project dir / Work dir / Output dir — rendered as plain-text `code` blocks (not table cells) so Notion surfaces its hover "copy" button on each path.
- A live **Progress** paragraph: a colored bar plus submitted / succeeded / cached / failed counters.
- A collapsed **Per-process details** toggle (populated on completion) rendered as a 3-column table with colored count chips (green/red/blue, zero counts fade to gray) and an _Avg duration_ column per process — including subworkflow-qualified names like `GREETINGS:HELLO`.

  ![Per-process table](docs/screenshots/per-process-table.png)
  <!-- TODO: close-up of the Per-process toggle expanded. -->

- A collapsed **Command line** toggle.
- An optional **Configuration** toggle (opt-in via `includeConfig = true`).
- An **Errors** section (only appears on failure): one collapsible toggle per failed task, titled with a semantic icon derived from the exit code (see the [Error icon legend](#error-icon-legend)). Each toggle contains a compact metadata table (task name, attempt, exit, duration, work dir) and a `shell` code block with the stderr tail — designed so a bench scientist can expand one, copy the contents, and paste to their bioinformatician.
- A **Seqera Platform** bookmark link (auto-detected; silently omitted if you don't use Tower).

## Requirements

- Nextflow ≥ 24.10
- A Notion workspace you can add an internal integration to
- A parent page in that workspace where the plugin can create the _Nextflow Runs_ database

## Setup (three steps)

### 1. Create a Notion integration

1. Go to <https://www.notion.so/my-integrations> → **+ New integration**.
2. Give it a name (e.g. _Nextflow Runs_). **Type:** Internal.
3. Copy the **Internal Integration Secret** (`ntn_…`) — this is your `NOTION_TOKEN`.

### 2. Share your parent page with the integration

1. Open the Notion page you want the _Nextflow Runs_ database to live under.
2. Top-right `⋯` menu → **Connections** → **Add connections** → pick the integration.
3. Grab the page ID from the URL: it's the 32-character hex string at the end (strip the hyphens if your link contains them — either form works).

### 3. Add two lines to `nextflow.config`

```groovy
plugins {
    id 'nf-notion@0.1.0'
}

notion {
    token      = secrets.NOTION_TOKEN
    parentPage = '<your-page-id>'
}
```

Then set the token once:

```sh
nextflow secrets set NOTION_TOKEN
# paste the ntn_... value; not echoed
```

That's it. Run your pipeline and a new row will appear in _Nextflow Runs_ within a few seconds.

## Configuration reference

All fields under `notion { }` are optional unless noted.

| Key              | Type     | Default         | Notes |
|------------------|----------|-----------------|-------|
| `enabled`        | bool     | `true`          | Set `false` to disable without removing the block |
| `token`          | string   | **required**    | Integration secret (`ntn_…`). Prefer `secrets.NOTION_TOKEN` |
| `parentPage`     | string   | —               | Page ID under which the database is auto-created. Mutually exclusive with `databaseId` |
| `databaseId`     | string   | —               | Existing database to write into. Mutually exclusive with `parentPage` |
| `databaseName`   | string   | `Nextflow Runs` | Database title used when auto-creating |
| `updateInterval` | duration | `15s`           | Throttle for live callout / progress updates (Notion API limit is 3 req/sec) |
| `preferredChart` | string   | `status`        | Which standalone chart view to emit alongside the database — `status` (donut-ish) or `duration` (stacked column). Both breakdowns appear as widgets inside the Dashboard on paid plans. |
| `connectTimeout` | duration | `5s`            | HTTP connect timeout |
| `readTimeout`    | duration | `30s`           | HTTP read timeout |
| `stderrLines`    | int      | `50`            | Lines of stderr tail kept per failed task in the Errors section |
| `maxErrors`      | int      | `10`            | Cap on error code blocks per run (summary paragraph replaces the rest) |
| `includeConfig`  | bool     | `false`         | Opt-in: include a _Configuration_ toggle with the resolved config |
| `dryRun`         | bool     | `false`         | Log payloads instead of calling the Notion API — handy for local debugging |

## Database schema

When the plugin auto-creates the _Nextflow Runs_ database (or the one you named via `databaseName`), it provisions the following properties. Each one is chart- and filter-ready:

| Property          | Type       | Notes |
|-------------------|------------|-------|
| `Run ID`          | title      | `workflow.runName` (e.g. `hungry_bhaskara`). Pinned as leftmost column by Notion |
| `Pipeline`        | select     | From `workflow.manifest.name` or repository. Filterable/groupable |
| `Revision`        | rich_text  | Short commit hash (first 7 chars) or branch name |
| `Status`          | select     | `Running` (blue) / `Succeeded` (green) / `Failed` (red) / `Cancelled` (gray) |
| `Started`         | date       | Run start, ISO-8601 with timezone offset |
| `Ended`           | date       | Run end, set on `onFlowComplete` |
| `Duration (min)`  | number     | Integer minutes — chartable |
| `Tasks total`     | number     | |
| `Tasks succeeded` | number     | |
| `Tasks failed`    | number     | |
| `Tasks cached`    | number     | |
| `Launch user`     | rich_text  | `workflow.userName` |

The page icon is also set to match the terminal status emoji, so the database's default table view doubles as a status-at-a-glance dashboard.

### Upgrading an existing database

Plugin upgrades that add new properties (e.g. `Ended` in a post-0.1.0 release) **do not mutate your existing database** — the plugin never alters a schema it didn't create, to avoid surprising users who've customised their database in Notion.

Your options when a new column is added:

- **Cleanest** — rename via `databaseName = 'Nextflow Runs v2'` (or similar). The plugin creates a fresh database on the next run; your old one is preserved but goes stale. Recommended during plugin development.
- **In-place** — add the property manually in the Notion UI with the exact name and type from the schema table above. The plugin writes to it blindly on subsequent runs; older rows will just show empty cells for the new column.
- **Destroy and recreate** — delete the existing database (or move it to trash). The plugin recreates it from scratch on the next run. You lose historical run rows.

## Multi-team recipes

Teams typically want to isolate their runs. The plugin writes to whichever database you point it at, so there's no new code — just a config pattern.

### Recipe 1 — one shared database, filter by pipeline

Simplest option: everyone uses the same `parentPage`. The auto-created `Pipeline` select property lets each team filter to their own pipelines using a Notion view.

```groovy
notion {
    token      = secrets.NOTION_TOKEN
    parentPage = 'shared-page-id'
}
```

### Recipe 2 — one database per team (profiles)

Each team has its own parent page; pick with `-profile`.

```groovy
profiles {
    genomics {
        notion.parentPage = 'genomics-page-id'
    }
    proteomics {
        notion.parentPage = 'proteomics-page-id'
    }
}

notion {
    token = secrets.NOTION_TOKEN
}
```

Run with `nextflow run ... -profile genomics`.

### Recipe 3 — one database per pipeline

Bake the parent page into the pipeline repo's `nextflow.config`. Different repos → different parent pages → different databases.

### Recipe 4 — one database per user

Set `NOTION_PARENT_PAGE` per user and read it from env:

```groovy
notion {
    token      = secrets.NOTION_TOKEN
    parentPage = System.getenv('NOTION_PARENT_PAGE')
}
```

## Error icon legend

Failed-task toggles in the **Errors** section are titled with a semantic icon picked from the task's exit code. The icons map to conventions bench scientists and sysadmins already recognise:

| Icon | Exit code | Usually means |
|:---:|:---:|---|
| 🧠 | `137` | SIGKILL from the OOM killer — the container/job ran out of memory |
| ⏰ | `124` | GNU coreutils `timeout` default — the task exceeded its wall-time limit |
| 🛑 | `143` | SIGTERM — often scheduler-initiated cancel (Slurm preemption, k8s eviction, etc.) |
| ❌ | anything else or missing | Generic failure — consult the stderr code block inside the toggle |

The icon is cosmetic: the full exit code is always shown in the toggle title (e.g. `🧠 QUANT · exit 137 · 1m 30s`), so you never have to memorise the legend.

Wire a new code → icon mapping by editing [`errorIconFor`](src/main/groovy/nextflow/notion/NotionPageBuilder.groovy) — the function is pure and covered by a parametrised spec.

## Dashboards (Business / Enterprise plans)

![Dashboard tab](docs/screenshots/dashboard.png)
<!-- TODO: capture Dashboard tab from a paid workspace; see docs/screenshots/README.md -->

On paid workspaces the plugin also creates a top-level **Dashboard** view on the database with five widgets wired up against the run schema:

1. **Runs by Status** — donut, count grouped by `Status`.
2. **Duration by Pipeline** — column, avg `Duration (min)` per `Pipeline`, stacked by `Status`.
3. **Run volume (weekly)** — column, weekly count of runs grouped by `Started`, stacked by `Status`.
4. **Failed tasks (monthly)** — line, monthly sum of `Tasks failed` over `Started`.
5. **Avg duration (weekly)** — line, weekly average of `Duration (min)` over `Started`.

**Free-tier workspaces** observe: the Dashboard tab still appears alongside the other views (the Notion API creates it regardless of plan), but widget contents aren't rendered in the UI until the workspace is upgraded. To avoid duplicating the same information across tabs, on all plans the plugin emits **only one standalone chart** — `Runs by Status` by default. Switch to the duration breakdown with:

```groovy
notion {
    preferredChart = 'duration'   // or 'status' (default)
}
```

![Standalone chart view](docs/screenshots/chart-view.png)
<!-- TODO: capture the Runs by Status chart tab. -->

The standalone **Timeline** and **Calendar** views created alongside the database work on every plan.

## Reliability & rate limits

Notion enforces **3 requests/second per integration token**. The plugin stays comfortably under that on a single run (≈0.13 req/sec at the default `updateInterval = 15s`), and it transparently retries transient failures so you don't have to.

**Retry policy** (see [`DefaultNotionClient`](src/main/groovy/nextflow/notion/DefaultNotionClient.groovy)):

| Trigger | Retry? | Backoff |
|---|---|---|
| `HTTP 429 Too Many Requests` | yes, up to 3× | Honours `Retry-After` (capped at 60s), + jitter |
| `HTTP 502 / 503 / 504` | yes, up to 3× | Same as above; falls back to exponential if no `Retry-After` |
| `IOException` (connection reset, DNS, read timeout) | yes, up to 3× | Exponential: 500ms → 1s → 2s (capped 10s) + ±50% jitter |
| `HTTP 401 / 403` | no — short-circuits | The plugin flips a permanent-fail latch and stops retrying for this run |
| `HTTP 404` | no | Usually a configuration bug (wrong `parentPage` / `databaseId`) — one warn log and move on |
| Other 4xx | no | One warn log and move on |

Retries happen inside the API client, so lifecycle code (`onFlowComplete`, live updates, etc.) never has to think about it. A retry that eventually gives up surfaces as a single `WARN nf-notion: <method> <path> giving up after 3 retries — <reason>` line and the plugin continues with subsequent calls.

**Running in parallel.** Multiple concurrent Nextflow runs can safely point at the same Notion database:

- Every run gets its own page + block IDs; no cross-run mutable state.
- Each run's PATCH calls target only blocks it owns — no locking required.
- Shared-token setups scale: each run averages ~0.13 req/sec, so ten concurrent runs sit at ~1.3 req/sec (under the 3/sec cap). Contention beyond that is absorbed by the retry policy above.

One caveat: on the **very first run** for a new database, if two Nextflow processes hit the plugin within ~1 second of each other and the database doesn't exist yet, both will POST `/databases` and you'll end up with two identical-named databases. Mitigation: bootstrap the database with a single run, then pin `databaseId = '<id>'` in everyone's config — or just let one team member's run finish before others start.

For strongest isolation under heavy shared use, give each user their own integration token. Each token has its own 3 req/sec bucket.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| `403 forbidden` or `object_not_found` in logs | Parent page not shared with the integration. Go to the page → `⋯` → Connections → Add connections. |
| `401 unauthorized` | `token` wrong or expired. Re-copy from <https://www.notion.so/my-integrations>. |
| Database created with only the Name column | The plugin couldn't apply the schema. Check logs for the HTTP error; delete the database and re-run. |
| New plugin release references a property my existing database doesn't have | See [Upgrading an existing database](#upgrading-an-existing-database) — either switch `databaseName` for a fresh database, or add the property manually in Notion. |
| Updates fall behind during massive parallel runs | Notion's global 3 req/sec limit. The client retries transient failures automatically (see [Reliability & rate limits](#reliability--rate-limits)); if you still hit the ceiling, increase `updateInterval` to `30s` or issue each user their own integration token. |
| `nf-notion: <method> <path> giving up after 3 retries` | A 429 / 5xx / network error persisted past three retries. The specific row may have missed a live-update tick but the final state is reconciled at `onFlowComplete`. |
| No page created at all | Check `.nextflow.log` for `nf-notion:` lines — all failures are logged, never thrown. |

## Build and development

This project uses the modern [`io.nextflow.nextflow-plugin`](https://github.com/nextflow-io/gradle-plugin) Gradle plugin. Standard targets via the `Makefile`:

```sh
make assemble     # build the plugin zip
make test         # run Spock tests
make install      # install into ~/.nextflow/plugins for local testing
make clean
```

Commands are expected to run inside a mamba env (`mamba create -n nf-notion -c bioconda nextflow`).

## License

Apache 2.0. See [LICENSE](LICENSE).
