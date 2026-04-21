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

import groovy.json.JsonBuilder
import groovy.json.JsonSlurper
import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import nextflow.util.Duration

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration as JDuration

/**
 * HTTP client for the Notion REST API (version 2025-09-03).
 *
 * <p>The {@code 2025-09-03} version introduced the <em>data source</em> concept:
 * a single database can now contain multiple data sources (one per "view-backed"
 * table). Older versions return HTTP 400 when creating a page in a database
 * that was split into multiple data sources by a user action in the Notion UI.
 * This plugin therefore targets the first version that supports data sources
 * natively and uses {@code parent: {data_source_id: ...}} everywhere.</p>
 *
 * <p>Uses {@link java.net.http.HttpClient} (JDK 11+) so that PATCH requests
 * work natively — {@link HttpURLConnection} does not support PATCH.</p>
 *
 * <p><b>Fail-safe:</b> every public method logs and returns {@code null}/empty
 * on any error.</p>
 *
 * <p><b>Retry policy:</b> transient failures — HTTP 429 rate-limit, HTTP
 * 502/503/504 server errors, and {@link java.io.IOException}s from the HTTP
 * client (connection resets, DNS hiccups, read timeouts) — are retried up to
 * {@link #MAX_RETRIES} times. When the server provides a {@code Retry-After}
 * header that wait is honoured (capped at 60s) with a small jitter; otherwise
 * the client falls back to exponential backoff (500ms → 1s → 2s …, capped at
 * 10s) with ±50% jitter to avoid thundering-herd retries across concurrent
 * runs sharing one integration token. Permanent failures (401, 403, 4xx other
 * than 429) short-circuit without retrying.</p>
 */
@Slf4j
@CompileStatic
class DefaultNotionClient implements NotionClient {

    static final String API_BASE = 'https://api.notion.com/v1'
    static final String NOTION_VERSION = '2025-09-03'
    static final int MAX_RETRIES = 3

    private final String token
    private final JDuration connectTimeout
    private final JDuration readTimeout
    private final boolean dryRun
    private final HttpClient httpClient
    /** Set to true after a 401/403/non-retryable 404 — all subsequent requests short-circuit to null. */
    private volatile boolean permanentlyFailed = false

