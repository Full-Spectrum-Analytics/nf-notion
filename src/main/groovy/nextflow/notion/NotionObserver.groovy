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
import groovy.transform.PackageScope
import groovy.util.logging.Slf4j
import nextflow.Session
import nextflow.processor.TaskHandler
import nextflow.trace.TraceObserver
import nextflow.trace.TraceRecord

import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Nextflow {@link TraceObserver} that mirrors a running workflow as a page
 * in a Notion database.
 *
 * <h3>Lifecycle</h3>
 * <ul>
 *   <li>{@code onFlowCreate} — parse config, resolve or create the database,
 *     create the run's page, harvest live-update block IDs, start a throttled
 *     progress timer.</li>
 *   <li>{@code onProcessSubmit/Complete/Cached} — update counters in
 *     {@link RunState}, schedule a throttled live update.</li>
 *   <li>{@code onFlowError} — record failed task details for the Errors section.</li>
 *   <li>{@code onFlowComplete} — reconcile counts, cancel timer, update callout
 *     + page properties, populate per-process toggle, append error blocks.</li>
 * </ul>
 *
 * <p><b>Fail-safe:</b> every callback wraps its body in try/catch and logs at
 * warn/debug on failure. The plugin must never propagate exceptions into a
 * running workflow.</p>
 */
@Slf4j
@CompileStatic
class NotionObserver implements TraceObserver {

    // ── injection points (package-scope for tests) ────────────────────────
    @PackageScope Session session
    @PackageScope NotionConfig config
    @PackageScope NotionClient client
    @PackageScope NotionDatabaseManager databaseManager
    @PackageScope RunState state
    @PackageScope String dataSourceId

    // ── throttling ────────────────────────────────────────────────────────
    private final AtomicLong lastUpdateMs = new AtomicLong(0)
    private Timer pendingTimer
    private final Object timerLock = new Object()

    // ── shutdown hook (best-effort when onFlowComplete is skipped) ────────
    private Thread shutdownHook
    private volatile boolean flowCompleted = false

    // ─── lifecycle ────────────────────────────────────────────────────────

    @Override
    void onFlowCreate(Session session) {
        this.session = session
        try {
            // support test injection: don't overwrite if already set
            if (config == null) config = NotionConfig.from(session)
            if (!config?.isConfigured()) {
                log.debug 'nf-notion: not configured — plugin inactive'
                return
            }
            if (client == null) {
                client = new DefaultNotionClient(config.token, config.connectTimeout, config.readTimeout, config.dryRun)
            }
            if (databaseManager == null) {
                databaseManager = new NotionDatabaseManager(client)
            }

            dataSourceId = databaseManager.resolveDataSourceId(config.parentPage, config.databaseId, config.databaseName, config.preferredChart)
            if (!dataSourceId) {
                log.warn 'nf-notion: could not resolve Notion data source — plugin disabled for this run'
                return
            }

            if (state == null) state = new RunState()
            state.startTimeMillis = System.currentTimeMillis()

            def info = buildRunInfo(session)
            def pagePayload = NotionPageBuilder.buildInitialPagePayload(dataSourceId, info, config.includeConfig)
            def page = client.createPage(pagePayload)
            if (!page) {
                log.warn 'nf-notion: failed to create run page — live updates disabled for this run'
                state.disabled = true
                return
            }
            state.pageId = page.id as String
            harvestLiveBlockIds(state.pageId)
            registerShutdownHook()

            log.info "nf-notion: tracking run at Notion page ${page.url ?: state.pageId}"
        }
        catch (Exception e) {
            log.warn "nf-notion: onFlowCreate failed — plugin disabled: ${e.message}"
            log.debug('nf-notion: onFlowCreate error', e)
            if (state != null) state.disabled = true
        }
    }

    @Override
    void onProcessSubmit(TaskHandler handler, TraceRecord trace) {
        try {
            if (state == null) return
            state.submitted.incrementAndGet()
            scheduleLiveUpdate()
        } catch (Exception e) { log.debug("nf-notion: onProcessSubmit error", e) }
    }

    @Override
    void onProcessComplete(TaskHandler handler, TraceRecord trace) {
        try {
            if (state == null) return
            state.completed.incrementAndGet()
            String processName = trace?.get('process') as String
            long realtime = extractRealtimeMillis(trace)
            if (isFailed(trace)) {
                state.failed.incrementAndGet()
                state.recordProcess(processName, 1, realtime)
                captureFailure(trace)
            } else {
                state.succeeded.incrementAndGet()
                state.recordProcess(processName, 0, realtime)
            }
            scheduleLiveUpdate()
        } catch (Exception e) { log.debug("nf-notion: onProcessComplete error", e) }
    }

