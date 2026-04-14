#!/usr/bin/env nextflow

/*
 * Validation pipeline for the nf-notion plugin.
 *
 * Three processes, one inside a subworkflow, so we exercise the per-process
 * toggle with fully-qualified colon-separated names. Pass `--fail true` to
 * intentionally fail the second process and exercise the Errors section.
 */

nextflow.enable.dsl = 2

params.fail   = false
params.sleep  = 2

process HELLO {
    input:  val x
    output: path 'hello.txt'
    script:
    """
    sleep ${params.sleep}
    echo "hello ${x}" > hello.txt
    """
}

process WORLD {
    input:  path input
    output: path 'world.txt'
    script:
    def exit_code = params.fail ? 1 : 0
    """
    sleep ${params.sleep}
    cat ${input} > world.txt
    echo "world" >> world.txt
    if [[ ${exit_code} -ne 0 ]]; then
        echo "intentional failure for nf-notion validation" >&2
        exit ${exit_code}
    fi
    """
}

process SUMMARIZE {
    publishDir 'results', mode: 'copy'
    input:  path f
    output: path 'summary.txt'
    script:
    """
    sleep ${params.sleep}
    wc -l ${f} > summary.txt
    """
}

workflow GREETINGS {
    take: names
    main:
        HELLO(names)
        WORLD(HELLO.out)
    emit:
        WORLD.out
}

workflow {
    Channel.of('alice', 'bob', 'charlie')
        | GREETINGS
        | SUMMARIZE
}
