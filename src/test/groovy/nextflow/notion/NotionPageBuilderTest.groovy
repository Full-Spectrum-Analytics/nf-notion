/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import spock.lang.Specification

class NotionPageBuilderTest extends Specification {

    def 'buildDatabaseSchema wraps properties in initial_data_source (Notion 2025-09-03+)'() {
        when:
        def payload = NotionPageBuilder.buildDatabaseSchema('Nextflow Runs', 'parent-page-id')

        then:
        payload.parent == [type: 'page_id', page_id: 'parent-page-id']
        (payload.title as List).size() == 1
        ((payload.title as List)[0] as Map).text.content == 'Nextflow Runs'
        // Under the 2025-09-03 API the schema lives under initial_data_source, not at the top level
        !payload.containsKey('properties')
        payload.initial_data_source instanceof Map

        def props = (payload.initial_data_source as Map).properties as Map
        // Run ID is the title property (always pinned first in Notion table views)
        props['Run ID'] == [title: [:]]
        !props.containsKey('Name')   // no redundant Name column

        // Column order matches desired layout: Run ID, Pipeline, Revision, Status, ...
        def keys = (props as LinkedHashMap).keySet().toList()
        keys == ['Run ID', 'Pipeline', 'Revision', 'Status', 'Started', 'Ended',
                 'Duration (min)', 'Tasks total', 'Tasks succeeded', 'Tasks failed',
                 'Tasks cached', 'Launch user']

        props['Pipeline'] == [select: [:]]
        props['Revision'] == [rich_text: [:]]
        (props['Status'] as Map).select != null
        def statusOptions = ((props['Status'] as Map).select as Map).options as List
        statusOptions.collect { (it as Map).name } == ['Running', 'Succeeded', 'Failed', 'Cancelled']
        statusOptions.collect { (it as Map).color } == ['blue', 'green', 'red', 'gray']
        props['Started'] == [date: [:]]
        props['Ended'] == [date: [:]]
        props['Duration (min)'] == [number: [format: 'number']]
        props['Tasks total'] == [number: [format: 'number']]
        props['Tasks succeeded'] == [number: [format: 'number']]
        props['Tasks failed'] == [number: [format: 'number']]
        props['Tasks cached'] == [number: [format: 'number']]
        props['Launch user'] == [rich_text: [:]]
    }

    def 'buildInitialPagePayload sets parent + properties + children'() {
        given:
        def info = new RunInfo(
                pipelineName: 'nf-core/rnaseq',
                runName: 'happy_mendel',
                revision: 'abc1234',
                launchUser: 'evan',
                startIso: '2026-04-13T10:00:00+01:00',
                commandLine: 'nextflow run main.nf',
                workDir: '/work',
                outputDir: '/out',
                projectDir: '/proj',
                nextflowVersion: '24.10.0'
        )

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('ds-123', info, false)

        then:
        payload.parent == [type: 'data_source_id', data_source_id: 'ds-123']
        def props = payload.properties as Map
        // Run ID is the title property, populated with the run name
        ((props['Run ID'] as Map).title as List).size() == 1
        ((((props['Run ID'] as Map).title as List)[0] as Map).text as Map).content == 'happy_mendel'
        !props.containsKey('Name')   // removed — redundant with Run ID + Pipeline columns

        ((props['Status'] as Map).select as Map).name == 'Running'
        ((props['Pipeline'] as Map).select as Map).name == 'nf-core/rnaseq'
        ((props['Started'] as Map).date as Map).start == '2026-04-13T10:00:00+01:00'

        def children = payload.children as List
        // [0] status callout, [1] Overview heading, [2] overview table, [3] divider,
        // [4] Progress heading, [5] progress paragraph, [then] toggles
        (children[0] as Map).type == 'callout'
        ((children[0] as Map).callout as Map).color == 'blue_background'

        def hasProgressHeading = children.any { (it as Map).type == 'heading_2' &&
                ((((it as Map).heading_2 as Map).rich_text as List)[0] as Map).text.content == 'Progress' }
        hasProgressHeading

        def hasOverviewHeading = children.any { (it as Map).type == 'heading_2' &&
                ((((it as Map).heading_2 as Map).rich_text as List)[0] as Map).text.content == 'Overview' }
        hasOverviewHeading

        // Overview is rendered as a 2-column table block, not a list of paragraphs
        def overviewTable = children.find { (it as Map).type == 'table' } as Map
        overviewTable != null
        (overviewTable.table as Map).table_width == 2

        // Per-process + command line toggles present
        def toggleLabels = children.findAll { (it as Map).type == 'toggle' }
                .collect { ((((it as Map).toggle as Map).rich_text as List)[0] as Map).text.content }
        toggleLabels.contains('Per-process details')
        toggleLabels.contains('Command line')

        // Config toggle NOT present (includeConfig=false)
        !toggleLabels.contains('Configuration')

        // At least one divider block between sections
        children.any { (it as Map).type == 'divider' }
    }

