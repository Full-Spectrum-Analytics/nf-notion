# nf-notion

Track [Nextflow](https://www.nextflow.io) workflow runs as live-updating pages in [Notion](https://www.notion.so).

**Audience.** Bench scientists, PIs, and team leads who want a glance-able, link-shareable view of pipeline runs without reading Nextflow logs. A single parent page in your Notion workspace becomes the hub; the plugin auto-creates a _Nextflow Runs_ database under it and writes one row per run.

**Design goals.**

- Minimal config: two lines in `nextflow.config` is the happy path.
- Never fail a workflow: every API call is wrapped; a broken Notion integration will only produce warnings in `.nextflow.log`.
- Chart-ready schema: the auto-created database has numeric properties for duration and task counts, so you can build Notion database views, timelines, and (on Business/Enterprise plans) dashboards with charts.
- No new dependencies: uses Nextflow's bundled HTTP and JSON.

## What you get

Every run creates a page with:

- A live **status callout** at the top (Running / Succeeded / Failed / Cancelled) with task progress and elapsed time.
- An **Overview** section: pipeline, revision, Nextflow version, launcher, work/output dirs, start time.
- A live **Progress** paragraph: submitted / succeeded / cached / failed counters.
- A collapsed **Per-process details** toggle (populated on completion) with succeeded / failed / cached counts per process — including subworkflow-qualified names like `GREETINGS:HELLO`.
- A collapsed **Command line** toggle.
- An optional **Configuration** toggle (opt-in via `includeConfig = true`).
- An **Errors** section (only appears on failure) with one copy-friendly code block per failed task: process name, exit code, work dir, and stderr tail — designed so a bench scientist can copy-paste the whole block to their bioinformatician.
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

## Dashboards (Business / Enterprise plans)

Notion dashboards require a paid workspace, but the auto-created database is chart-ready even without them — any numeric property can be summed, averaged, or plotted.

Once you have several runs recorded, in your _Nextflow Runs_ database:

1. Add a view → **Chart** → Bar → X: `Pipeline`, Y: `Duration (min)` (average) → _average run duration per pipeline_.
2. Add a view → **Chart** → Line → X: `Started` (month), Y: `Tasks failed` (sum) → _failure volume over time_.
3. Add a view → **Chart** → Donut → `Status` → _success / failure ratio_.
4. Add a view → **Board** → Group by `Pipeline` → Color by `Status` → _kanban of recent runs_.
5. Add a view → **Timeline** → Date: `Started` → _Gantt-style run history_.
6. Add a view → **Table** → Filter `Status` is `Failed` → sort `Started` desc → _recent failures at a glance_.

For dashboards specifically: create a new page with `/dashboard`, drop each chart in. Stakeholders get a single link.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| `403 forbidden` or `object_not_found` in logs | Parent page not shared with the integration. Go to the page → `⋯` → Connections → Add connections. |
| `401 unauthorized` | `token` wrong or expired. Re-copy from <https://www.notion.so/my-integrations>. |
| Database created with only the Name column | The plugin couldn't apply the schema. Check logs for the HTTP error; delete the database and re-run. |
| New plugin release references a property my existing database doesn't have | See [Upgrading an existing database](#upgrading-an-existing-database) — either switch `databaseName` for a fresh database, or add the property manually in Notion. |
| Updates fall behind during massive parallel runs | Notion's global 3 req/sec limit. Increase `updateInterval` to `30s`. |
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
