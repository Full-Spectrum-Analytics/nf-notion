/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import groovy.transform.CompileStatic

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Mutable per-run state shared between the {@link NotionObserver} lifecycle
 * callbacks and the throttled progress-updater timer.
 *
 * <p>Nextflow emits lifecycle events from multiple threads (the executor fires
 * {@code onProcessSubmit} / {@code onProcessComplete} off-thread relative to
 * the main flow thread and the {@link java.util.Timer} we run), so all mutable
 * fields use concurrent primitives.</p>
 */
@CompileStatic
class RunState {

    // ── identifiers populated once by onFlowCreate ────────────────────────
    volatile String pageId
    volatile String statusCalloutBlockId
    volatile String progressParagraphBlockId
    volatile String perProcessToggleBlockId
    volatile String perProcessPlaceholderBlockId

    // ── timing ────────────────────────────────────────────────────────────
    volatile long startTimeMillis

    // ── task counters (incremented from executor threads) ─────────────────
    final AtomicInteger submitted = new AtomicInteger(0)
    final AtomicInteger succeeded = new AtomicInteger(0)
    final AtomicInteger failed    = new AtomicInteger(0)
    final AtomicInteger cached    = new AtomicInteger(0)
    final AtomicInteger completed = new AtomicInteger(0)

    // ── per-process breakdown ─────────────────────────────────────────────
    final Map<String, int[]> perProcess = new ConcurrentHashMap<>()

    // ── failed task detail, rendered on error ─────────────────────────────
    final List<FailedTask> failures = Collections.synchronizedList([] as List<FailedTask>)

    /** Flag set when a permissions / token problem means further API calls are pointless. */
    volatile boolean disabled = false

    /** Snapshot of counters at the current moment. */
    ProgressCounts snapshot() {
        return new ProgressCounts(
            submitted: submitted.get(),
            succeeded: succeeded.get(),
            failed   : failed.get(),
            cached   : cached.get(),
            completed: completed.get()
        )
    }

    long elapsedMillis() {
        return startTimeMillis > 0 ? (System.currentTimeMillis() - startTimeMillis) : 0L
    }

    /** Record a per-process outcome. Each slot: [0]=succeeded, [1]=failed, [2]=cached. */
    void recordProcess(String name, int slot) {
        if (!name) return
        perProcess.computeIfAbsent(name, { new int[3] })
        synchronized (perProcess) {
            perProcess[name][slot]++
        }
    }

    Map<String, Map> perProcessAsMap() {
        def out = [:] as Map<String, Map>
        synchronized (perProcess) {
            perProcess.each { name, slots ->
                out[name] = [succeeded: slots[0], failed: slots[1], cached: slots[2]]
            }
        }
        return out
    }

    boolean hasPageIds() {
        return pageId && statusCalloutBlockId && progressParagraphBlockId
    }
}