    def 'overview table holds text fields; paths are rendered as separate code blocks for copy affordance'() {
        given:
        def info = new RunInfo(
                pipelineName: 'nf-core/rnaseq',
                revision: 'abc1234',
                nextflowVersion: '24.10.0',
                launchUser: 'evan',
                startIso: '2026-04-13T10:00:00+01:00',
                projectDir: '/proj',
                workDir: '/work',
                outputDir: '/out'
        )

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('ds', info, false)
        def children = payload.children as List
        def table = children.find { (it as Map).type == 'table' } as Map
        def rows = (table.table as Map).children as List

        then:
        // Table now holds only the 5 non-path fields; paths moved out of the table.
        rows.size() == 5
        def labels = rows.collect { row ->
            def cell = ((((row as Map).table_row as Map).cells as List)[0] as List)[0] as Map
            (cell.text as Map).content as String
        }
        labels.any { it.contains('Pipeline') }
        labels.any { it.contains('Started') }
        !labels.any { it.contains('Work dir') }
        // Label cells remain bold
        rows.every { row ->
            def cell = ((((row as Map).table_row as Map).cells as List)[0] as List)[0] as Map
            (cell.annotations as Map)?.bold == true
        }

        // Each path is a label paragraph followed by a plain-text code block, so the
        // Notion UI renders a hover "copy" button beside each value.
        def codeBlocks = children.findAll { (it as Map).type == 'code' }
        def pathCodeBlocks = codeBlocks.findAll { ((it as Map).code as Map).language == 'plain text' }
        pathCodeBlocks.size() == 3
        def pathValues = pathCodeBlocks.collect { (((it as Map).code as Map).rich_text as List)[0].text.content }
        pathValues.contains('/proj')
        pathValues.contains('/work')
        pathValues.contains('/out')

        // The paragraph immediately preceding the first path code block is the label paragraph
        def tableIdx = children.findIndexOf { (it as Map).type == 'table' }
        def labelParagraph = children[tableIdx + 1] as Map
        labelParagraph.type == 'paragraph'
        def labelRt = (labelParagraph.paragraph as Map).rich_text as List
        def labelText = labelRt.collect { ((it as Map).text as Map).content as String }.join('')
        labelText.contains('Project dir')
        // Label is bold + gray for a caption-like feel
        def boldPart = labelRt.find { ((it as Map).annotations as Map)?.bold == true } as Map
        (boldPart.annotations as Map).color == 'gray'
    }

    def 'overview skips path blocks when paths are null'() {
        given:
        def info = new RunInfo(pipelineName: 'p', startIso: '2026-04-13T10:00:00+01:00')

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('ds', info, false)
        def children = payload.children as List

        then:
        // No plain-text code blocks emitted when projectDir/workDir/outputDir are all null
        !children.any { (it as Map).type == 'code' &&
                        ((it as Map).code as Map).language == 'plain text' }
    }

    def 'overview table emits a friendly fallback row when RunInfo has no fields'() {
        given:
        def info = new RunInfo()   // all nulls

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('ds', info, false)
        def table = (payload.children as List).find { (it as Map).type == 'table' } as Map
        def rows = (table.table as Map).children as List

        then:
        rows.size() == 1
        def cells = ((rows[0] as Map).table_row as Map).cells as List
        ((((cells[0] as List)[0] as Map).text as Map).content as String).contains('Run metadata')
    }

    def 'per-process placeholder is a soft gray callout, not a plain paragraph'() {
        given:
        def info = new RunInfo(pipelineName: 'foo')

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('ds', info, false)
        def toggle = (payload.children as List).find { (it as Map).type == 'toggle' &&
                ((((it as Map).toggle as Map).rich_text as List)[0] as Map).text.content == 'Per-process details' } as Map
        def child = ((toggle.toggle as Map).children as List)[0] as Map

        then:
        child.type == 'callout'
        ((child.callout as Map).color == 'gray_background')
        ((((child.callout as Map).rich_text as List)[0] as Map).text as Map).content.toString().contains('when the run completes')
    }

    def 'buildInitialPagePayload includes Seqera bookmark when URL set'() {
        given:
        def info = new RunInfo(
                pipelineName: 'p', runName: 'r',
                startIso: '2026-04-13T10:00:00+01:00',
                seqeraRunUrl: 'https://tower.example.com/runs/123'
        )

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('db-1', info, false)

        then:
        def children = payload.children as List
        def bookmark = children.find { (it as Map).type == 'bookmark' } as Map
        bookmark != null
        (bookmark.bookmark as Map).url == 'https://tower.example.com/runs/123'
    }

    def 'buildInitialPagePayload omits bookmark when Tower URL null'() {
        given:
        def info = new RunInfo(pipelineName: 'p', runName: 'r', startIso: '2026-04-13T10:00:00+01:00')

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('db-1', info, false)

        then:
        !((payload.children as List).any { (it as Map).type == 'bookmark' })
    }

