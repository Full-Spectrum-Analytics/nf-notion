/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import groovy.transform.CompileStatic
import groovy.transform.ToString

/**
 * Per-task failure record rendered as one code block in the Errors section.
 *
 * {@code stderrTail} should already be truncated to the configured number of lines
 * before being handed to the {@link NotionPageBuilder} — the builder only enforces
 * Notion's 2000-char-per-text-object limit.
 */
@CompileStatic
@ToString(includeNames = true, ignoreNulls = true)
class FailedTask {
    String process
    /** Fully-qualified task name from Nextflow's trace, e.g. {@code "ALIGN (3)"}. */
    String taskName
    Integer exitCode
    /** 1-based attempt counter — {@code null} if the executor didn't emit one. */
    Integer attempt
    String workDir
    /** Wall-clock runtime in milliseconds; 0 when the task never started. */
    long durationMillis
    String stderrTail
}
