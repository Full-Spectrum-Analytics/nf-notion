/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import nextflow.Session
import nextflow.processor.TaskHandler
import nextflow.trace.TraceRecord
import spock.lang.Specification

class NotionObserverTest extends Specification {

    private TraceRecord trace(Map values = [:]) {
        def t = new TraceRecord()
        values.each { k, v -> t.put(k as String, v) }
        return t
    }

    private NotionConfig minimalConfig() {
        def session = Mock(Session)
        session.getConfig() >> [notion: [token: 't', parentPage: 'p']]
        return NotionConfig.from(session)
    }

    def 'onProcessSubmit increments submitted counter'() {
        given:
        def observer = new NotionObserver()
        observer.state = new RunState()

        when:
        observer.onProcessSubmit(Mock(TaskHandler), trace([process: 'ALIGN']))

        then:
        observer.state.submitted.get() == 1
    }

    def 'onProcessComplete with status COMPLETED increments succeeded'() {
        given:
        def observer = new NotionObserver()
        observer.state = new RunState()

        when:
        observer.onProcessComplete(Mock(TaskHandler), trace([process: 'ALIGN', status: 'COMPLETED']))

        then:
        observer.state.succeeded.get() == 1
        observer.state.failed.get() == 0
        observer.state.completed.get() == 1
        observer.state.perProcess['ALIGN'][0] == 1   // succeeded slot
    }

    def 'onProcessComplete with status FAILED increments failed and captures FailedTask'() {
        given:
        def observer = new NotionObserver()
        observer.state = new RunState()

        when:
        observer.onProcessComplete(Mock(TaskHandler),
                trace([process: 'QUANT', status: 'FAILED', exit: 137, workdir: '/w/x']))

        then:
        observer.state.succeeded.get() == 0
        observer.state.failed.get() == 1
        observer.state.completed.get() == 1
        observer.state.failures.size() == 1
        observer.state.failures[0].process == 'QUANT'
        observer.state.failures[0].exitCode == 137
        observer.state.failures[0].workDir == '/w/x'
    }

    def 'onProcessCached increments cached'() {
        given:
        def observer = new NotionObserver()
        observer.state = new RunState()

        when:
        observer.onProcessCached(Mock(TaskHandler), trace([process: 'ALIGN', status: 'CACHED']))

        then:
        observer.state.cached.get() == 1
        observer.state.perProcess['ALIGN'][2] == 1   // cached slot
    }

    def 'observer methods are fail-safe when client throws'() {
        given:
        def observer = new NotionObserver()
        def state = new RunState(pageId: 'p', statusCalloutBlockId: 's', progressParagraphBlockId: 'pr')
        observer.state = state
        observer.client = Stub(NotionClient) {
            updateBlock(_, _) >> { throw new RuntimeException('network down') }
            updatePage(_, _) >> { throw new RuntimeException('network down') }
            appendBlockChildren(_, _) >> { throw new RuntimeException('network down') }
        }
        observer.config = minimalConfig()

        when:
        observer.onProcessSubmit(Mock(TaskHandler), trace([process: 'A']))
        observer.onProcessComplete(Mock(TaskHandler), trace([process: 'A', status: 'COMPLETED']))
        observer.sendLiveUpdateNow()

        then:
        noExceptionThrown()
    }

    def 'onProcessComplete is a no-op when state not initialised'() {
        given:
        def observer = new NotionObserver()
        // state left as null — onFlowCreate failed or never ran

        when:
        observer.onProcessSubmit(Mock(TaskHandler), trace([process: 'A']))
        observer.onProcessComplete(Mock(TaskHandler), trace([process: 'A', status: 'COMPLETED']))

        then:
        noExceptionThrown()
    }

    def 'capBytes passes through short content unchanged'() {
        expect:
        NotionObserver.capBytes('hello', 100) == 'hello'
        NotionObserver.capBytes(null, 100) == null
        NotionObserver.capBytes('', 100) == ''
    }

