/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package nextflow.notion

import groovy.transform.CompileStatic

/**
 * Pure functions that build Notion API JSON payloads (as nested Maps/Lists).
 *
 * All methods are side-effect free and fully unit-testable. Keeping I/O out of
 * this class means we can exercise the exact JSON shape we'll send to Notion
 * without mocking an HTTP client.
 *
 * <h3>Notion API limits honoured here</h3>
 * <ul>
 *   <li>rich_text content objects cap at 2000 characters — see {@link #splitRichText(String)}.</li>
 *   <li>block create/append requests cap at 100 children — see {@link #chunkBlocks(List)}.</li>
 * </ul>
 */
@CompileStatic
class NotionPageBuilder {

    static final int RICH_TEXT_MAX = 2000
    static final int BLOCKS_PER_REQUEST = 100

    /** Desired column order for the default table view. Title ("Run ID") is always first. */
    static final List<String> COLUMN_ORDER = [
        'Run ID', 'Pipeline', 'Revision', 'Status', 'Started', 'Ended',
        'Duration (min)', 'Tasks total', 'Tasks succeeded', 'Tasks failed',
        'Tasks cached', 'Launch user'
    ].asImmutable()

    // ─── database schema ──────────────────────────────────────────────────

    /**
     * Body for {@code POST /databases} to create the "Nextflow Runs" database
     * as a child of {@code parentPageId}. The schema is intentionally chart-friendly:
     * numeric duration + task counts so users can build dashboards on top.
     *
     * <p>Property order matters — Notion's default table view displays columns in
     * the order they appear in the schema. The title property ("Run ID") is always
     * pinned as the leftmost column by Notion; all remaining properties follow the
     * insertion order defined here.</p>
     *
     * <p>Under Notion API {@code 2025-09-03}+ the schema fields (properties + title)
     * live inside an {@code initial_data_source} wrapper because every database now
     * owns one or more <em>data sources</em>. This call creates a database with a
     * single initial data source — the user can later add more views (which Notion
     * materialises as additional data sources) without breaking the plugin because
     * we re-resolve the data source ID on every run start.</p>
     */
    static Map buildDatabaseSchema(String name, String parentPageId) {
        // LinkedHashMap preserves insertion order → Notion column order.
        def props = new LinkedHashMap<String, Object>()
        // Run ID is the title (always first column in Notion table views)
        props['Run ID']           = [title: [:]]
        props['Pipeline']         = [select: [:]]
        props['Revision']         = [rich_text: [:]]
        props['Status']           = [select: [options: [
            [name: 'Running',   color: 'blue'],
            [name: 'Succeeded', color: 'green'],
            [name: 'Failed',    color: 'red'],
            [name: 'Cancelled', color: 'gray']
        ]]]
        props['Started']          = [date: [:]]
        props['Ended']            = [date: [:]]
        props['Duration (min)']   = [number: [format: 'number']]
        props['Tasks total']      = [number: [format: 'number']]
        props['Tasks succeeded']  = [number: [format: 'number']]
        props['Tasks failed']     = [number: [format: 'number']]
        props['Tasks cached']     = [number: [format: 'number']]
        props['Launch user']      = [rich_text: [:]]

        return [
            parent             : [type: 'page_id', page_id: parentPageId],
            title              : [[type: 'text', text: [content: name]]],
            initial_data_source: [properties: props]
        ]
    }

    // ─── initial page ─────────────────────────────────────────────────────

    /**
     * Body for {@code POST /pages} creating a new database row for this run.
     *
     * <p>Under Notion API {@code 2025-09-03}+ the parent must identify a
     * <em>data source</em>, not a database — databases now own 1..N data sources
     * (one per "table view" created in the UI) and {@code database_id} parents
     * return HTTP 400 once a second data source exists. The caller is responsible
     * for resolving the correct data source ID via
     * {@link NotionDatabaseManager#resolveDataSourceId}.</p>
     *
     * The caller must follow up with {@code GET /blocks/{page_id}/children} to
     * harvest the status-callout and progress-paragraph block IDs — the create
     * response does not include child IDs.
     */
    static Map buildInitialPagePayload(String dataSourceId, RunInfo info, boolean includeConfig) {
        return [
            parent    : [type: 'data_source_id', data_source_id: dataSourceId],
            icon      : buildStatusIcon(RunStatus.RUNNING),
            properties: buildInitialProperties(info),
            children  : buildInitialChildren(info, includeConfig)
        ]
    }

