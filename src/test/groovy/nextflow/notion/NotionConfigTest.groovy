/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import nextflow.Session
import nextflow.util.Duration
import spock.lang.Specification

class NotionConfigTest extends Specification {

    private Session mockSession(Map cfg) {
        def session = Mock(Session)
        session.getConfig() >> cfg
        return session
    }

    def 'returns null when notion block is absent'() {
        when:
        def config = NotionConfig.from(mockSession([:]))

        then:
        config == null
    }

    def 'returns null when explicitly disabled'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [enabled: false, token: 'secret_abc', parentPage: 'p1']]))

        then:
        config == null
    }

    def 'returns null when token missing'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [parentPage: 'p1']]))

        then:
        config == null
    }

    def 'returns null when neither parentPage nor databaseId provided'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [token: 'secret_abc']]))

        then:
        config == null
    }

    def 'returns null when both parentPage and databaseId provided'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [
                token     : 'secret_abc',
                parentPage: 'p1',
                databaseId: 'd1'
        ]]))

        then:
        config == null
    }

    def 'parses minimal config with parentPage'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [
                token     : 'secret_abc',
                parentPage: 'page-123'
        ]]))

        then:
        config != null
        config.enabled
        config.token == 'secret_abc'
        config.parentPage == 'page-123'
        config.databaseId == null
        config.databaseName == 'Nextflow Runs'
        config.updateInterval == Duration.of('15s')
        config.connectTimeout == Duration.of('5s')
        config.readTimeout == Duration.of('30s')
        config.stderrLines == 50
        config.maxErrors == 10
        !config.includeConfig
        !config.dryRun
    }

    def 'parses minimal config with databaseId'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [
                token     : 'secret_abc',
                databaseId: 'db-xyz'
        ]]))

        then:
        config != null
        config.databaseId == 'db-xyz'
        config.parentPage == null
    }

    def 'parses full config with overrides'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [
                token         : 'secret_abc',
                parentPage    : 'page-123',
                databaseName  : 'My Runs',
                updateInterval: '30s',
                connectTimeout: '2s',
                readTimeout   : '20s',
                stderrLines   : 200,
                maxErrors     : 5,
                includeConfig : true,
                dryRun        : true
        ]]))

        then:
        config.databaseName == 'My Runs'
        config.updateInterval == Duration.of('30s')
        config.connectTimeout == Duration.of('2s')
        config.readTimeout == Duration.of('20s')
        config.stderrLines == 200
        config.maxErrors == 5
        config.includeConfig
        config.dryRun
    }

    def 'accepts Duration objects for interval fields'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [
                token         : 'secret_abc',
                parentPage    : 'page-123',
                updateInterval: Duration.of('45s')
        ]]))

        then:
        config.updateInterval == Duration.of('45s')
    }

    def 'trims surrounding whitespace from token and page ids'() {
        when:
        def config = NotionConfig.from(mockSession([notion: [
                token     : '  secret_abc  ',
                parentPage: ' page-123 '
        ]]))

        then:
        config.token == 'secret_abc'
        config.parentPage == 'page-123'
    }

    def 'isConfigured reports true for valid config'() {
        expect:
        NotionConfig.from(mockSession([notion: [token: 't', parentPage: 'p']])).isConfigured()
    }

    def 'toString masks the token'() {
        when:
        def str = NotionConfig.from(mockSession([notion: [token: 'secret_abc', parentPage: 'p']])).toString()

        then:
        !str.contains('secret_abc')
        str.contains('***')
    }
}