    def 'buildInitialPagePayload adds Configuration toggle when includeConfig + excerpt set'() {
        given:
        def info = new RunInfo(
                pipelineName: 'p', runName: 'r',
                startIso: '2026-04-13T10:00:00+01:00',
                configExcerpt: 'process.cpus = 4'
        )

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('db-1', info, true)

        then:
        def children = payload.children as List
        def toggleLabels = children.findAll { (it as Map).type == 'toggle' }
                .collect { ((((it as Map).toggle as Map).rich_text as List)[0] as Map).text.content }
        toggleLabels.contains('Configuration')
    }

    def 'buildStatusCalloutUpdate renders emoji + color + progress line for running'() {
        given:
        def counts = new ProgressCounts(submitted: 10, succeeded: 4, failed: 0, cached: 0, completed: 4)

        when:
        def payload = NotionPageBuilder.buildStatusCalloutUpdate(RunStatus.RUNNING, counts, 90_000L)

        then:
        def callout = payload.callout as Map
        callout.color == 'blue_background'
        (callout.icon as Map).emoji == '🟡'

        def text = (((callout.rich_text as List)[0] as Map).text as Map).content as String
        text.contains('Running')
        text.contains('4 of 10')
        text.contains('40%')
        text.contains('elapsed')
        // ETA was intentionally removed — never attempt to estimate remaining time
        !text.contains('ETA')
    }

    def 'buildStatusCalloutUpdate renders label-only when no tasks submitted yet'() {
        given:
        def counts = new ProgressCounts(submitted: 0, succeeded: 0, failed: 0, cached: 0, completed: 0)

        when:
        def payload = NotionPageBuilder.buildStatusCalloutUpdate(RunStatus.RUNNING, counts, 0L)

        then:
        def text = (((payload.callout as Map).rich_text as List)[0] as Map).text.content as String
        !text.contains('ETA')
        !text.contains('tasks complete')
    }

    def 'buildStatusCalloutUpdate reflects terminal states'() {
        when:
        def succeeded = NotionPageBuilder.buildStatusCalloutUpdate(
                RunStatus.SUCCEEDED,
                new ProgressCounts(submitted: 3, succeeded: 3, failed: 0, cached: 0, completed: 3),
                120_000L)
        def failed = NotionPageBuilder.buildStatusCalloutUpdate(
                RunStatus.FAILED,
                new ProgressCounts(submitted: 3, succeeded: 1, failed: 2, cached: 0, completed: 3),
                120_000L)

        then:
        ((succeeded.callout as Map).icon as Map).emoji == '🟢'
        (succeeded.callout as Map).color == 'green_background'
        ((failed.callout as Map).icon as Map).emoji == '🔴'
        (failed.callout as Map).color == 'red_background'
    }

    def 'buildProgressParagraphUpdate renders colored bar + percent + all four counters'() {
        given:
        def counts = new ProgressCounts(submitted: 10, succeeded: 5, failed: 2, cached: 1, completed: 8)

        when:
        def payload = NotionPageBuilder.buildProgressParagraphUpdate(counts)

        then:
        def rt = (payload.paragraph as Map).rich_text as List
        // Concatenate all segments so we can assert on full rendered content regardless of segmentation.
        def full = rt.collect { (((it as Map).text as Map).content as String) }.join('')
        full.contains('Submitted: 10')
        full.contains('Succeeded: 5')
        full.contains('Cached: 1')
        full.contains('Failed: 2')
        // Visual bar: filled + empty characters together add up to the fixed width (20).
        def barChars = full.findAll(/[█░]/).size()
        barChars == 20
        // Percent label present
        full.contains('80%')
        // Filled bar is colored red when any task has failed
        rt.any { def seg = it as Map
            def ann = seg.annotations as Map
            (((seg.text as Map).content as String).contains('█')) && ann?.color == 'red' }
    }

    def 'buildProgressParagraphUpdate colors the filled bar green when no failures'() {
        given:
        def counts = new ProgressCounts(submitted: 10, succeeded: 5, failed: 0, cached: 0, completed: 5)

        when:
        def payload = NotionPageBuilder.buildProgressParagraphUpdate(counts)

        then:
        def rt = (payload.paragraph as Map).rich_text as List
        rt.any { def seg = it as Map
            def ann = seg.annotations as Map
            (((seg.text as Map).content as String).contains('█')) && ann?.color == 'green' }
    }

    def 'buildProgressParagraphUpdate handles zero-total counts without error'() {
        given:
        def counts = new ProgressCounts()

        when:
        def payload = NotionPageBuilder.buildProgressParagraphUpdate(counts)

        then:
        def rt = (payload.paragraph as Map).rich_text as List
        def full = rt.collect { (((it as Map).text as Map).content as String) }.join('')
        full.contains('0%')
        full.contains('0 of 0 tasks')
        // No filled bar characters — only empty-bar segment and text
        !full.contains('█')
    }