    /**
     * Body for {@code PATCH /pages/{page_id}} that swaps the page icon only.
     * Notion database views show the page icon next to the title, so updating
     * the icon on terminal transition turns the whole database into a
     * status-at-a-glance dashboard.
     */
    static Map buildPageIconUpdate(RunStatus status) {
        return [icon: buildStatusIcon(status)]
    }

    private static Map buildStatusIcon(RunStatus status) {
        return [type: 'emoji', emoji: status.emoji]
    }

    /** Notion rejects commas in select option names — replace with spaces. */
    static String sanitizeSelectName(String name) {
        if (!name) return null
        return name.replace(',', ' ')
    }

    private static Map buildInitialProperties(RunInfo info) {
        def props = [:] as Map<String, Object>
        // "Run ID" is the title property — Notion requires exactly one per database
        props['Run ID'] = [title: [[type: 'text', text: [content: (info.runName ?: '-').toString()]]]]
        props['Status'] = [select: [name: RunStatus.RUNNING.label]]
        if (info.pipelineName) {
            props['Pipeline'] = [select: [name: sanitizeSelectName(info.pipelineName)]]
        }
        if (info.revision) {
            props['Revision'] = [rich_text: splitRichText(info.revision)]
        }
        if (info.startIso) {
            props['Started'] = [date: [start: info.startIso]]
        }
        if (info.launchUser) {
            props['Launch user'] = [rich_text: splitRichText(info.launchUser)]
        }
        return props
    }

    private static List<Map> buildInitialChildren(RunInfo info, boolean includeConfig) {
        def blocks = [] as List<Map>

        // 1. Status callout (block ID harvested, PATCHed on tick)
        def initialCounts = new ProgressCounts()
        blocks << buildStatusCalloutBlock(RunStatus.RUNNING, initialCounts, 0L)

        // 2. Overview — compact 2-column table so users can scan the run setup at a glance
        blocks << heading2('Overview')
        blocks << buildOverviewTable(info)

        // 3. Optional Seqera bookmark
        if (info.seqeraRunUrl) {
            blocks << [
                object: 'block', type: 'bookmark',
                bookmark: [url: info.seqeraRunUrl]
            ]
        }

        // 4. Progress heading + paragraph (block ID harvested, PATCHed on tick).
        //    The paragraph renders a colored progress bar plus the numeric breakdown.
        blocks << divider()
        blocks << heading2('Progress')
        blocks << buildProgressParagraphBlock(initialCounts)

        // 5. Per-process toggle with a placeholder paragraph.
        //    The placeholder's block ID is harvested during onFlowCreate so we can
        //    delete it (and append the real per-process list) during onFlowComplete.
        blocks << toggle('Per-process details', [buildPerProcessPlaceholder()])

        // 6. Command line toggle
        if (info.commandLine) {
            blocks << toggle('Command line', [codeBlock('bash', info.commandLine)])
        }

        // 7. Configuration toggle (opt-in)
        if (includeConfig && info.configExcerpt) {
            blocks << toggle('Configuration', [codeBlock('groovy', info.configExcerpt)])
        }

        return blocks
    }

    /**
     * Placeholder shown inside the "Per-process details" toggle before the run
     * completes. Uses a soft gray callout rather than a plain paragraph so the
     * user gets a visual hint that the section is reserved, not broken.
     */
    private static Map buildPerProcessPlaceholder() {
        return [
            object : 'block',
            type   : 'callout',
            callout: [
                rich_text: [[
                    type: 'text',
                    text: [content: 'Per-process task counts and durations will appear here when the run completes.'],
                    annotations: [italic: true, color: 'gray']
                ]],
                icon     : [type: 'emoji', emoji: '⏳'],
                color    : 'gray_background'
            ]
        ]
    }