    @Override
    void onProcessCached(TaskHandler handler, TraceRecord trace) {
        try {
            if (state == null) return
            state.cached.incrementAndGet()
            state.completed.incrementAndGet()
            // Cached tasks don't re-run, so realtime is usually 0 — pass it through anyway
            // in case the executor populates it from the original run's resume metadata.
            state.recordProcess(trace?.get('process') as String, 2, extractRealtimeMillis(trace))
            scheduleLiveUpdate()
        } catch (Exception e) { log.debug("nf-notion: onProcessCached error", e) }
    }

    /**
     * Milliseconds the task spent actually running. Nextflow exposes this as
     * {@code realtime} (wall clock inside the container) and falls back to
     * {@code duration} (submit→complete span). Returns 0 if neither is usable.
     */
    private static long extractRealtimeMillis(TraceRecord trace) {
        if (trace == null) return 0L
        def rt = trace.get('realtime')
        if (rt instanceof Number) return ((Number) rt).longValue()
        def dur = trace.get('duration')
        if (dur instanceof Number) return ((Number) dur).longValue()
        return 0L
    }

    @Override
    void onFlowError(TaskHandler handler, TraceRecord trace) {
        try {
            if (state == null) return
            // onProcessComplete already incremented counters for this task; just capture detail.
            captureFailure(trace)
            // Belt-and-braces: refresh counts from session stats in case some executors
            // deliver onFlowError without a preceding onProcessComplete.
            reconcileCountsFromSession()
        } catch (Exception e) { log.debug("nf-notion: onFlowError error", e) }
    }

