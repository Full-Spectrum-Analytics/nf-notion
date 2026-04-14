/*
 * Copyright 2026, Evan Floden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package nextflow.notion

import groovy.transform.CompileStatic

/**
 * Possible states of a workflow run as tracked in Notion.
 *
 * The {@code emoji}, {@code label}, {@code notionColor}, and {@code calloutColor}
 * fields drive the visual rendering in the Notion page and database row.
 *
 * Note: the Notion API does not allow creating or updating {@code status} property
 * options, so we use a {@code select} property and drive color via the option name.
 */
@CompileStatic
enum RunStatus {
    RUNNING   ('Running',   '🟡', 'blue',   'blue_background'),
    SUCCEEDED ('Succeeded', '🟢', 'green',  'green_background'),
    FAILED    ('Failed',    '🔴', 'red',    'red_background'),
    CANCELLED ('Cancelled', '⚪', 'gray',   'gray_background')

    final String label
    final String emoji
    final String notionColor    // for select option color
    final String calloutColor   // for callout block background

    private RunStatus(String label, String emoji, String notionColor, String calloutColor) {
        this.label = label
        this.emoji = emoji
        this.notionColor = notionColor
        this.calloutColor = calloutColor
    }
}
