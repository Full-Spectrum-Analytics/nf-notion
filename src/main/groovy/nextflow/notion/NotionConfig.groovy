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
import groovy.util.logging.Slf4j
import nextflow.Session
import nextflow.util.Duration

/**
 * Configuration for the nf-notion plugin.
 *
 * Read from the {@code notion} block in {@code nextflow.config}:
 *
 * <pre>
 * notion {
 *     token          = secrets.NOTION_TOKEN
 *     parentPage     = '<page-id>'   // mutually exclusive with databaseId
 *     databaseId     = '<db-id>'     // mutually exclusive with parentPage
 *     databaseName   = 'Nextflow Runs'
 *     preferredChart = 'status'    // 'status' or 'duration' — created first for free-tier visibility
 *     updateInterval = '15s'
 *     connectTimeout = '5s'
 *     readTimeout    = '30s'
 *     stderrLines    = 50
 *     maxErrors      = 10
 *     includeConfig  = false
 *     dryRun         = false
 * }
 * </pre>
 */
@Slf4j
@CompileStatic
class NotionConfig {

    static final String DEFAULT_DATABASE_NAME = 'Nextflow Runs'
    static final Duration DEFAULT_UPDATE_INTERVAL = Duration.of('15s')
    static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.of('5s')
    static final Duration DEFAULT_READ_TIMEOUT = Duration.of('30s')
    static final int DEFAULT_STDERR_LINES = 50
    static final int DEFAULT_MAX_ERRORS = 10
    static final String DEFAULT_PREFERRED_CHART = 'status'

    final boolean enabled
    final String token
    final String parentPage
    final String databaseId
    final String databaseName
    final String preferredChart
    final Duration updateInterval
    final Duration connectTimeout
    final Duration readTimeout
    final int stderrLines
    final int maxErrors
    final boolean includeConfig
    final boolean dryRun

    private NotionConfig(Map cfg) {
        this.enabled = cfg.enabled != null ? cfg.enabled as boolean : true
        this.token = trim(cfg.token as String)
        this.parentPage = trim(cfg.parentPage as String)
        this.databaseId = trim(cfg.databaseId as String)
        this.databaseName = (cfg.databaseName as String) ?: DEFAULT_DATABASE_NAME
        this.preferredChart = parsePreferredChart(cfg.preferredChart as String)
        this.updateInterval = toDuration(cfg.updateInterval, DEFAULT_UPDATE_INTERVAL)
        this.connectTimeout = toDuration(cfg.connectTimeout, DEFAULT_CONNECT_TIMEOUT)
        this.readTimeout = toDuration(cfg.readTimeout, DEFAULT_READ_TIMEOUT)
        this.stderrLines = cfg.stderrLines != null ? (cfg.stderrLines as int) : DEFAULT_STDERR_LINES
        this.maxErrors = cfg.maxErrors != null ? (cfg.maxErrors as int) : DEFAULT_MAX_ERRORS
        this.includeConfig = cfg.includeConfig != null ? (cfg.includeConfig as boolean) : false
        this.dryRun = cfg.dryRun != null ? (cfg.dryRun as boolean) : false
    }

    private static String parsePreferredChart(String raw) {
        if (!raw) return DEFAULT_PREFERRED_CHART
        def val = raw.trim().toLowerCase()
        if (val in ['status', 'duration']) return val
        log.warn "nf-notion: unknown preferredChart '${raw}' — using '${DEFAULT_PREFERRED_CHART}' (valid: status, duration)"
        return DEFAULT_PREFERRED_CHART
    }

    /**
     * Parse the {@code notion} config block from a Nextflow session.
     *
     * @return a valid config, or {@code null} if the plugin is unconfigured, disabled, or
     *         the user provided mutually exclusive options. The plugin caller should treat
     *         {@code null} as "silently disabled".
     */
    static NotionConfig from(Session session) {
        def raw = session?.config?.navigate('notion') as Map
        if (!raw) {
            log.debug 'nf-notion: no [notion] block in config, plugin disabled'
            return null
        }

        if (raw.enabled == false) {
            log.debug 'nf-notion: explicitly disabled via notion.enabled=false'
            return null
        }

        def token = trim(raw.token as String)
        if (!token) {
            log.warn 'nf-notion: notion.token is required — plugin disabled'
            return null
        }

        def parentPage = trim(raw.parentPage as String)
        def databaseId = trim(raw.databaseId as String)
        if (!parentPage && !databaseId) {
            log.warn 'nf-notion: either notion.parentPage or notion.databaseId must be set — plugin disabled'
            return null
        }
        if (parentPage && databaseId) {
            log.warn 'nf-notion: notion.parentPage and notion.databaseId are mutually exclusive — plugin disabled'
            return null
        }

        return new NotionConfig(raw)
    }

    boolean isConfigured() {
        return enabled && token && (parentPage || databaseId)
    }

    private static String trim(String s) {
        return s?.trim() ?: null
    }

    private static Duration toDuration(Object value, Duration fallback) {
        if (value == null) return fallback
        if (value instanceof Duration) return value as Duration
        return Duration.of(value.toString())
    }

    @Override
    String toString() {
        return "NotionConfig[enabled=${enabled}, " +
                "token=${token ? '***' : 'null'}, " +
                "parentPage=${parentPage}, " +
                "databaseId=${databaseId}, " +
                "databaseName=${databaseName}, " +
                "preferredChart=${preferredChart}, " +
                "updateInterval=${updateInterval}, " +
                "stderrLines=${stderrLines}, " +
                "maxErrors=${maxErrors}, " +
                "includeConfig=${includeConfig}, " +
                "dryRun=${dryRun}]"
    }
}