    def 'capBytes trims oversized content to the tail and adds a marker'() {
        given:
        def big = 'a' * 20_000

        when:
        def capped = NotionObserver.capBytes(big, 8 * 1024)

        then:
        capped.startsWith('…(truncated, kept last 8192 bytes)')
        capped.endsWith('aaaa')
        // Marker + tail must fit roughly into 8192 + small overhead, not the original 20000.
        capped.length() < 8_500
    }

    def 'capBytes preserves UTF-8 boundaries when trimming'() {
        given:
        // Repeating multi-byte glyph so the cut will likely fall mid-codepoint.
        def big = '😀' * 3000

        when:
        def capped = NotionObserver.capBytes(big, 1024)

        then:
        // No replacement char means we advanced past the partial continuation bytes.
        !capped.contains('\uFFFD')
        capped.getBytes('UTF-8').length <= (1024 + 64)  // tolerate UTF-8 boundary skew + marker bytes
    }

    def 'disabled state skips API calls'() {
        given:
        def observer = new NotionObserver()
        def state = new RunState(pageId: 'p', statusCalloutBlockId: 's', progressParagraphBlockId: 'pr',
                disabled: true, startTimeMillis: System.currentTimeMillis())
        observer.state = state
        def client = Mock(NotionClient)
        observer.client = client
        observer.config = minimalConfig()

        when:
        observer.sendLiveUpdateNow()

        then:
        0 * client.updateBlock(_, _)
    }

    // ─── onFlowComplete: success, failure, cancellation paths ─────────────

    private NotionObserver observerForComplete(NotionClient client, RunState state, Boolean sessionSuccess) {
        def observer = new NotionObserver()
        observer.client = client
        observer.state = state
        observer.config = minimalConfig()
        def session = Mock(Session)
        // A tiny stand-in for WorkflowMetadata exposing just the properties the
        // observer reads via `.getProperty('success')` / `.stats`.
        def meta = new FakeMeta(success: sessionSuccess)
        session.getWorkflowMetadata() >> meta
        observer.session = session
        return observer
    }

    static class FakeMeta {
        Boolean success
        Object stats
        Object getProperty(String name) {
            if (name == 'success') return success
            if (name == 'stats') return stats
            return null
        }
    }

    def 'onFlowComplete patches callout, progress, page properties, and page icon on success'() {
        given:
        def client = Mock(NotionClient)
        def state = new RunState(pageId: 'p', statusCalloutBlockId: 'sc', progressParagraphBlockId: 'pp',
                startTimeMillis: System.currentTimeMillis() - 10_000)
        state.submitted.set(3); state.succeeded.set(3); state.completed.set(3)
        def observer = observerForComplete(client, state, true)

        when:
        observer.onFlowComplete()

        then:
        1 * client.updateBlock('sc', { (it.callout as Map).rich_text[0].text.content.toString().startsWith('Succeeded') })
        1 * client.updateBlock('pp', _)
        1 * client.updatePage('p', { ((it.properties as Map)['Status'] as Map).select.name == 'Succeeded' })
        1 * client.updatePage('p', { (it.icon as Map) == [type: 'emoji', emoji: RunStatus.SUCCEEDED.emoji] })
        0 * client.appendBlockChildren(_, _)
    }

    def 'onFlowComplete resolves status=Failed when failures recorded'() {
        given:
        def client = Mock(NotionClient)
        def state = new RunState(pageId: 'p', statusCalloutBlockId: 'sc', progressParagraphBlockId: 'pp',
                startTimeMillis: System.currentTimeMillis() - 5_000)
        state.submitted.set(2); state.succeeded.set(1); state.failed.set(1); state.completed.set(2)
        state.failures << new FailedTask(process: 'P', exitCode: 1, workDir: '/w')
        def observer = observerForComplete(client, state, false)

        when:
        observer.onFlowComplete()

        then:
        1 * client.updatePage('p', { ((it.properties as Map)['Status'] as Map).select.name == 'Failed' })
        1 * client.updatePage('p', { (it.icon as Map).emoji == RunStatus.FAILED.emoji })
        1 * client.appendBlockChildren('p', _)   // error blocks appended
        1 * client.updateBlock('sc', _)
        1 * client.updateBlock('pp', _)
    }

