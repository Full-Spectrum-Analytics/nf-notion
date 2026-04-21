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

/**
 * Locates (or creates) the "Nextflow Runs" database used to track runs, and
 * resolves the <em>data source</em> ID within it that page creation needs.
 *
 * <p>Resolution order for the database:</p>
 * <ol>
 *   <li>If {@code databaseId} is configured, use it directly (user opted in).</li>
 *   <li>Otherwise list children of {@code parentPage}, pick the first
 *       {@code child_database} whose title matches {@code databaseName}.</li>
 *   <li>Otherwise create a new database under {@code parentPage}.</li>
 * </ol>
 *
 * <p>Once the database is known we call {@code GET /databases/{id}} and return
 * {@code data_sources[0].id}. In the Notion {@code 2025-09-03}+ data model one
 * database may own several data sources (one per "table view" added in the UI);
 * we use the first, which is the database's original/primary data source. New
 * databases created via {@link NotionPageBuilder#buildDatabaseSchema} start with
 * exactly one data source.</p>
 *
 * <p>Returns {@code null} on any failure — the plugin silently disables itself.</p>
 */
@Slf4j
@CompileStatic
class NotionDatabaseManager {

    private final NotionClient client

    NotionDatabaseManager(NotionClient client) {
        this.client = client
    }

    /**
     * Resolves the {@code data_source_id} to use as the parent when creating
     * pages for this run. See class javadoc for resolution order.
     */
    String resolveDataSourceId(String parentPage, String databaseId, String databaseName, String preferredChart) {
        boolean[] created = [false]
        def dbId = resolveDatabaseId(parentPage, databaseId, databaseName, created)
        if (!dbId) return null
        def dsId = firstDataSourceId(dbId)
        if (dsId && created[0]) {
            configureDefaultView(dbId, dsId, preferredChart)
        }
        return dsId
    }

    private String resolveDatabaseId(String parentPage, String databaseId, String databaseName, boolean[] createdOut) {
        if (databaseId) {
            log.debug "nf-notion: using configured databaseId=${databaseId}"
            return databaseId
        }
        if (!parentPage) {
            log.warn 'nf-notion: neither parentPage nor databaseId is configured — cannot resolve database'
            return null
        }

        def existing = findExistingDatabase(parentPage, databaseName)
        if (existing) {
            log.info "nf-notion: found existing database '${databaseName}' (${existing}) under parent page"
            return existing
        }

        log.info "nf-notion: creating new database '${databaseName}' under parent page ${parentPage}"
        def created = client.createDatabase(NotionPageBuilder.buildDatabaseSchema(databaseName, parentPage))
        if (!created) {
            log.warn "nf-notion: failed to create database '${databaseName}' — plugin disabled for this run"
            return null
        }
        createdOut[0] = true
        return created.id as String
    }

    private String firstDataSourceId(String databaseId) {
        def db = client.getDatabase(databaseId)
        if (!db) {
            log.warn "nf-notion: could not fetch database ${databaseId} — plugin disabled for this run"
            return null
        }
        def sources = db.data_sources as List
        if (!sources) {
            log.warn "nf-notion: database ${databaseId} has no data_sources in its response — plugin disabled for this run"
            return null
        }
        def first = sources[0] as Map
        def id = first?.id as String
        if (!id) {
            log.warn "nf-notion: data_sources[0] has no id — plugin disabled for this run"
            return null
        }
        if (sources.size() > 1) {
            log.info "nf-notion: database has ${sources.size()} data sources; using the first (${id})"
        } else {
            log.debug "nf-notion: resolved data source ${id} for database ${databaseId}"
        }
        return id
    }

    /**
     * Configures the default table view's column order and creates additional
     * views (timeline, calendar, charts) for the newly created database.
     * Best-effort — failures only produce a debug log; the database is still
     * usable with Notion's default alphabetical column order.
     */
    private void configureDefaultView(String databaseId, String dataSourceId, String preferredChart) {
        try {
            // Property IDs live on the data source object (GET /data_sources/{id})
            def ds = client.getDataSource(dataSourceId)
            if (!ds) return
            def dsProps = ds.properties as Map
            if (!dsProps) {
                log.debug 'nf-notion: data source has no properties — skipping view configuration'
                return
            }
            def propIds = [:] as Map<String, String>
            extractPropertyIds(dsProps, propIds)
            if (!propIds) {
                log.debug 'nf-notion: could not extract property IDs — skipping view configuration'
                return
            }

            // 1. Configure the default table view's column order
            configureTableColumnOrder(databaseId, propIds)

            // 2. Create additional views (timeline, calendar, charts)
            createAdditionalViews(databaseId, dataSourceId, propIds, preferredChart)

            // 3. Create the dashboard + widgets (enterprise-tier feature, best-effort).
            //    Free-tier workspaces reject the dashboard POST — the standalone
            //    chart views created above remain as the visible fallback.
            createDashboard(databaseId, dataSourceId, propIds)

        } catch (Exception e) {
            log.debug "nf-notion: view configuration failed (non-fatal): ${e.message}"
        }
    }

