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

    // ─── retry-with-backoff ────────────────────────────────────────────────

    /**
     * Harness that drives the retry loop via a scripted sequence of
     * {@code doRequest} outcomes. {@code computeBackoffMillis} is forced to 0
     * so the suite stays fast regardless of attempt count.
     */
    private static DefaultNotionClient clientWithScript(List<Object> script) {
        def it = script.iterator()
        return new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map doRequest(String m, String p, Map b) {
                def next = it.next()
                if (next instanceof Throwable) throw (Throwable) next
                return (Map) next
            }
            @Override protected long computeBackoffMillis(DefaultNotionClient.RetryableException re, int attempt) {
                return 0L
            }
        }
    }

    def 'request retries on 429 and succeeds on subsequent attempt'() {
        given:
        def script = [
                new DefaultNotionClient.RetryableException(0, '429 rate-limited'),
                new DefaultNotionClient.RetryableException(0, '429 rate-limited'),
                [id: 'ok'] as Map
        ]
        def c = clientWithScript(script)

        expect:
        c.createPage([foo: 'bar']) == [id: 'ok']
    }

    def 'request retries on 503 and succeeds on subsequent attempt'() {
        given:
        def c = clientWithScript([
                new DefaultNotionClient.RetryableException(0, '503 transient server error'),
                [id: 'ok'] as Map
        ])

        expect:
        c.getDatabase('db-1') == [id: 'ok']
    }

    def 'request retries on network IOException wrapped as RetryableException'() {
        given:
        def c = clientWithScript([
                new DefaultNotionClient.RetryableException(0, 'network error (ConnectException): refused'),
                [id: 'ok'] as Map
        ])

        expect:
        c.updateBlock('b1', [paragraph: [:]]) == [id: 'ok']
    }

    def 'request gives up after MAX_RETRIES on persistent transient failure'() {
        given:
        // 1 initial attempt + 3 retries = 4 failures total; 5th element would succeed
        // but must never be consumed because we should bail after MAX_RETRIES.
        def fail = new DefaultNotionClient.RetryableException(0, '503 transient server error')
        def c = clientWithScript([fail, fail, fail, fail, [id: 'never'] as Map])

        expect:
        c.createPage([:]) == null
    }

    def 'request passes non-retryable exceptions through to the fail-safe catch and returns null'() {
        given:
        def c = clientWithScript([new RuntimeException('boom')])

        expect:
        c.createPage([:]) == null
    }

    def 'computeBackoffMillis honours Retry-After when set and caps at 60s'() {
        given:
        def c = new DefaultNotionClient('tok', D, D, false)

        when: 'server sent Retry-After: 3'
        def short_ = c.computeBackoffMillis(new DefaultNotionClient.RetryableException(3, '429'), 1)

        then:
        // 3s + up to 500ms jitter
        short_ >= 3_000L
        short_ <= 3_500L

        when: 'server sent Retry-After: 90 — capped at 60s'
        def capped = c.computeBackoffMillis(new DefaultNotionClient.RetryableException(90, '429'), 1)

        then:
        capped >= 60_000L
        capped <= 60_500L
    }

    def 'computeBackoffMillis uses exponential backoff when no Retry-After is provided'() {
        given:
        def c = new DefaultNotionClient('tok', D, D, false)
        def noHint = new DefaultNotionClient.RetryableException(0, '503')

        expect:
        // attempt 1 → base 500ms + up to 250ms jitter → [500, 750)
        // attempt 2 → base 1000ms + up to 500ms jitter → [1000, 1500)
        // attempt 3 → base 2000ms + up to 1000ms jitter → [2000, 3000)
        // attempt 10 → base capped at 10000ms + up to 5000ms jitter → [10000, 15000)
        def a1 = c.computeBackoffMillis(noHint, 1)
        def a2 = c.computeBackoffMillis(noHint, 2)
        def a3 = c.computeBackoffMillis(noHint, 3)
        def a10 = c.computeBackoffMillis(noHint, 10)
        a1 >= 500 && a1 < 750
        a2 >= 1_000 && a2 < 1_500
        a3 >= 2_000 && a3 < 3_000
        a10 >= 10_000 && a10 < 15_000   // capped, never grows unbounded
    }

    def 'interrupted during retry sleep returns null and restores the interrupt flag'() {
        given:
        // Real Thread.sleep (computeBackoffMillis returns non-zero). We interrupt
        // the current thread BEFORE the call so sleep() throws immediately.
        def c = new DefaultNotionClient('tok', D, D, false) {
            @Override protected Map doRequest(String m, String p, Map b) {
                throw new DefaultNotionClient.RetryableException(1, '429 rate-limited')
            }
        }
        Thread.currentThread().interrupt()

        when:
        def result = c.createPage([:])

        then:
        result == null
        Thread.interrupted()   // clears + asserts the interrupt flag was set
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