    def 'buildErrorBlocks emits intro callout + one toggle per task with metadata table + stderr code'() {
        given:
        def tasks = [
                new FailedTask(process: 'ALIGN', taskName: 'ALIGN (1)', exitCode: 1, attempt: 1,
                               workDir: '/w/aa', durationMillis: 45_000L, stderrTail: 'boom'),
                new FailedTask(process: 'QUANT', taskName: 'QUANT (3)', exitCode: 137, attempt: 1,
                               workDir: '/w/bb', durationMillis: 120_000L, stderrTail: 'oom')
        ]

        when:
        def blocks = NotionPageBuilder.buildErrorBlocks(tasks, 10)

        then:
        blocks.size() == 4   // heading + callout + 2 toggles
        (blocks[0] as Map).type == 'heading_2'
        (blocks[1] as Map).type == 'callout'
        ((blocks[1] as Map).callout as Map).color == 'red_background'

        def toggles = blocks.findAll { (it as Map).type == 'toggle' }
        toggles.size() == 2

        // First toggle — generic failure
        def t1 = (toggles[0] as Map).toggle as Map
        def t1Title = (t1.rich_text as List).collect { (((it as Map).text as Map).content as String) }.join('')
        t1Title.startsWith('❌')
        t1Title.contains('ALIGN')
        t1Title.contains('exit 1')
        t1Title.contains('45s')

        // Toggle children: metadata table + shell code block
        def t1Children = t1.children as List
        (t1Children[0] as Map).type == 'table'
        ((t1Children[0] as Map).table as Map).table_width == 2
        def t1Code = (t1Children[1] as Map)
        t1Code.type == 'code'
        (t1Code.code as Map).language == 'shell'
        (((t1Code.code as Map).rich_text as List)[0] as Map).text.content == 'boom'

        // Second toggle — exit 137 → OOM icon
        def t2Title = ((toggles[1] as Map).toggle as Map).rich_text as List
        def t2Joined = t2Title.collect { (((it as Map).text as Map).content as String) }.join('')
        t2Joined.startsWith('🧠')
        t2Joined.contains('exit 137')
        t2Joined.contains('2m 0s')
    }

    def 'errorIconFor maps exit codes to semantic icons'() {
        expect:
        NotionPageBuilder.errorIconFor(exit) == icon

        where:
        exit | icon
        137  | '🧠'
        124  | '⏰'
        143  | '🛑'
        1    | '❌'
        null | '❌'
    }

    def 'buildErrorBlocks caps at maxErrors and adds summary paragraph'() {
        given:
        def tasks = (1..15).collect { i ->
            new FailedTask(process: "P$i" as String, exitCode: 1, workDir: "/w/$i" as String, stderrTail: 's')
        }

        when:
        def blocks = NotionPageBuilder.buildErrorBlocks(tasks, 3)

        then:
        blocks.findAll { (it as Map).type == 'toggle' }.size() == 3
        def summary = blocks.find { (it as Map).type == 'paragraph' } as Map
        summary != null
        def summaryText = (((summary.paragraph as Map).rich_text as List)[0] as Map).text.content as String
        summaryText.contains('12')   // 15 - 3 omitted
    }

    def 'splitRichText splits strings over 2000 chars into multiple text objects'() {
        given:
        def big = 'a' * 5000

        when:
        def parts = NotionPageBuilder.splitRichText(big)

        then:
        parts.size() == 3
        (parts[0] as Map).type == 'text'
        ((parts[0] as Map).text as Map).content.toString().length() == 2000
        ((parts[1] as Map).text as Map).content.toString().length() == 2000
        ((parts[2] as Map).text as Map).content.toString().length() == 1000
    }

    def 'splitRichText handles empty and null as empty list'() {
        expect:
        NotionPageBuilder.splitRichText(null) == []
        NotionPageBuilder.splitRichText('') == []
    }

    def 'chunkBlocks splits at 100 items'() {
        given:
        def blocks = (1..250).collect { [type: 'paragraph'] as Map }

        when:
        def chunks = NotionPageBuilder.chunkBlocks(blocks)

        then:
        chunks.size() == 3
        chunks[0].size() == 100
        chunks[1].size() == 100
        chunks[2].size() == 50
    }

    def 'buildFinalPropertiesUpdate sets Status + numeric counts + duration (no Success field)'() {
        given:
        def counts = new ProgressCounts(submitted: 10, succeeded: 8, failed: 2, cached: 0, completed: 10)

        when:
        def payload = NotionPageBuilder.buildFinalPropertiesUpdate(
                RunStatus.FAILED, 5L * 60 * 1000, counts, '2026-04-13T12:34:56+01:00')

        then:
        def props = payload.properties as Map
        ((props['Status'] as Map).select as Map).name == 'Failed'
        !props.containsKey('Success')   // not part of the schema
        (props['Duration (min)'] as Map).number == 5
        (props['Tasks total'] as Map).number == 10
        (props['Tasks succeeded'] as Map).number == 8
        (props['Tasks failed'] as Map).number == 2
        (props['Tasks cached'] as Map).number == 0
        ((props['Ended'] as Map).date as Map).start == '2026-04-13T12:34:56+01:00'
    }

