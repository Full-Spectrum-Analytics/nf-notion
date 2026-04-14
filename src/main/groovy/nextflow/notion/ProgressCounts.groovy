/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import groovy.transform.CompileStatic
import groovy.transform.ToString

/**
 * Immutable snapshot of task counts, rendered into the live status callout
 * and the progress paragraph. Populated from {@link RunState} at each update tick.
 */
@CompileStatic
@ToString(includeNames = true)
class ProgressCounts {
    int submitted
    int succeeded
    int failed
    int cached
    int completed       // succeeded + failed + cached

    /** Completion percentage for the progress line. Zero if {@code submitted == 0}. */
    int percent() {
        return submitted > 0 ? (int) Math.round(completed * 100.0d / submitted) : 0
    }

    int total() {
        return Math.max(submitted, completed)
    }
}
