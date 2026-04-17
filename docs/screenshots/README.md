# Screenshots

This directory holds the images referenced from the top-level [README](../../README.md). The READMEs reference these filenames as placeholders — drop matching PNGs here and the main README will pick them up automatically.

The demo database used to capture these images is `Nextflow Runs Demo` in Evan's workspace, populated by the run matrix in [validation/demo/](../../validation/demo/). Re-populate with:

```sh
cd validation
# 10-run demo: 3 pipelines, 3 failure modes, ~15 min total
for run in \
    "main.nf" \
    "main.nf --fail true" \
    "demo/rnaseq/main.nf --samples 2 --sleep 8" \
    "demo/rnaseq/main.nf --samples 4 --sleep 10" \
    "demo/rnaseq/main.nf --samples 3 --sleep 10 --fail_at QUANT" \
    "demo/variants/main.nf --samples 2 --sleep 10" \
    "demo/variants/main.nf --samples 4 --sleep 12" \
    "demo/variants/main.nf --samples 2 --sleep 10 --fail_at CALL_VARIANTS" \
    "demo/rnaseq/main.nf --samples 6 --sleep 15" \
    "demo/variants/main.nf --samples 3 --sleep 12"; do
    NOTION_DATABASE_NAME='Nextflow Runs Demo' nextflow run $run
done
```

## Images needed

| Filename | What to capture | Recommended width |
|---|---|---|
| `dashboard.png` | The Dashboard tab with all 5 widgets visible. Capture on a paid-plan workspace so widget contents render. Scroll so the Status donut + Duration-by-Pipeline row and at least one trend line are in frame. | 1600px |
| `runs-database.png` | The default Table view of the _Nextflow Runs Demo_ database showing the 10 rows from the demo matrix. Status icons (✅ ❌ 🔵 ⚪) should be visible on the Run ID column. | 1600px |
| `chart-view.png` | The standalone _Runs by Status_ chart tab (the free-tier-compatible chart). This is the view a free-tier user sees without the Dashboard. | 1400px |
| `run-page.png` | A single run's page top-to-bottom: status callout → Overview table → Path code blocks → Progress bar → Per-process toggle. Any of the successful demo runs is fine. | 1200px |
| `run-page-failure.png` | A failed run's page, focused on the Errors section — ideally one where the three semantic icons (🧠 OOM / ⏰ timeout / 🛑 signalled / ❌ generic) are visible. Expand at least one toggle so the metadata table + stderr code block are in frame. | 1200px |
| `per-process-table.png` | Close-up crop of the _Per-process details_ toggle fully expanded: 3-column table with colored count chips (green/red/blue) and the _Avg duration_ column populated. | 900px |
| `path-copy-button.png` | Close-up of a path code block with Notion's hover-copy button visible (hover, then screenshot). Shows why paths live outside the Overview table. | 900px |

## Conventions

- **Format**: PNG; JPEG only for screenshots with lots of gradients.
- **Light mode** for the website-embedded gallery. Add a `-dark` suffix if you also capture dark-mode variants.
- **Crop** tightly to the content — strip the Notion left sidebar and account chrome.
- **Redact** any real credentials, integration secrets, or user avatars that happen to be in frame.

When adding new images, update this table and wire them into the main README if they show a new feature.