    def 'buildFinalPropertiesUpdate omits Ended when endIso is null'() {
        when:
        def payload = NotionPageBuilder.buildFinalPropertiesUpdate(
                RunStatus.SUCCEEDED, 60_000L, new ProgressCounts(submitted: 1, succeeded: 1, completed: 1), null)

        then:
        def props = payload.properties as Map
        !props.containsKey('Ended')
    }

    def 'buildFinalPropertiesUpdate uses correct Status label for every terminal state'() {
        expect:
        (((NotionPageBuilder.buildFinalPropertiesUpdate(s, 0L, new ProgressCounts()).properties as Map)['Status'] as Map).select as Map).name == label

        where:
        s                     | label
        RunStatus.SUCCEEDED   | 'Succeeded'
        RunStatus.FAILED      | 'Failed'
        RunStatus.CANCELLED   | 'Cancelled'
        RunStatus.RUNNING     | 'Running'
    }

    def 'splitRichText preserves unicode and emoji correctly'() {
        given:
        def input = '¡Hola! 🧬 γενετική — 生物信息学'

        when:
        def parts = NotionPageBuilder.splitRichText(input)

        then:
        parts.size() == 1
        ((parts[0] as Map).text as Map).content == input
    }

    def 'splitRichText handles exact 2000-char boundary'() {
        given:
        def exact = 'x' * 2000

        when:
        def parts = NotionPageBuilder.splitRichText(exact)

        then:
        parts.size() == 1
        ((parts[0] as Map).text as Map).content.toString().length() == 2000
    }

    def 'splitRichText handles 2001-char input with minimal second chunk'() {
        given:
        def content = 'a' * 2001

        when:
        def parts = NotionPageBuilder.splitRichText(content)

        then:
        parts.size() == 2
        ((parts[0] as Map).text as Map).content.toString().length() == 2000
        ((parts[1] as Map).text as Map).content.toString().length() == 1
    }

    def 'chunkBlocks handles empty and exact-100 inputs'() {
        expect:
        NotionPageBuilder.chunkBlocks([] as List<Map>) == []
        NotionPageBuilder.chunkBlocks((1..100).collect { [type: 'paragraph'] as Map }).size() == 1
        NotionPageBuilder.chunkBlocks((1..100).collect { [type: 'paragraph'] as Map })[0].size() == 100
        NotionPageBuilder.chunkBlocks((1..101).collect { [type: 'paragraph'] as Map }).size() == 2
    }

    def 'buildErrorBlocks handles empty list with no code blocks but keeps heading + callout'() {
        when:
        def blocks = NotionPageBuilder.buildErrorBlocks([] as List<FailedTask>, 10)

        then:
        blocks.size() == 2
        (blocks[0] as Map).type == 'heading_2'
        (blocks[1] as Map).type == 'callout'
    }

    def 'buildErrorBlocks at exactly maxErrors shows all, no summary'() {
        given:
        def tasks = (1..10).collect { i ->
            new FailedTask(process: "P$i" as String, exitCode: 1, workDir: '/w', stderrTail: 's')
        }

        when:
        def blocks = NotionPageBuilder.buildErrorBlocks(tasks, 10)

        then:
        blocks.findAll { (it as Map).type == 'toggle' }.size() == 10
        !blocks.any { (it as Map).type == 'paragraph' }   // no summary
    }

    def 'buildErrorBlocks with omitted=1 uses singular phrasing'() {
        given:
        def tasks = (1..4).collect { i ->
            new FailedTask(process: "P$i" as String, exitCode: 1, workDir: '/w', stderrTail: 's')
        }

        when:
        def blocks = NotionPageBuilder.buildErrorBlocks(tasks, 3)

        then:
        def summary = blocks.find { (it as Map).type == 'paragraph' } as Map
        def text = (((summary.paragraph as Map).rich_text as List)[0] as Map).text.content as String
        text.contains('1 more failed task ')   // singular (no 's')
        !text.contains('1 more failed tasks')
    }

    def 'buildErrorBlocks splits oversized stderr across multiple rich_text objects'() {
        given:
        def huge = 'E' * 5000
        def task = new FailedTask(process: 'ALIGN', exitCode: 1, workDir: '/w', stderrTail: huge)

        when:
        def blocks = NotionPageBuilder.buildErrorBlocks([task], 10)
        // The code block is now nested inside the toggle, so drill through.
        def toggle = (blocks.find { (it as Map).type == 'toggle' } as Map).toggle as Map
        def code = (toggle.children as List).find { (it as Map).type == 'code' } as Map

        then:
        def rt = (code.code as Map).rich_text as List
        rt.size() >= 3   // 5000-char stderr → at least 3 chunks of 2000 chars each
        rt.every { ((it as Map).text as Map).content.toString().length() <= 2000 }
    }

    def 'buildInitialPagePayload tolerates mostly-null RunInfo'() {
        given:
        def info = new RunInfo(startIso: '2026-04-13T10:00:00+00:00')

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('db-1', info, false)

        then:
        noExceptionThrown()
        payload.parent != null
        // Run ID title falls back to "-" when runName is null
        def runIdRt = (((payload.properties as Map)['Run ID'] as Map).title as List)
        def runIdText = (((runIdRt[0] as Map).text as Map).content) as String
        runIdText == '-'
    }

