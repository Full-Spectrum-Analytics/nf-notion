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
    // Each slot: [0]=succeeded, [1]=failed, [2]=cached, [3]=durationSumMillis,
    //            [4]=durationSampleCount. Using a long[] keeps atomic updates trivial
    //            under the existing synchronized block without adding a value class.
    final Map<String, long[]> perProcess = new ConcurrentHashMap<>()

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

    /**
     * Record a per-process outcome. {@code slot}: 0=succeeded, 1=failed, 2=cached.
     * {@code durationMillis} is added to the running total used to compute the
     * per-process average shown in the completion summary; pass a non-positive
     * value (e.g. cached tasks with no runtime) to increment only the counter.
     */
    void recordProcess(String name, int slot, long durationMillis) {
        if (!name) return
        perProcess.computeIfAbsent(name, { new long[5] })
        synchronized (perProcess) {
            perProcess[name][slot]++
            if (durationMillis > 0) {
                perProcess[name][3] += durationMillis
                perProcess[name][4]++
            }
        }
    }

    /** Backwards-compatible overload for call sites that don't have a duration. */
    void recordProcess(String name, int slot) {
        recordProcess(name, slot, 0L)
    }

    Map<String, Map> perProcessAsMap() {
        def out = [:] as Map<String, Map>
        synchronized (perProcess) {
            perProcess.each { name, slots ->
                long durSum   = slots[3]
                long durCount = slots[4]
                out[name] = [
                    succeeded    : (int) slots[0],
                    failed       : (int) slots[1],
                    cached       : (int) slots[2],
                    avgMillis    : durCount > 0 ? (long)(durSum / durCount) : 0L,
                    durationCount: (int) durCount
                ]
            }
        }
        return out
    }

    boolean hasPageIds() {
        return pageId && statusCalloutBlockId && progressParagraphBlockId
    }
}