    private void configureTableColumnOrder(String databaseId, Map<String, String> propIds) {
        def views = client.listViews(databaseId)
        if (!views) {
            log.debug 'nf-notion: no views found for database — skipping column order'
            return
        }
        def defaultView = views[0] as Map
        def viewId = defaultView?.id as String
        if (!viewId) return

        def viewProps = [] as List<Map>
        for (String colName : NotionPageBuilder.COLUMN_ORDER) {
            def propId = propIds[colName]
            if (propId) {
                viewProps << [property_id: propId, visible: true]
            }
        }
        if (!viewProps) return

        client.updateView(viewId, [
            configuration: [
                type      : 'table',
                properties: viewProps
            ]
        ])
        log.debug "nf-notion: configured default view column order for database ${databaseId}"
    }

    private void createAdditionalViews(String databaseId, String dataSourceId,
                                       Map<String, String> propIds, String preferredChart) {
        def viewPayloads = NotionPageBuilder.buildAdditionalViews(databaseId, dataSourceId, propIds, preferredChart)
        int created = 0
        for (Map payload : viewPayloads) {
            try {
                def result = client.createView(payload)
                if (result) {
                    created++
                    log.debug "nf-notion: created view '${payload.name}'"
                } else {
                    log.debug "nf-notion: failed to create view '${payload.name}' — skipping"
                }
            } catch (Exception e) {
                log.debug "nf-notion: failed to create view '${payload.name}': ${e.message}"
            }
        }
        if (created > 0) {
            log.info "nf-notion: created ${created} additional view${created > 1 ? 's' : ''} (Timeline, Calendar, Chart)"
        }
    }

    /**
     * Creates a top-level dashboard view and attaches chart + trend widgets to it.
     * Dashboards are a paid-plan Notion feature; on free-tier workspaces the
     * {@code POST /views} call with {@code type=dashboard} is rejected. This
     * method swallows that failure — the free-tier standalone chart views already
     * created by {@link #createAdditionalViews} remain the visible fallback.
     */
    private void createDashboard(String databaseId, String dataSourceId, Map<String, String> propIds) {
        def dashboard
        try {
            dashboard = client.createView(NotionPageBuilder.buildDashboardPayload(databaseId, dataSourceId))
        } catch (Exception e) {
            log.debug "nf-notion: dashboard creation failed (non-fatal, likely free-tier workspace): ${e.message}"
            return
        }
        if (!dashboard) {
            log.debug 'nf-notion: dashboard not created (likely free-tier workspace) — standalone chart views remain available'
            return
        }
        def dashboardId = dashboard.id as String
        if (!dashboardId) {
            log.debug 'nf-notion: dashboard response missing id — skipping widget creation'
            return
        }

        def widgetPayloads = NotionPageBuilder.buildDashboardWidgets(dashboardId, dataSourceId, propIds)
        int created = 0
        for (Map payload : widgetPayloads) {
            try {
                def result = client.createView(payload)
                if (result) {
                    created++
                    log.debug "nf-notion: created dashboard widget '${payload.name}'"
                } else {
                    log.debug "nf-notion: failed to create dashboard widget '${payload.name}' — skipping"
                }
            } catch (Exception e) {
                log.debug "nf-notion: failed to create dashboard widget '${payload.name}': ${e.message}"
            }
        }
        log.info "nf-notion: created dashboard with ${created} widget${created == 1 ? '' : 's'}"
    }

    private static void extractPropertyIds(Map rawProps, Map<String, String> out) {
        for (Map.Entry entry : rawProps.entrySet()) {
            def name = entry.key as String
            def val = entry.value as Map
            def id = val?.id as String
            if (id) out[name] = id
        }
    }

    String findExistingDatabase(String parentPage, String databaseName) {
        def children = client.getBlockChildren(parentPage) ?: []
        for (Map child : children) {
            if (child.type != 'child_database') continue
            def title = extractChildDatabaseTitle(child)
            if (title == databaseName) return child.id as String
        }
        return null
    }

    private static String extractChildDatabaseTitle(Map child) {
        def cd = child.child_database as Map
        if (!cd) return null
        def raw = cd.title
        if (raw instanceof String) return raw
        if (raw instanceof List && raw) {
            def first = raw[0] as Map
            return (first?.plain_text ?: ((first?.text as Map)?.content)) as String
        }
        return null
    }
}