    def 'buildStatusCalloutUpdate with 0 total tasks still renders a label-only callout'() {
        when:
        def payload = NotionPageBuilder.buildStatusCalloutUpdate(
                RunStatus.RUNNING, new ProgressCounts(), 0L)

        then:
        def text = (((payload.callout as Map).rich_text as List)[0] as Map).text.content as String
        text == 'Running'
    }

    def 'ProgressCounts.percent clamps to 100 when completed equals submitted'() {
        given:
        def c = new ProgressCounts(submitted: 5, completed: 5)

        expect:
        c.percent() == 100
        c.total() == 5
    }

    def 'formatDuration handles sub-minute, minute+, and hour+ cases'() {
        expect:
        NotionPageBuilder.formatDuration(seconds * 1000L) == formatted

        where:
        seconds  | formatted
        0        | '0s'
        45       | '45s'
        90       | '1m 30s'
        3599     | '59m 59s'
        3600     | '1h 0m'
        7200     | '2h 0m'
        7320     | '2h 2m'
    }

    def 'buildPerProcessToggleChildren handles empty map'() {
        expect:
        NotionPageBuilder.buildPerProcessToggleChildren([:] as Map<String, Map>) == []
    }

    def 'buildPerProcessToggleChildren produces a 3-col table with colored count chips and avg duration'() {
        given:
        def perProcess = [
                'ALIGN': [succeeded: 10, failed: 0, cached: 2, avgMillis: 45_000L, durationCount: 10] as Map,
                'QUANT': [succeeded: 5,  failed: 1, cached: 0, avgMillis: 90_000L, durationCount: 6]  as Map
        ] as Map

        when:
        def children = NotionPageBuilder.buildPerProcessToggleChildren(perProcess)

        then:
        // Single table block (containing header row + one row per process).
        children.size() == 1
        def table = children[0] as Map
        table.type == 'table'
        (table.table as Map).table_width == 3
        def rows = (table.table as Map).children as List
        rows.size() == 3   // header + 2 process rows

        // Header row
        def header = ((rows[0] as Map).table_row as Map).cells as List
        ((header[0] as List)[0] as Map).text.content == 'Process'
        ((header[1] as List)[0] as Map).text.content == 'Outcomes'
        ((header[2] as List)[0] as Map).text.content == 'Avg duration'

        // ALIGN row — name cell is code-styled, all-success means failed chip is gray
        def alignCells = ((rows[1] as Map).table_row as Map).cells as List
        ((alignCells[0] as List)[0] as Map).text.content == 'ALIGN'
        ((alignCells[0] as List)[0] as Map).annotations.code == true
        def alignOutcomes = alignCells[1] as List
        def alignOutcomesText = alignOutcomes.collect { ((it as Map).text as Map).content as String }.join('')
        alignOutcomesText.contains('✅ 10 succeeded')
        alignOutcomesText.contains('❌ 0 failed')
        alignOutcomesText.contains('💾 2 cached')
        // The failed chip has color 'gray' because the count is zero (not bold)
        def failedChip = alignOutcomes.find { ((it as Map).text as Map).content.toString().startsWith('❌') } as Map
        (failedChip.annotations as Map).color == 'gray'
        (failedChip.annotations as Map).bold != true
        ((alignCells[2] as List)[0] as Map).text.content == '45s'

        // QUANT row — 1 failure, so the failed chip is red + bold
        def quantCells = ((rows[2] as Map).table_row as Map).cells as List
        def quantOutcomes = quantCells[1] as List
        def quantFailedChip = quantOutcomes.find { ((it as Map).text as Map).content.toString().startsWith('❌') } as Map
        (quantFailedChip.annotations as Map).color == 'red'
        (quantFailedChip.annotations as Map).bold == true
        ((quantCells[2] as List)[0] as Map).text.content == '1m 30s'
    }

    def 'buildPerProcessToggleChildren renders a gray em-dash when no duration samples exist'() {
        given:
        def perProcess = [
                'CACHED_ONLY': [succeeded: 0, failed: 0, cached: 4, avgMillis: 0L, durationCount: 0] as Map
        ] as Map

        when:
        def children = NotionPageBuilder.buildPerProcessToggleChildren(perProcess)

        then:
        def rows = ((children[0] as Map).table as Map).children as List
        def row = (rows[1] as Map).table_row as Map   // skip the header row
        def avgCell = ((row.cells as List)[2] as List)
        ((avgCell[0] as Map).text as Map).content == '—'
        ((avgCell[0] as Map).annotations as Map).italic == true
    }

    // ─── page icon (set on create, patched on terminal transition) ────────

    def 'buildInitialPagePayload sets page icon to the running emoji'() {
        given:
        def info = new RunInfo(pipelineName: 'p', runName: 'r')

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('db', info, false)

        then:
        payload.icon == [type: 'emoji', emoji: RunStatus.RUNNING.emoji]
    }

