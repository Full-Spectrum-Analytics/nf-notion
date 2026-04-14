/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import groovy.transform.CompileStatic
import groovy.transform.ToString

/**
 * Snapshot of a run's identifying metadata, built once in {@code onFlowCreate}
 * and passed to the {@link NotionPageBuilder}. Keeps the builder free of any
 * direct Nextflow types so it can be exercised in pure unit tests.
 */
@CompileStatic
@ToString(includeNames = true, ignoreNulls = true)
class RunInfo {
    String pipelineName
    String runName
    String revision           // short commit hash or revision label
    String launchUser
    String startIso           // ISO-8601 timestamp with offset
    String commandLine
    String workDir
    String outputDir
    String projectDir
    String nextflowVersion
    String seqeraRunUrl       // null if Tower not used
    String configExcerpt      // null unless includeConfig = true
}