    /**
     * Build the overview as a 2-column Notion table block. Each present field
     * becomes a row; the label cell is bold with an emoji prefix, the value cell
     * is plain for strings and {@code code}-annotated for paths so long
     * filesystem paths don't wrap awkwardly.
     */
    private static Map buildOverviewTable(RunInfo info) {
        def rows = [] as List<Map>
        addOverviewRow(rows, '📦', 'Pipeline',    info.pipelineName,    false)
        addOverviewRow(rows, '🏷️', 'Revision',    info.revision,        false)
        addOverviewRow(rows, '⚡', 'Nextflow',    info.nextflowVersion, false)
        addOverviewRow(rows, '👤', 'Launched by', info.launchUser,      false)
        addOverviewRow(rows, '🕐', 'Started',     info.startIso,        false)
        addOverviewRow(rows, '📂', 'Project dir', info.projectDir,      true)
        addOverviewRow(rows, '📁', 'Work dir',    info.workDir,         true)
        addOverviewRow(rows, '📤', 'Output dir',  info.outputDir,       true)

        // Notion rejects a table with zero rows — emit a single row with a gentle
        // "no metadata resolved" hint so the page never renders a broken block.
        if (rows.isEmpty()) {
            rows << tableRow([
                [[type: 'text', text: [content: 'ℹ️ Run metadata'], annotations: [bold: true]]],
                [[type: 'text', text: [content: '(no fields resolved from session)'], annotations: [italic: true, color: 'gray']]]
            ])
        }
        return tableBlock(2, rows)
    }

    private static void addOverviewRow(List<Map> rows, String emoji, String label, String value, boolean codeStyle) {
        if (!value) return
        def valueRt = codeStyle
            ? [[type: 'text', text: [content: value], annotations: [code: true]]]
            : [[type: 'text', text: [content: value]]]
        rows << tableRow([
            [[type: 'text', text: [content: "${emoji}  ${label}".toString()], annotations: [bold: true]]],
            valueRt as List<Map>
        ])
    }

    // ─── status callout ───────────────────────────────────────────────────

    /**
     * Body for {@code PATCH /blocks/{block_id}} on the status callout.
     *
     * The live text reads "Status • N of M tasks complete (X%) • elapsed Hh Mm".
     */
    static Map buildStatusCalloutUpdate(RunStatus status, ProgressCounts counts, long elapsedMillis) {
        return buildStatusCalloutBlock(status, counts, elapsedMillis)
    }

    private static Map buildStatusCalloutBlock(RunStatus status, ProgressCounts counts, long elapsedMillis) {
        def text = formatCalloutText(status, counts, elapsedMillis)
        return [
            object : 'block',
            type   : 'callout',
            callout: [
                rich_text: splitRichText(text),
                icon     : [type: 'emoji', emoji: status.emoji],
                color    : status.calloutColor
            ]
        ]
    }

    private static String formatCalloutText(RunStatus status, ProgressCounts counts, long elapsedMillis) {
        def sb = new StringBuilder()
        sb << status.label
        if (counts.total() > 0) {
            sb << " • ${counts.completed} of ${counts.total()} tasks complete (${counts.percent()}%)"
        }
        if (elapsedMillis > 0) {
            sb << " • elapsed ${formatDuration(elapsedMillis)}"
        }
        return sb.toString()
    }

    static String formatDuration(long millis) {
        def totalSec = (long)(millis / 1000L)
        def hours = (long)(totalSec / 3600L)
        def minutes = (long)((totalSec % 3600L) / 60L)
        def seconds = totalSec % 60L
        if (hours > 0) return "${hours}h ${minutes}m"
        if (minutes > 0) return "${minutes}m ${seconds}s"
        return "${seconds}s"
    }

    // ─── progress paragraph ───────────────────────────────────────────────

    /** Body for {@code PATCH /blocks/{block_id}} on the progress paragraph. */
    static Map buildProgressParagraphUpdate(ProgressCounts counts) {
        return buildProgressParagraphBlock(counts)
    }