    def 'buildPageIconUpdate returns an icon-only patch for each terminal status'() {
        expect:
        NotionPageBuilder.buildPageIconUpdate(s) == [icon: [type: 'emoji', emoji: s.emoji]]

        where:
        s << [RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.RUNNING]
    }

    // ─── select-value sanitization ────────────────────────────────────────

    def 'sanitizeSelectName replaces commas with spaces (Notion rejects commas)'() {
        expect:
        NotionPageBuilder.sanitizeSelectName('a,b,c') == 'a b c'
        NotionPageBuilder.sanitizeSelectName('nf-core/rnaseq') == 'nf-core/rnaseq'
        NotionPageBuilder.sanitizeSelectName(null) == null
        NotionPageBuilder.sanitizeSelectName('') == null
    }

    def 'buildInitialPagePayload sanitizes commas in pipeline name for Pipeline select'() {
        given:
        def info = new RunInfo(pipelineName: 'foo,bar,baz', runName: 'r')

        when:
        def payload = NotionPageBuilder.buildInitialPagePayload('db', info, false)

        then:
        ((((payload.properties as Map)['Pipeline'] as Map).select as Map).name as String) == 'foo bar baz'
    }

    // ─── additional view builders ────────────────────────────────────────

    def 'buildAdditionalViews produces 3 views — timeline, calendar, one chart — when all property IDs are present'() {
        given:
        def propIds = [
            'Started'       : 'p-started',
            'Ended'         : 'p-ended',
            'Status'        : 'p-status',
            'Pipeline'      : 'p-pipeline',
            'Duration (min)': 'p-duration'
        ] as Map<String, String>

        when:
        def views = NotionPageBuilder.buildAdditionalViews('db-1', 'ds-1', propIds, 'status')

        then:
        views.size() == 3
        views.every { (it as Map).database_id == 'db-1' }
        views.every { (it as Map).data_source_id == 'ds-1' }

        // Timeline
        def timeline = views[0] as Map
        timeline.name == 'Timeline'
        timeline.type == 'timeline'
        (timeline.configuration as Map).date_property_id == 'p-started'
        (timeline.configuration as Map).end_date_property_id == 'p-ended'

        // Calendar
        def calendar = views[1] as Map
        calendar.name == 'Calendar'
        calendar.type == 'calendar'
        (calendar.configuration as Map).date_property_id == 'p-started'

        // Only the preferred chart (status) is emitted — the other breakdown lives
        // in the dashboard as a widget, so we avoid duplicating it here.
        def statusChart = views[2] as Map
        statusChart.name == 'Runs by Status'
        statusChart.type == 'chart'
        (statusChart.configuration as Map).chart_type == 'column'
        ((statusChart.configuration as Map).x_axis as Map).property_id == 'p-status'
        ((statusChart.configuration as Map).y_axis as Map).aggregator == 'count'
    }

    def 'buildAdditionalViews emits only the Duration chart when preferredChart=duration'() {
        given:
        def propIds = [
            'Started'       : 'p-started',
            'Ended'         : 'p-ended',
            'Status'        : 'p-status',
            'Pipeline'      : 'p-pipeline',
            'Duration (min)': 'p-duration'
        ] as Map<String, String>

        when:
        def views = NotionPageBuilder.buildAdditionalViews('db-1', 'ds-1', propIds, 'duration')

        then:
        views.size() == 3
        def chart = views[2] as Map
        chart.name == 'Duration by Pipeline'
        // No Runs by Status chart — it's represented in the dashboard widget.
        views.every { (it as Map).name != 'Runs by Status' }
        def dCfg = chart.configuration as Map
        (dCfg.x_axis as Map).property_id == 'p-pipeline'
        (dCfg.y_axis as Map).property_id == 'p-duration'
        (dCfg.stack_by as Map).property_id == 'p-status'
    }

    def 'buildAdditionalViews falls back to Duration chart when preferredChart=status but Status is missing'() {
        given:
        def propIds = [
            'Started'       : 'p-started',
            'Pipeline'      : 'p-pipeline',
            'Duration (min)': 'p-duration'
        ] as Map<String, String>

        when:
        def views = NotionPageBuilder.buildAdditionalViews('db-1', 'ds-1', propIds, 'status')

        then:
        views.size() == 3
        def chart = views[2] as Map
        chart.name == 'Duration by Pipeline'
        // No stack_by since Status is absent
        !(chart.configuration as Map).containsKey('stack_by')
    }

    def 'buildAdditionalViews gracefully omits views when property IDs are missing'() {
        when: 'no property IDs at all'
        def views = NotionPageBuilder.buildAdditionalViews('db', 'ds', [:] as Map<String, String>, 'status')

        then:
        views.isEmpty()
    }

    def 'buildAdditionalViews timeline omits end_date_property_id when Ended is missing'() {
        given:
        def propIds = ['Started': 'p-started'] as Map<String, String>

        when:
        def views = NotionPageBuilder.buildAdditionalViews('db', 'ds', propIds, 'status')

        then:
        views.size() == 2   // timeline + calendar only (no Status or Pipeline → no chart)
        def timeline = views[0] as Map
        timeline.type == 'timeline'
        !(timeline.configuration as Map).containsKey('end_date_property_id')
    }