    def 'onFlowComplete resolves status=Cancelled when success is not true and no failures'() {
        // success=null (no workflowMetadata) and zero failures → cancelled
        given:
        def client = Mock(NotionClient)
        def state = new RunState(pageId: 'p', statusCalloutBlockId: 'sc', progressParagraphBlockId: 'pp',
                startTimeMillis: System.currentTimeMillis() - 3_000)
        state.submitted.set(2); state.succeeded.set(1); state.completed.set(1)
        def session = Mock(Session)
        session.getWorkflowMetadata() >> null
        def observer = new NotionObserver()
        observer.client = client; observer.state = state; observer.config = minimalConfig()
        observer.session = session

        when:
        observer.onFlowComplete()

        then:
        1 * client.updatePage('p', { ((it.properties as Map)['Status'] as Map).select.name == 'Cancelled' })
        1 * client.updatePage('p', { (it.icon as Map).emoji == RunStatus.CANCELLED.emoji })
        0 * client.appendBlockChildren(_, _)  // no failures, no error section
    }


    def 'onFlowComplete populates per-process toggle by deleting placeholder then appending'() {
        given:
        def client = Mock(NotionClient)
        def state = new RunState(pageId: 'p', statusCalloutBlockId: 'sc', progressParagraphBlockId: 'pp',
                perProcessToggleBlockId: 'tg', perProcessPlaceholderBlockId: 'ph',
                startTimeMillis: System.currentTimeMillis() - 1_000)
        state.submitted.set(2); state.succeeded.set(2); state.completed.set(2)
        state.recordProcess('A', 0)
        state.recordProcess('B', 0)
        def observer = observerForComplete(client, state, true)

        when:
        observer.onFlowComplete()

        then:
        1 * client.deleteBlock('ph') >> true
        // New layout: one table block containing a header row + one row per process.
        1 * client.appendBlockChildren('tg', { List blocks ->
            blocks.size() == 1 &&
            (blocks[0] as Map).type == 'table' &&
            (((blocks[0] as Map).table as Map).children as List).size() == 3  // header + 2 rows
        })
    }

    // ─── live-update throttling ───────────────────────────────────────────

    def 'sendLiveUpdateNow patches both live blocks and advances lastUpdateMs'() {
        given:
        def client = Mock(NotionClient)
        def state = new RunState(pageId: 'p', statusCalloutBlockId: 'sc', progressParagraphBlockId: 'pp',
                startTimeMillis: System.currentTimeMillis() - 2_000)
        state.submitted.set(5); state.completed.set(2); state.succeeded.set(2)
        def observer = new NotionObserver()
        observer.client = client
        observer.state = state
        observer.config = minimalConfig()

        when:
        observer.sendLiveUpdateNow()

        then:
        1 * client.updateBlock('sc', { ((it.callout as Map).rich_text[0].text.content.toString()).contains('Running') })
        1 * client.updateBlock('pp', { body ->
            // Progress paragraph now renders a colored bar + percent line + stats line
            // across multiple rich_text segments; scan them all for the Submitted counter.
            def rt = (body.paragraph as Map).rich_text as List
            rt.any { (((it as Map).text as Map).content as String).contains('Submitted: 5') }
        })
    }

    def 'onProcessComplete treats non-zero exit as failed even if status says COMPLETED'() {
        given:
        def observer = new NotionObserver()
        observer.state = new RunState()

        when:
        observer.onProcessComplete(Mock(TaskHandler),
                trace([process: 'P', status: 'COMPLETED', exit: 137, workdir: '/w']))

        then:
        observer.state.failed.get() == 1
        observer.state.succeeded.get() == 0
        observer.state.failures.size() == 1
    }
}

