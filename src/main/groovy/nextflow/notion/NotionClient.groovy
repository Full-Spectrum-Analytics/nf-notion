/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import groovy.transform.CompileStatic

/**
 * Thin abstraction over the handful of Notion REST endpoints we use.
 *
 * <p>Exists primarily so {@link NotionObserver} and {@link NotionDatabaseManager}
 * can be unit-tested without touching HTTP. The {@link DefaultNotionClient}
 * is the only production implementation.</p>
 *
 * <p><b>Error-handling contract:</b> implementations are fail-safe. Every method
 * either returns a successful result or {@code null} on any failure (after
 * logging). No method ever throws — the plugin must never bubble exceptions
 * into a running workflow.</p>
 */
@CompileStatic
interface NotionClient {

    /** {@code POST /databases}. Returns the created database object, or null on error. */
    Map createDatabase(Map body)

    /** {@code POST /pages}. Returns the created page object, or null on error. */
    Map createPage(Map body)

    /** {@code PATCH /pages/{page_id}}. Returns the updated page object, or null on error. */
    Map updatePage(String pageId, Map body)

    /** {@code PATCH /blocks/{block_id}}. Returns the updated block, or null on error. */
    Map updateBlock(String blockId, Map body)

    /**
     * {@code PATCH /blocks/{block_id}/children}. Returns the response, or null on error.
     * Notion caps this at 100 children per call — callers must pre-chunk via
     * {@link NotionPageBuilder#chunkBlocks(java.util.List)}.
     */
    Map appendBlockChildren(String blockId, List<Map> children)

    /**
     * {@code GET /blocks/{block_id}/children} — paginated; returns all children flattened.
     * Empty list on error or empty result.
     */
    List<Map> getBlockChildren(String blockId)

    /** {@code GET /databases/{database_id}} — returns the database object, or null on error. */
    Map getDatabase(String databaseId)

    /** {@code DELETE /blocks/{block_id}} — archives the block. Returns {@code true} on success. */
    boolean deleteBlock(String blockId)

    /**
     * {@code GET /views?database_id={id}} — returns all views for a database.
     * Empty list on error or empty result.
     */
    List<Map> listViews(String databaseId)

    /** {@code POST /views} — creates a new view (table, timeline, chart, etc.). Returns the view, or null. */
    Map createView(Map body)

    /** {@code PATCH /views/{view_id}} — updates a view's configuration. Returns the view, or null. */
    Map updateView(String viewId, Map body)

    /** {@code GET /data_sources/{data_source_id}} — returns the data source object, or null on error. */
    Map getDataSource(String dataSourceId)
}
