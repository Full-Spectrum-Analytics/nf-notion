/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import spock.lang.Specification

class NotionDatabaseManagerTest extends Specification {

    def 'resolveDataSourceId returns first data source id when databaseId is configured'() {
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId(null, 'db-configured', 'Nextflow Runs', 'status')

        then:
        1 * client.getDatabase('db-configured') >> [
            id: 'db-configured',
            data_sources: [[id: 'ds-1', name: 'Main']]
        ]
        id == 'ds-1'
    }

    def 'resolveDataSourceId finds existing child database under parent page and returns its data source'() {
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId('parent-page-1', null, 'Nextflow Runs', 'status')

        then:
        1 * client.getBlockChildren('parent-page-1') >> [
            [id: 'b1', type: 'paragraph'],
            [id: 'b2', type: 'child_database', child_database: [title: 'Other DB']],
            [id: 'b3', type: 'child_database', child_database: [title: 'Nextflow Runs']]
        ]
        1 * client.getDatabase('b3') >> [id: 'b3', data_sources: [[id: 'ds-b3', name: 'Main']]]
        id == 'ds-b3'
    }

    def 'resolveDataSourceId creates a new database when none exists and configures the default view'() {
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId('parent-page-1', null, 'Nextflow Runs', 'status')

        then:
        1 * client.getBlockChildren('parent-page-1') >> []
        1 * client.createDatabase({ Map body ->
            def initial = body.initial_data_source as Map
            def props = initial?.properties as Map
            ((body.parent as Map).page_id == 'parent-page-1') &&
            props != null &&
            props.containsKey('Status') &&
            props.containsKey('Duration (min)')
        }) >> [id: 'db-new']
        1 * client.getDatabase('db-new') >> [id: 'db-new', data_sources: [[id: 'ds-new', name: 'Main']]]
        // View configuration: getDataSource for property IDs, listViews + updateView
        1 * client.getDataSource('ds-new') >> [
            id: 'ds-new',
            properties: [
                'Run ID'         : [id: 'title', type: 'title'],
                'Pipeline'       : [id: 'p1',    type: 'select'],
                'Revision'       : [id: 'p2',    type: 'rich_text'],
                'Status'         : [id: 'p3',    type: 'select'],
                'Started'        : [id: 'p4',    type: 'date'],
                'Ended'          : [id: 'p5',    type: 'date'],
                'Duration (min)' : [id: 'p6',    type: 'number'],
                'Tasks total'    : [id: 'p7',    type: 'number'],
                'Tasks succeeded': [id: 'p8',    type: 'number'],
                'Tasks failed'   : [id: 'p9',    type: 'number'],
                'Tasks cached'   : [id: 'p10',   type: 'number'],
                'Launch user'    : [id: 'p11',   type: 'rich_text']
            ]
        ]
        1 * client.listViews('db-new') >> [[id: 'view-1', type: 'table']]
        1 * client.updateView('view-1', { Map body ->
            def props = (body.configuration as Map)?.properties as List
            // All 12 columns present in our desired order
            props?.size() == 12 &&
            (props[0] as Map).property_id == 'title' &&
            (props[1] as Map).property_id == 'p1'
        }) >> [id: 'view-1']
        // Additional views: timeline, calendar, 1 chart (preferred) = 3 createView calls.
        // The non-preferred chart is omitted — that breakdown already appears as a
        // dashboard widget, so we don't duplicate it as a standalone view.
        3 * client.createView({ Map body ->
            body.database_id == 'db-new' && body.data_source_id == 'ds-new' && body.type != 'dashboard'
        }) >> [id: 'view-new']
        // Dashboard creation (enterprise-tier): 1 top-level dashboard view
        1 * client.createView({ Map body ->
            body.database_id == 'db-new' && body.type == 'dashboard'
        }) >> [id: 'dashboard-1']
        // Dashboard widgets (all property IDs present): 5 widget views, each via view_id
        5 * client.createView({ Map body ->
            body.view_id == 'dashboard-1' && body.data_source_id == 'ds-new' && !body.containsKey('database_id')
        }) >> [id: 'widget-new']
        id == 'ds-new'
    }

    def 'resolveDataSourceId continues gracefully when dashboard creation is rejected (free tier)'() {
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId('parent-page-1', null, 'Nextflow Runs', 'status')

        then:
        1 * client.getBlockChildren('parent-page-1') >> []
        1 * client.createDatabase(_) >> [id: 'db-new']
        1 * client.getDatabase('db-new') >> [id: 'db-new', data_sources: [[id: 'ds-new', name: 'Main']]]
        1 * client.getDataSource('ds-new') >> [
            id: 'ds-new',
            properties: [
                'Run ID'         : [id: 'title', type: 'title'],
                'Status'         : [id: 'p3',    type: 'select'],
                'Started'        : [id: 'p4',    type: 'date'],
                'Pipeline'       : [id: 'p1',    type: 'select'],
                'Duration (min)' : [id: 'p6',    type: 'number']
            ]
        ]
        1 * client.listViews('db-new') >> [[id: 'view-1', type: 'table']]
        1 * client.updateView('view-1', _) >> [id: 'view-1']
        // Non-dashboard additional views succeed
        (1.._) * client.createView({ Map body -> body.type != 'dashboard' }) >> [id: 'view-ok']
        // Dashboard creation returns null (simulating a free-tier 400)
        1 * client.createView({ Map body -> body.type == 'dashboard' }) >> null
        // No widget posts should follow a null dashboard
        0 * client.createView({ Map body -> body.containsKey('view_id') })
        id == 'ds-new'
    }

    def 'resolveDataSourceId returns null when create fails'() {
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId('parent-page-1', null, 'Nextflow Runs', 'status')

        then:
        1 * client.getBlockChildren('parent-page-1') >> []
        1 * client.createDatabase(_) >> null
        0 * client.getDatabase(_)
        id == null
    }

    def 'resolveDataSourceId picks the first data source when database has multiple'() {
        // Simulates the user adding a second table view in the Notion UI — Notion
        // materialises it as a second data source under the same database.
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId(null, 'db-multi', 'ignored', 'status')

        then:
        1 * client.getDatabase('db-multi') >> [
            id: 'db-multi',
            data_sources: [
                [id: 'ds-primary',   name: 'Main'],
                [id: 'ds-secondary', name: 'New view'],
            ]
        ]
        id == 'ds-primary'
    }

    def 'resolveDataSourceId returns null when data_sources array is missing or empty'() {
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId(null, 'db-bad', 'ignored', 'status')

        then:
        1 * client.getDatabase('db-bad') >> [id: 'db-bad']
        id == null
    }

    def 'resolveDataSourceId returns null when getDatabase fails'() {
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.resolveDataSourceId(null, 'db-gone', 'ignored', 'status')

        then:
        1 * client.getDatabase('db-gone') >> null
        id == null
    }

    def 'findExistingDatabase treats child_database title as string'() {
        // Notion sometimes returns title as a plain string, sometimes as a rich_text array.
        given:
        def client = Mock(NotionClient)
        def mgr = new NotionDatabaseManager(client)

        when:
        def id = mgr.findExistingDatabase('parent', 'Nextflow Runs')

        then:
        1 * client.getBlockChildren('parent') >> [
            [id: 'b1', type: 'child_database',
                child_database: [title: [[plain_text: 'Nextflow Runs']]]]
        ]
        id == 'b1'
    }
}
