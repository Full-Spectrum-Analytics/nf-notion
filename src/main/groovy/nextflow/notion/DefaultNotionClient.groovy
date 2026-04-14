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
 * on any error. Rate-limit responses (HTTP 429) are retried up to
 * {@link #MAX_RETRIES} times honouring the {@code Retry-After} header.</p>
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
                def result = doRequest(method, path, body)
                if (result != null) return result
            }
            catch (RateLimitException rle) {
                attempt++
                if (attempt > MAX_RETRIES) {
                    log.warn "nf-notion: rate-limited after ${MAX_RETRIES} retries — giving up on ${method} ${path}"
                    return null
                }
                def wait = rle.retryAfterSeconds > 0 ? rle.retryAfterSeconds : attempt
                log.debug "nf-notion: 429 rate-limit, sleeping ${wait}s before retry ${attempt}/${MAX_RETRIES}"
                try { Thread.sleep(wait * 1000L) } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt()
                    return null
                }
                continue
            }
            catch (Exception e) {
                log.warn "nf-notion: ${method} ${path} failed: ${e.message}"
                log.debug('nf-notion: request failure', e)
                return null
            }
            return null
        }
    }

    private Map doRequest(String method, String path, Map body) {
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

        def response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        int code = response.statusCode()

        if (code == 429) {
            def retryAfter = response.headers().firstValue('Retry-After').orElse(null)
            int seconds = 0
            try { seconds = retryAfter ? Integer.parseInt(retryAfter) : 0 } catch (NumberFormatException ignore) {}
            throw new RateLimitException(seconds)
        }

        def text = response.body() ?: ''

        if (code < 200 || code >= 300) {
            logApiError(method, path, code, text)
            return null
        }
        if (!text) return [:]
        return new JsonSlurper().parseText(text) as Map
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

    /** Internal signal used to retry on HTTP 429. */
    private static class RateLimitException extends RuntimeException {
        final int retryAfterSeconds
        RateLimitException(int retryAfterSeconds) { this.retryAfterSeconds = retryAfterSeconds }
    }
}