    // ─── dashboard builders ─────────────────────────────────────────────

    def 'buildDashboardPayload produces a top-level dashboard view on the database'() {
        when:
        def payload = NotionPageBuilder.buildDashboardPayload('db-1', 'ds-1')

        then:
        payload.database_id == 'db-1'
        payload.data_source_id == 'ds-1'
        payload.type == 'dashboard'
        payload.name == 'Dashboard'
        // Widget attachment uses view_id, so the top-level dashboard must NOT carry one.
        !payload.containsKey('view_id')
    }

    def 'buildDashboardWidgets produces 5 widgets when all property IDs are present'() {
        given:
        def propIds = [
            'Started'       : 'p-started',
            'Status'        : 'p-status',
            'Pipeline'      : 'p-pipeline',
            'Duration (min)': 'p-duration',
            'Tasks failed'  : 'p-tasks-failed'
        ] as Map<String, String>

        when:
        def widgets = NotionPageBuilder.buildDashboardWidgets('dash-1', 'ds-1', propIds)

        then:
        widgets.size() == 5
        // All widgets parent on the dashboard's view_id, not the database_id.
        widgets.every { (it as Map).view_id == 'dash-1' }
        widgets.every { (it as Map).data_source_id == 'ds-1' }
        widgets.every { !((it as Map).containsKey('database_id')) }

        // 1. Status donut
        def status = widgets[0] as Map
        status.name == 'Runs by Status'
        (status.configuration as Map).chart_type == 'donut'
        ((status.configuration as Map).x_axis as Map).property_id == 'p-status'
        ((status.configuration as Map).y_axis as Map).aggregator == 'count'

        // 2. Duration by Pipeline (avg, stacked by Status)
        def duration = widgets[1] as Map
        duration.name == 'Duration by Pipeline'
        def dCfg = duration.configuration as Map
        dCfg.chart_type == 'column'
        (dCfg.x_axis as Map).property_id == 'p-pipeline'
        (dCfg.y_axis as Map).property_id == 'p-duration'
        (dCfg.y_axis as Map).aggregator == 'average'
        (dCfg.stack_by as Map).property_id == 'p-status'

        // 3. Run volume over time (weekly count, stacked by status)
        def volume = widgets[2] as Map
        volume.name == 'Run volume (weekly)'
        def vCfg = volume.configuration as Map
        vCfg.chart_type == 'column'
        (vCfg.x_axis as Map).type == 'date'
        (vCfg.x_axis as Map).property_id == 'p-started'
        (vCfg.x_axis as Map).group_by == 'week'
        (vCfg.y_axis as Map).aggregator == 'count'
        (vCfg.stack_by as Map).property_id == 'p-status'

        // 4. Failed tasks trend (monthly sum)
        def failed = widgets[3] as Map
        failed.name == 'Failed tasks (monthly)'
        def fCfg = failed.configuration as Map
        fCfg.chart_type == 'line'
        (fCfg.x_axis as Map).group_by == 'month'
        (fCfg.y_axis as Map).aggregator == 'sum'
        (fCfg.y_axis as Map).property_id == 'p-tasks-failed'

        // 5. Avg duration trend (weekly average)
        def avgDur = widgets[4] as Map
        avgDur.name == 'Avg duration (weekly)'
        def aCfg = avgDur.configuration as Map
        aCfg.chart_type == 'line'
        (aCfg.x_axis as Map).group_by == 'week'
        (aCfg.y_axis as Map).aggregator == 'average'
        (aCfg.y_axis as Map).property_id == 'p-duration'
    }

    def 'buildDashboardWidgets omits widgets whose required property IDs are missing'() {
        given:
        // Only Status is present — no Started, Pipeline, Duration, or Tasks failed.
        def propIds = ['Status': 'p-status'] as Map<String, String>

        when:
        def widgets = NotionPageBuilder.buildDashboardWidgets('dash-1', 'ds-1', propIds)

        then:
        widgets.size() == 1
        (widgets[0] as Map).name == 'Runs by Status'
    }

    def 'buildDashboardWidgets returns empty when no property IDs are available'() {
        when:
        def widgets = NotionPageBuilder.buildDashboardWidgets('dash-1', 'ds-1', [:] as Map<String, String>)

        then:
        widgets.isEmpty()
    }

    def 'buildDashboardWidgets Duration widget omits stack_by when Status is missing'() {
        given:
        def propIds = [
            'Pipeline'      : 'p-pipeline',
            'Duration (min)': 'p-duration'
        ] as Map<String, String>

        when:
        def widgets = NotionPageBuilder.buildDashboardWidgets('dash-1', 'ds-1', propIds)

        then:
        widgets.size() == 1
        def duration = widgets[0] as Map
        duration.name == 'Duration by Pipeline'
        !(duration.configuration as Map).containsKey('stack_by')
    }
}