    /** Width (in Unicode block chars) of the rendered progress bar. */
    private static final int PROGRESS_BAR_WIDTH = 20

    private static Map buildProgressParagraphBlock(ProgressCounts counts) {
        def total = counts.total()
        def done  = counts.completed
        int filled = total > 0 ? (int) Math.round(Math.min(done, total) * (PROGRESS_BAR_WIDTH / (double) total)) : 0
        if (filled > PROGRESS_BAR_WIDTH) filled = PROGRESS_BAR_WIDTH
        def filledBar = '█' * filled
        def emptyBar  = '░' * (PROGRESS_BAR_WIDTH - filled)
        def percent   = counts.percent()
        def stats     = "Submitted: ${counts.submitted}   Succeeded: ${counts.succeeded}   Cached: ${counts.cached}   Failed: ${counts.failed}".toString()

        // Colour the filled portion green (or red if any failures), empty portion gray.
        def barColor = counts.failed > 0 ? 'red' : 'green'
        def richText = [] as List<Map>
        if (filled > 0) {
            richText << [type: 'text', text: [content: filledBar.toString()], annotations: [code: true, color: barColor]]
        }
        if (PROGRESS_BAR_WIDTH - filled > 0) {
            richText << [type: 'text', text: [content: emptyBar.toString()], annotations: [code: true, color: 'gray']]
        }
        richText << [type: 'text', text: [content: "  ${percent}% • ${done} of ${total} tasks\n".toString()], annotations: [bold: true]]
        richText << [type: 'text', text: [content: stats], annotations: [color: 'gray']]
        return paragraph(richText)
    }

    // ─── error blocks ─────────────────────────────────────────────────────

    /**
     * List of blocks to append via {@code PATCH /blocks/{page_id}/children} when
     * a run fails: heading, copy-friendly callout, one code block per failed task,
     * and a summary paragraph if {@code tasks.size() > maxErrors}.
     *
     * The caller is responsible for batching the result via {@link #chunkBlocks(List)}
     * if needed (a single task failure fits well under 100 blocks).
     */
    static List<Map> buildErrorBlocks(List<FailedTask> tasks, int maxErrors) {
        def blocks = [] as List<Map>
        blocks << heading2('⚠️ Errors')
        blocks << [
            object : 'block',
            type   : 'callout',
            callout: [
                rich_text: splitRichText('Share this section with your bioinformatician — each code block below contains one failed task with its exit code, work dir, and stderr tail.'),
                icon     : [type: 'emoji', emoji: '📤'],
                color    : 'red_background'
            ]
        ]

        def shown = Math.min(tasks.size(), maxErrors)
        for (int i = 0; i < shown; i++) {
            blocks << buildErrorCodeBlock(tasks[i])
        }

        if (tasks.size() > maxErrors) {
            def omitted = tasks.size() - maxErrors
            blocks << paragraph([[type: 'text',
                    text: [content: "… and ${omitted} more failed task${omitted == 1 ? '' : 's'} not shown (maxErrors=${maxErrors})".toString()],
                    annotations: [italic: true, color: 'gray']]])
        }
        return blocks
    }

    private static Map buildErrorCodeBlock(FailedTask task) {
        def body = new StringBuilder()
        body << "Process: ${task.process ?: '(unknown)'}\n"
        body << "Exit: ${task.exitCode != null ? task.exitCode : '(unknown)'}\n"
        body << "Work dir: ${task.workDir ?: '(unknown)'}\n\n"
        body << (task.stderrTail ?: '(no stderr captured)')

        return [
            object: 'block',
            type  : 'code',
            code  : [
                language : 'shell',
                rich_text: splitRichText(body.toString())
            ]
        ]
    }

    // ─── final properties update ──────────────────────────────────────────