    @Override
    void onFlowComplete() {
        cancelPendingTimer()
        flowCompleted = true
        removeShutdownHook()
        try {
            if (state == null || state.disabled || !state.pageId) return
            reconcileCountsFromSession()
            def counts = state.snapshot()
            def status = resolveTerminalStatus(counts)
            def elapsed = state.elapsedMillis()

            // Final callout
            if (state.statusCalloutBlockId) {
                safeUpdateBlock(state.statusCalloutBlockId,
                        NotionPageBuilder.buildStatusCalloutUpdate(status, counts, elapsed))
            }
            // Final progress line
            if (state.progressParagraphBlockId) {
                safeUpdateBlock(state.progressParagraphBlockId,
                        NotionPageBuilder.buildProgressParagraphUpdate(counts))
            }
            // Database row properties (including "Ended" timestamp)
            def endIso = ZonedDateTime.now(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            safeUpdatePage(state.pageId,
                    NotionPageBuilder.buildFinalPropertiesUpdate(status, elapsed, counts, endIso))
            // Page icon — matches terminal status, shows in the database view
            safeUpdatePage(state.pageId, NotionPageBuilder.buildPageIconUpdate(status))

            // Per-process toggle contents: delete placeholder then append the real list
            if (state.perProcessToggleBlockId) {
                def children = NotionPageBuilder.buildPerProcessToggleChildren(state.perProcessAsMap())
                if (children) {
                    safeDeleteBlock(state.perProcessPlaceholderBlockId)
                    NotionPageBuilder.chunkBlocks(children).each { chunk ->
                        safeAppendChildren(state.perProcessToggleBlockId, chunk)
                    }
                }
            }

            // Errors section (only if anything failed)
            if (!state.failures.isEmpty()) {
                def blocks = NotionPageBuilder.buildErrorBlocks(state.failures.toList(), config.maxErrors)
                NotionPageBuilder.chunkBlocks(blocks).each { chunk ->
                    safeAppendChildren(state.pageId, chunk)
                }
            }
        } catch (Exception e) {
            log.warn "nf-notion: onFlowComplete failed: ${e.message}"
            log.debug('nf-notion: onFlowComplete error', e)
        }
    }

    // ─── live update throttling ───────────────────────────────────────────

    private void scheduleLiveUpdate() {
        if (state == null || state.disabled || config == null || !state.hasPageIds()) return
        def intervalMs = config.updateInterval.toMillis()
        long now = System.currentTimeMillis()
        long since = now - lastUpdateMs.get()
        if (since >= intervalMs) {
            sendLiveUpdateNow()
            return
        }
        synchronized (timerLock) {
            if (pendingTimer != null) return
            pendingTimer = new Timer('nf-notion-progress', true)
            long delay = intervalMs - since
            pendingTimer.schedule(new TimerTask() {
                @Override void run() {
                    synchronized (timerLock) {
                        if (pendingTimer != null) { pendingTimer.cancel(); pendingTimer = null }
                    }
                    sendLiveUpdateNow()
                }
            }, delay)
        }
    }

    /** Visible for tests. Applies the current state to the live blocks with no throttling. */
    @PackageScope void sendLiveUpdateNow() {
        try {
            if (state == null || state.disabled || !state.hasPageIds()) return
            lastUpdateMs.set(System.currentTimeMillis())
            def counts = state.snapshot()
            def elapsed = state.elapsedMillis()
            safeUpdateBlock(state.statusCalloutBlockId,
                    NotionPageBuilder.buildStatusCalloutUpdate(RunStatus.RUNNING, counts, elapsed))
            safeUpdateBlock(state.progressParagraphBlockId,
                    NotionPageBuilder.buildProgressParagraphUpdate(counts))
        } catch (Exception e) {
            log.debug('nf-notion: live update failed', e)
        }
    }

    /**
     * Register a JVM shutdown hook that flips the run to Cancelled if the
     * workflow is killed before {@code onFlowComplete} fires. Best-effort —
     * a hard SIGKILL still skips all hooks, and the JVM may collapse network
     * resources before slow calls complete.
     *
     * <p>To maximise the chance of success in the shutdown window we:</p>
     * <ul>
     *   <li>combine Status, counts, duration, and icon into a <b>single</b>
     *       PATCH — one round-trip to Notion instead of three;</li>
     *   <li>log at INFO so users can confirm the hook ran via {@code .nextflow.log};</li>
     *   <li>skip the callout/progress block updates — the status column + icon
     *       in the database view is enough to tell the user the run was killed.</li>
     * </ul>
     */
    private void registerShutdownHook() {
        shutdownHook = new Thread({
            // Unbuffered console line so we can verify the hook actually fires
            // even when logback has been torn down by a sibling shutdown hook.
            System.err.println('nf-notion: shutdown hook firing')
            try {
                if (flowCompleted) return
                if (state == null || state.disabled || !state.pageId) return
                log.info 'nf-notion: shutdown hook firing — marking run Cancelled'
                def counts = state.snapshot()
                def elapsed = state.elapsedMillis()
                def body = NotionPageBuilder.buildFinalPropertiesUpdate(RunStatus.CANCELLED, elapsed, counts)
                // Merge icon into the same PATCH so we only do one HTTP call.
                body['icon'] = [type: 'emoji', emoji: RunStatus.CANCELLED.emoji]
                def resp = client?.updatePage(state.pageId, body)
                System.err.println("nf-notion: shutdown hook ${resp != null ? 'marked Cancelled' : 'FAILED to patch page'}")
            } catch (Exception e) {
                System.err.println("nf-notion: shutdown hook error: ${e.message}")
            }
        } as Runnable, 'nf-notion-shutdown')
        try { Runtime.runtime.addShutdownHook(shutdownHook) }
        catch (Exception ignore) { shutdownHook = null }
    }

    private void removeShutdownHook() {
        if (shutdownHook == null) return
        try { Runtime.runtime.removeShutdownHook(shutdownHook) }
        catch (IllegalStateException ignore) { /* JVM already shutting down */ }
        catch (Exception ignore) {}
        shutdownHook = null
    }

    private void cancelPendingTimer() {
        synchronized (timerLock) {
            if (pendingTimer != null) {
                try { pendingTimer.cancel() } catch (Exception ignore) {}
                pendingTimer = null
            }
        }
    }

    // ─── helpers ──────────────────────────────────────────────────────────

    private static boolean isFailed(TraceRecord trace) {
        if (trace == null) return false
        def status = trace.get('status') as String
        if (status == 'FAILED') return true
        def exit = trace.get('exit')
        return (exit != null && (exit as int) != 0)
    }

    private void captureFailure(TraceRecord trace) {
        if (trace == null) return
        def ft = new FailedTask(
            process       : trace.get('process') as String,
            taskName      : trace.get('name') as String,
            exitCode      : trace.get('exit') != null ? (trace.get('exit') as Integer) : null,
            attempt       : trace.get('attempt') != null ? (trace.get('attempt') as Integer) : null,
            workDir       : trace.get('workdir') as String,
            durationMillis: extractRealtimeMillis(trace),
            stderrTail    : extractStderrTail(trace)
        )
        state.failures << ft
    }

    /** Hard cap on stderr tail length in bytes — keeps payloads well under Notion's 500KB limit. */
    static final int STDERR_BYTE_CAP = 8 * 1024

    private String extractStderrTail(TraceRecord trace) {
        def lines = config?.stderrLines ?: NotionConfig.DEFAULT_STDERR_LINES
        def workdir = trace?.get('workdir') as String
        if (!workdir) return null
        try {
            def errFile = new File(workdir, '.command.err')
            if (errFile.exists()) return capBytes(tailLines(errFile.text, lines), STDERR_BYTE_CAP)
        } catch (Exception ignore) {}
        return null
    }

    private static String tailLines(String content, int n) {
        if (!content) return content
        def arr = content.split('\n')
        if (arr.length <= n) return content
        return arr[(arr.length - n)..-1].join('\n')
    }

    /** Trim {@code content} to at most {@code maxBytes} UTF-8 bytes, keeping the tail. */
    static String capBytes(String content, int maxBytes) {
        if (!content) return content
        def bytes = content.getBytes('UTF-8')
        if (bytes.length <= maxBytes) return content
        // Keep the last maxBytes bytes, then advance to the next char boundary.
        int start = bytes.length - maxBytes
        while (start < bytes.length && (bytes[start] & 0xC0) == 0x80) start++
        def tail = new String(bytes, start, bytes.length - start, 'UTF-8')
        return "…(truncated, kept last ${maxBytes} bytes)…\n" + tail
    }

    private RunInfo buildRunInfo(Session sess) {
        def meta = sess?.workflowMetadata as nextflow.script.WorkflowMetadata
        def info = new RunInfo()
        info.pipelineName = resolvePipelineName(meta)
        info.runName = meta?.runName as String
        def commitId = meta?.commitId as String
        info.revision = commitId ? commitId.take(7) : (meta?.revision as String)
        info.launchUser = meta?.userName as String
        info.startIso = formatStart(meta?.start)
        info.commandLine = meta?.commandLine as String
        info.workDir = meta?.workDir?.toString()
        info.outputDir = meta?.launchDir?.toString()
        info.projectDir = meta?.projectDir?.toString()
        info.nextflowVersion = meta?.nextflow?.version?.toString()
        // Seqera Platform integration, if loaded
        try {
            def url = meta?.getProperty('watchUrl') as String
            if (url) info.seqeraRunUrl = url
        } catch (Exception ignore) {}
        if (config?.includeConfig) info.configExcerpt = buildConfigExcerpt(sess)
        return info
    }

    /**
     * Resolve a human-friendly pipeline name from workflow metadata.
     *
     * <p>Resolution order:</p>
     * <ol>
     *   <li>{@code manifest.name} — set explicitly in {@code nextflow.config} by the
     *       pipeline author (all nf-core pipelines have this).</li>
     *   <li>{@code repository} — the git remote URL for pipelines fetched from GitHub/GitLab.</li>
     *   <li>{@code projectDir} directory name — for local scripts, the containing directory
     *       (e.g. {@code "my-pipeline"}) is more meaningful than the script filename
     *       ({@code "main.nf"}) which {@code projectName} returns.</li>
     *   <li>{@code projectName} — last resort; for local scripts this is just the script
     *       filename.</li>
     * </ol>
     */
    private static String resolvePipelineName(nextflow.script.WorkflowMetadata meta) {
        if (meta == null) return null
        try {
            def manifestName = meta.manifest?.name as String
            if (manifestName) return manifestName
            def repo = meta.repository as String
            if (repo) return repo
            // For local scripts projectName == scriptName == "main.nf", so prefer
            // the project directory name which is usually more descriptive.
            def projectDir = meta.projectDir
            if (projectDir != null) {
                def dirName = projectDir.fileName?.toString()
                if (dirName && dirName != '.' && dirName != '/') return dirName
            }
            return meta.projectName as String
        } catch (Exception ignore) {
            try { return meta.projectName as String }
            catch (Exception ignore2) { return null }
        }
    }

    private static String formatStart(Object start) {
        if (start == null) return ZonedDateTime.now(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        if (start instanceof Date) {
            return ZonedDateTime.ofInstant(((Date) start).toInstant(), ZoneId.systemDefault())
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        }
        return start.toString()
    }

    private static String buildConfigExcerpt(Session sess) {
        try {
            def cfg = sess?.config
            if (!cfg) return null
            def sb = new StringBuilder()
            ['process', 'params', 'docker', 'singularity', 'conda', 'executor'].each { key ->
                def v = cfg.get(key)
                if (v) sb << "${key} = ${v}\n"
            }
            return sb.length() > 0 ? sb.toString() : null
        } catch (Exception ignore) {
            return null
        }
    }

    private void harvestLiveBlockIds(String pageId) {
        def children = client.getBlockChildren(pageId) ?: []
        // Iterate in document order — callout is [0], progress paragraph follows "Progress" heading,
        // per-process toggle is the first toggle labelled "Per-process details".
        for (int i = 0; i < children.size(); i++) {
            def block = children[i] as Map
            def type = block.type as String
            def id = block.id as String
            switch (type) {
                case 'callout':
                    if (!state.statusCalloutBlockId) state.statusCalloutBlockId = id
                    break
                case 'paragraph':
                    if (!state.progressParagraphBlockId && isFollowingHeading(children, i, 'Progress')) {
                        state.progressParagraphBlockId = id
                    }
                    break
                case 'toggle':
                    if (!state.perProcessToggleBlockId && toggleLabel(block) == 'Per-process details') {
                        state.perProcessToggleBlockId = id
                        harvestPlaceholderInside(id)
                    }
                    break
            }
        }
        if (!state.statusCalloutBlockId || !state.progressParagraphBlockId) {
            log.warn 'nf-notion: could not harvest all live-update block IDs — live updates may be skipped'
        }
    }

    private void harvestPlaceholderInside(String toggleId) {
        try {
            def children = client.getBlockChildren(toggleId)
            if (children && !children.isEmpty()) {
                state.perProcessPlaceholderBlockId = (children[0] as Map).id as String
            }
        } catch (Exception ignore) { /* best-effort */ }
    }

    private static boolean isFollowingHeading(List<Map> blocks, int idx, String headingText) {
        for (int j = idx - 1; j >= 0 && j >= idx - 3; j--) {
            def b = blocks[j] as Map
            if (b.type != 'heading_2') continue
            def h2 = b.heading_2 as Map
            def first = ((h2.rich_text as List)[0] as Map)
            def content = ((first?.text as Map)?.content ?: first?.plain_text) as String
            return content == headingText
        }
        return false
    }

    private static String toggleLabel(Map block) {
        def t = block.toggle as Map
        if (!t) return null
        def rt = (t.rich_text as List)
        if (!rt) return null
        def first = rt[0] as Map
        return ((first?.text as Map)?.content ?: first?.plain_text) as String
    }

    private void reconcileCountsFromSession() {
        try {
            def stats = session?.workflowMetadata?.stats
            if (stats) {
                int succ = (stats.getProperty('succeedCount') ?: 0) as int
                int fail = (stats.getProperty('failedCount') ?: 0) as int
                int cache = (stats.getProperty('cachedCount') ?: 0) as int
                state.succeeded.set(Math.max(succ, state.succeeded.get()))
                state.failed.set(Math.max(fail, state.failed.get()))
                state.cached.set(Math.max(cache, state.cached.get()))
                state.completed.set(state.succeeded.get() + state.failed.get() + state.cached.get())
            }
        } catch (Exception ignore) { /* stats optional */ }
    }

    private RunStatus resolveTerminalStatus(ProgressCounts counts) {
        try {
            def meta = session?.workflowMetadata
            def success = meta?.getProperty('success')
            if (success == true) return RunStatus.SUCCEEDED
            if (counts.failed > 0) return RunStatus.FAILED
            // No tasks failed and workflow didn't succeed — likely cancelled.
            return RunStatus.CANCELLED
        } catch (Exception ignore) {
            return counts.failed > 0 ? RunStatus.FAILED : RunStatus.SUCCEEDED
        }
    }

    // ─── I/O with fail-safe wrappers ──────────────────────────────────────

    private void safeUpdateBlock(String id, Map body) {
        try { if (client && id) client.updateBlock(id, body) }
        catch (Exception e) { log.debug("nf-notion: updateBlock(${id}) failed: ${e.message}") }
    }

    private void safeUpdatePage(String id, Map body) {
        try { if (client && id) client.updatePage(id, body) }
        catch (Exception e) { log.debug("nf-notion: updatePage(${id}) failed: ${e.message}") }
    }

    private void safeAppendChildren(String id, List<Map> blocks) {
        try { if (client && id && blocks) client.appendBlockChildren(id, blocks) }
        catch (Exception e) { log.debug("nf-notion: appendChildren(${id}) failed: ${e.message}") }
    }

    private void safeDeleteBlock(String id) {
        try { if (client && id) client.deleteBlock(id) }
        catch (Exception e) { log.debug("nf-notion: deleteBlock(${id}) failed: ${e.message}") }
    }
}