    DefaultNotionClient(String token, Duration connectTimeout, Duration readTimeout, boolean dryRun = false) {
        this.token = token
        this.connectTimeout = JDuration.ofMillis(connectTimeout.toMillis())
        this.readTimeout = JDuration.ofMillis(readTimeout.toMillis())
        this.dryRun = dryRun
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.connectTimeout)
                .build()
    }

    @Override
    Map createDatabase(Map body) {
        return request('POST', '/databases', body)
    }

    @Override
    Map createPage(Map body) {
        return request('POST', '/pages', body)
    }

    @Override
    Map updatePage(String pageId, Map body) {
        if (!pageId) return null
        return request('PATCH', "/pages/${pageId}", body)
    }

    @Override
    Map updateBlock(String blockId, Map body) {
        if (!blockId) return null
        return request('PATCH', "/blocks/${blockId}", body)
    }

    @Override
    Map appendBlockChildren(String blockId, List<Map> children) {
        if (!blockId || !children) return null
        return request('PATCH', "/blocks/${blockId}/children", [children: children])
    }

    @Override
    List<Map> getBlockChildren(String blockId) {
        if (!blockId) return []
        def out = [] as List<Map>
        def cursor = null as String
        int safety = 20  // paranoid pagination cap
        while (safety-- > 0) {
            def path = "/blocks/${blockId}/children?page_size=100" + (cursor ? "&start_cursor=${cursor}" : '')
            def resp = request('GET', path.toString(), null)
            if (resp == null) break
            def results = (resp.results as List) ?: []
            out.addAll(results as List<Map>)
            if (!(resp.has_more as Boolean)) break
            cursor = resp.next_cursor as String
            if (!cursor) break
        }
        return out
    }

    @Override
    Map getDatabase(String databaseId) {
        if (!databaseId) return null
        return request('GET', "/databases/${databaseId}", null)
    }

    @Override
    boolean deleteBlock(String blockId) {
        if (!blockId) return false
        def r = request('DELETE', "/blocks/${blockId}", null)
        return r != null
    }

    @Override
    List<Map> listViews(String databaseId) {
        if (!databaseId) return []
        def resp = request('GET', "/views?database_id=${databaseId}", null)
        if (resp == null) return []
        return (resp.results as List<Map>) ?: []
    }

    @Override
    Map createView(Map body) {
        return request('POST', '/views', body)
    }

    @Override
    Map updateView(String viewId, Map body) {
        if (!viewId) return null
        return request('PATCH', "/views/${viewId}", body)
    }

    @Override
    Map getDataSource(String dataSourceId) {
        if (!dataSourceId) return null
        return request('GET', "/data_sources/${dataSourceId}", null)
    }

    // ─── internals ────────────────────────────────────────────────────────

    protected Map request(String method, String path, Map body) {
        if (permanentlyFailed) return null
        if (dryRun) {
            log.info "nf-notion [dry-run] ${method} ${path}\n${body != null ? new JsonBuilder(body).toPrettyString() : '(no body)'}"
            return [:]
        }

        int attempt = 0
        while (true) {
            try {
                return doRequest(method, path, body)
            }
            catch (RetryableException re) {
                attempt++
                if (attempt > MAX_RETRIES) {
                    log.warn "nf-notion: ${method} ${path} giving up after ${MAX_RETRIES} retries — ${re.reason}"
                    return null
                }
                long waitMs = computeBackoffMillis(re, attempt)
                log.debug "nf-notion: retrying ${method} ${path} in ${waitMs}ms (attempt ${attempt}/${MAX_RETRIES}, ${re.reason})"
                try { Thread.sleep(waitMs) }
                catch (InterruptedException ie) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            catch (Exception e) {
                log.warn "nf-notion: ${method} ${path} failed: ${e.message}"
                log.debug('nf-notion: request failure', e)
                return null
            }
        }
    }

    /**
     * Compute the sleep in milliseconds before the next retry. Honours a
     * server-provided {@code Retry-After} (capped at 60s) plus a little jitter;
     * otherwise uses exponential backoff of 500ms · 2^(attempt-1) capped at 10s,
     * with ±50% jitter. Protected so tests can override and return 0 to keep the
     * suite fast.
     */
    protected long computeBackoffMillis(RetryableException re, int attempt) {
        if (re.retryAfterSeconds > 0) {
            long capped = Math.min(re.retryAfterSeconds, 60) * 1000L
            return capped + jitterMillis(500L)
        }
        int shift = Math.min(attempt - 1, 5)
        long base = Math.min(500L * (1L << shift), 10_000L)
        return base + jitterMillis((long)(base / 2L))
    }

    private static long jitterMillis(long range) {
        return range <= 0L ? 0L : (long)(Math.random() * range)
    }

    protected Map doRequest(String method, String path, Map body) {
        def builder = HttpRequest.newBuilder()
                .uri(URI.create(API_BASE + path))
                .timeout(readTimeout)
                .header('Authorization', 'Bearer ' + token)
                .header('Notion-Version', NOTION_VERSION)
                .header('Accept', 'application/json')

        def publisher = body != null
                ? HttpRequest.BodyPublishers.ofString(new JsonBuilder(body).toString())
                : HttpRequest.BodyPublishers.noBody()

        if (body != null) builder = builder.header('Content-Type', 'application/json')
        builder = builder.method(method, publisher)

        HttpResponse<String> response
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }
        catch (java.io.IOException ioe) {
            // Connection reset, DNS failure, read timeout, etc. — transient at the
            // network layer; retry with backoff rather than blowing up the run.
            throw new RetryableException(0, "network error (${ioe.class.simpleName}): ${ioe.message}")
        }

        int code = response.statusCode()

        if (code == 429) {
            throw new RetryableException(parseRetryAfterSeconds(response), '429 rate-limited')
        }
        if (code == 502 || code == 503 || code == 504) {
            // Notion occasionally 502s / 503s under load; Retry-After may or may not
            // be set. Treat as transient — backoff kicks in on the null case.
            throw new RetryableException(parseRetryAfterSeconds(response), "${code} transient server error")
        }

        def text = response.body() ?: ''
        if (code < 200 || code >= 300) {
            logApiError(method, path, code, text)
            return null
        }
        if (!text) return [:]
        return new JsonSlurper().parseText(text) as Map
    }

    private static int parseRetryAfterSeconds(HttpResponse<String> response) {
        def raw = response.headers().firstValue('Retry-After').orElse(null)
        if (!raw) return 0
        try { return Integer.parseInt(raw.trim()) } catch (NumberFormatException ignore) { return 0 }
    }

    private void logApiError(String method, String path, int code, String text) {
        String summary = null
        try {
            if (text) {
                def parsed = new JsonSlurper().parseText(text) as Map
                summary = "${parsed.code ?: 'error'}: ${parsed.message ?: text}"
            }
        } catch (Exception ignore) {
            summary = text
        }
        if (code == 401) {
            log.warn "nf-notion: 401 unauthorized on ${method} ${path} — check the integration token (notion.token); disabling plugin for this run"
            permanentlyFailed = true
        } else if (code == 403) {
            log.warn "nf-notion: 403 forbidden on ${method} ${path} — share the page with your Notion integration (⋯ → Connections → Add); disabling plugin for this run"
            permanentlyFailed = true
        } else if (code == 404) {
            log.warn "nf-notion: 404 not-found on ${method} ${path} — check parentPage / databaseId, or share the resource with the integration"
        } else {
            log.warn "nf-notion: HTTP ${code} on ${method} ${path} — ${summary}"
        }
    }

    /** Visible for tests. */
    protected boolean isPermanentlyFailed() { return permanentlyFailed }

    /**
     * Signal from {@link #doRequest} that the call failed transiently and should
     * be retried. {@code retryAfterSeconds} comes from the server's
     * {@code Retry-After} header when present (0 otherwise, meaning "use backoff").
     * {@code reason} is a short human-readable tag included in retry log lines
     * so operators can distinguish rate-limits from server flakes from network
     * blips. Package-private so tests can simulate each retry cause.
     */
    @groovy.transform.PackageScope
    static class RetryableException extends RuntimeException {
        final int retryAfterSeconds
        final String reason
        RetryableException(int retryAfterSeconds, String reason) {
            super(reason)
            this.retryAfterSeconds = retryAfterSeconds
            this.reason = reason
        }
    }
}
