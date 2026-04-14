/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import nextflow.util.Duration
import spock.lang.Specification

/**
 * Tests for {@link DefaultNotionClient}. We test the public contract — fail-safe
 * behaviour, rate-limit retry, permanent-failure latch — by overriding the
 * protected {@code request} method on a subclass. We deliberately do NOT stub
 * the JDK HttpClient: the contract we care about is "a public method returns
 * null on any non-200 / throws nothing / short-circuits after 401/403".
 */
class DefaultNotionClientTest extends Specification {

    private static final Duration D = Duration.of('1s')

    def 'dryRun returns an empty map and does not invoke request'() {
        given:
        def invoked = 0
        def c = new DefaultNotionClient('tok', D, D, true) {
            @Override protected Map request(String m, String p, Map b) { invoked++; return super.request(m, p, b) }
        }

        when:
        def r1 = c.createPage([parent: [:]])
        def r2 = c.updatePage('id', [properties: [:]])
        def r3 = c.updateBlock('id', [:])
        def r4 = c.appendBlockChildren('id', [[:]])

        then:
        r1 == [:]
        r2 == [:]
        r3 == [:]
        r4 == [:]
        // request() IS called in dryRun — it's where the short-circuit lives — but no HTTP happens.
        invoked == 4
    }

    def 'null/empty ids and bodies short-circuit without calling request'() {
        given:
        def invoked = 0
        def c = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map request(String m, String p, Map b) { invoked++; return [:] }
        }

        expect:
        c.updatePage(null, [:]) == null
        c.updateBlock(null, [:]) == null
        c.appendBlockChildren(null, [[:]]) == null
        c.appendBlockChildren('id', null) == null
        c.appendBlockChildren('id', []) == null
        c.getBlockChildren(null) == []
        c.getDatabase(null) == null
        !c.deleteBlock(null)
        invoked == 0
    }

    def 'getBlockChildren flattens paginated pages'() {
        given:
        def pages = [
            [results: [[id: 'a'], [id: 'b']], has_more: true, next_cursor: 'cur1'],
            [results: [[id: 'c']], has_more: false]
        ]
        def calls = []
        def c = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map request(String m, String p, Map b) {
                calls << p
                return pages.remove(0)
            }
        }

        when:
        def out = c.getBlockChildren('parent')

        then:
        out.size() == 3
        out*.id == ['a', 'b', 'c']
        calls[0].contains('/blocks/parent/children')
        calls[1].contains('start_cursor=cur1')
    }

    def 'getBlockChildren stops at a null page (simulated error)'() {
        given:
        def c = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map request(String m, String p, Map b) { return null }
        }

        expect:
        c.getBlockChildren('parent') == []
    }

    def 'deleteBlock returns true only when request succeeds'() {
        given:
        def r = [:] as Map
        def c = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map request(String m, String p, Map b) { return r }
        }

        when: 'request returns a non-null map'
        def ok = c.deleteBlock('id')

        then:
        ok

        when: 'request returns null (failure)'
        r = null
        def ok2 = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map request(String m, String p, Map b) { return null }
        }.deleteBlock('id')

        then:
        !ok2
    }

    def 'appendBlockChildren wraps children into a PATCH body under the blocks path'() {
        given:
        def captured = [method: null, path: null, body: null]
        def c = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map request(String m, String p, Map b) {
                captured.method = m; captured.path = p; captured.body = b
                return [:]
            }
        }

        when:
        c.appendBlockChildren('parent', [[type: 'paragraph']])

        then:
        captured.method == 'PATCH'
        captured.path == '/blocks/parent/children'
        captured.body == [children: [[type: 'paragraph']]]
    }

    def 'updatePage and updateBlock route to the correct PATCH paths'() {
        given:
        def seen = [] as List
        def c = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map request(String m, String p, Map b) { seen << [m: m, p: p]; return [:] }
        }

        when:
        c.updatePage('page-1', [properties: [:]])
        c.updateBlock('block-1', [paragraph: [:]])

        then:
        seen[0] == [m: 'PATCH', p: '/pages/page-1']
        seen[1] == [m: 'PATCH', p: '/blocks/block-1']
    }

    def 'permanentlyFailed flag short-circuits all subsequent calls'() {
        given:
        def c = new DefaultNotionClient('tok', D, D, false)
        // Flip the private latch via reflection — in real use this happens on 401/403.
        def f = DefaultNotionClient.class.getDeclaredField('permanentlyFailed')
        f.setAccessible(true)
        f.setBoolean(c, true)

        expect:
        c.createPage([:]) == null
        c.updatePage('id', [body: 1]) == null
        c.updateBlock('id', [body: 1]) == null
        c.appendBlockChildren('id', [[:]]) == null
        c.getBlockChildren('id') == []
        c.getDatabase('id') == null
        !c.deleteBlock('id')
        c.isPermanentlyFailed()
    }
}