    /**
     * Body for {@code PATCH /pages/{page_id}} applied on flow complete.
     *
     * @param endIso ISO-8601 end timestamp (with offset); pass {@code null} to skip
     *               the "Ended" date property (useful for unit tests that don't
     *               want to assert on a floating timestamp).
     */
    static Map buildFinalPropertiesUpdate(RunStatus status, long durationMillis, ProgressCounts counts, String endIso) {
        def durationMin = (int) Math.round(durationMillis / 60_000.0d)
        def props = [
            'Status'          : [select: [name: status.label]],
            'Duration (min)'  : [number: durationMin],
            'Tasks total'     : [number: counts.total()],
            'Tasks succeeded' : [number: counts.succeeded],
            'Tasks failed'    : [number: counts.failed],
            'Tasks cached'    : [number: counts.cached]
        ] as Map<String, Object>
        if (endIso) {
            props['Ended'] = [date: [start: endIso]]
        }
        return [properties: props]
    }

    /** Backwards-compatible overload used by tests that don't care about the end timestamp. */
    static Map buildFinalPropertiesUpdate(RunStatus status, long durationMillis, ProgressCounts counts) {
        return buildFinalPropertiesUpdate(status, durationMillis, counts, null)
    }

    // ─── per-process toggle contents ──────────────────────────────────────

    /**
     * Children to append to the "Per-process details" toggle when the run
     * completes. One bulleted item per process, ordered by insertion.
     */
    static List<Map> buildPerProcessToggleChildren(Map<String, Map> perProcess) {
        def items = [] as List<Map>
        perProcess.each { name, stats ->
            def s = stats.get('succeeded', 0)
            def f = stats.get('failed', 0)
            def c = stats.get('cached', 0)
            def line = "${name}  —  succeeded: ${s}, failed: ${f}, cached: ${c}".toString()
            items << [
                object: 'block',
                type  : 'bulleted_list_item',
                bulleted_list_item: [
                    rich_text: [[type: 'text', text: [content: line]]]
                ]
            ]
        }
        return items
    }

    // ─── helpers: rich text, blocks, chunking ─────────────────────────────

    /**
     * Split a string into a list of rich_text objects, each ≤ 2000 chars per the
     * Notion API. Returns an empty list for null/empty input — Notion rejects
     * rich_text entries with empty content.
     */
    static List<Map> splitRichText(String content) {
        if (!content) return []
        def parts = [] as List<Map>
        int i = 0
        while (i < content.length()) {
            int end = Math.min(i + RICH_TEXT_MAX, content.length())
            parts << [type: 'text', text: [content: content.substring(i, end)]]
            i = end
        }
        return parts
    }

    /** Split a block list into sub-lists of ≤ 100 items for the Notion API. */
    static List<List<Map>> chunkBlocks(List<Map> blocks) {
        if (!blocks) return []
        def out = [] as List<List<Map>>
        int i = 0
        while (i < blocks.size()) {
            int end = Math.min(i + BLOCKS_PER_REQUEST, blocks.size())
            out << blocks.subList(i, end).asList()
            i = end
        }
        return out
    }

    private static Map heading2(String text) {
        return [
            object: 'block',
            type  : 'heading_2',
            heading_2: [rich_text: [[type: 'text', text: [content: text]]]]
        ]
    }

    private static Map paragraph(List<Map> richText) {
        return [
            object: 'block',
            type  : 'paragraph',
            paragraph: [rich_text: richText]
        ]
    }

    private static Map toggle(String label, List<Map> children) {
        return [
            object: 'block',
            type  : 'toggle',
            toggle: [
                rich_text: [[type: 'text', text: [content: label]]],
                children : children
            ]
        ]
    }

    private static Map codeBlock(String language, String content) {
        return [
            object: 'block',
            type  : 'code',
            code  : [
                language : language,
                rich_text: splitRichText(content)
            ]
        ]
    }

    private static Map divider() {
        return [object: 'block', type: 'divider', divider: [:]]
    }

    private static Map tableBlock(int width, List<Map> rows) {
        return [
            object: 'block',
            type  : 'table',
            table : [
                table_width      : width,
                has_column_header: false,
                has_row_header   : true,
                children         : rows
            ]
        ]
    }

    private static Map tableRow(List<?> cells) {
        return [
            object   : 'block',
            type     : 'table_row',
            table_row: [cells: cells]
        ]
    }
}
