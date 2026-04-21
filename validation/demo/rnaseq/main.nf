#!/usr/bin/env nextflow

/*
 * demo-rnaseq — synthetic bulk RNA-seq-style pipeline used to populate the
 * nf-notion demonstration database. Two subworkflows (PREPROCESS, ALIGN) feed
 * a top-level QUANT process. Every process just sleeps + touches a file, so
 * runtime scales linearly with --sleep.
 *
 * Params:
 *   --samples N          number of synthetic samples to fan out over (default 2)
 *   --sleep S            seconds each process sleeps (default 5)
 *   --fail_at PROC       name one of: TRIM | ALIGN | QUANT to force a failure
 */

nextflow.enable.dsl = 2

params.samples = 2
params.sleep   = 5
params.fail_at = ''

process FASTQC {
    tag { sample }
    input:  val sample
    output: tuple val(sample), path('fastqc.txt')
    script:
    """
    sleep ${params.sleep}
    echo "fastqc on ${sample}" > fastqc.txt
    """
}

process TRIM {
    tag { sample }
    input:  tuple val(sample), path(qc)
    output: tuple val(sample), path('trimmed.fq')
    script:
    def must_fail = (params.fail_at == 'TRIM') ? 1 : 0
    """
    sleep ${params.sleep}
    cat ${qc} > trimmed.fq
    echo "trimmed ${sample}" >> trimmed.fq
    if [[ ${must_fail} -ne 0 ]]; then
        echo "demo-rnaseq: forced TRIM failure for ${sample}" >&2
        exit 2
    fi
    """
}

process ALIGN {
    tag { sample }
    input:  tuple val(sample), path(trimmed)
    output: tuple val(sample), path('aligned.bam')
    script:
    def must_fail = (params.fail_at == 'ALIGN') ? 1 : 0
    """
    sleep ${params.sleep}
    cat ${trimmed} > aligned.bam
    echo "aligned ${sample}" >> aligned.bam
    if [[ ${must_fail} -ne 0 ]]; then
        echo "demo-rnaseq: forced ALIGN failure for ${sample}" >&2
        exit 1
    fi
    """
}

process SORT {
    tag { sample }
    input:  tuple val(sample), path(bam)
    output: tuple val(sample), path('sorted.bam')
    script:
    """
    sleep ${params.sleep}
    sort ${bam} > sorted.bam
    """
}

process QUANT {
    tag { sample }
    publishDir 'results', mode: 'copy'
    input:  tuple val(sample), path(bam)
    output: path "${sample}.counts.tsv"
    script:
    def must_fail = (params.fail_at == 'QUANT') ? 1 : 0
    """
    sleep ${params.sleep}
    wc -l ${bam} > ${sample}.counts.tsv
    if [[ ${must_fail} -ne 0 ]]; then
        echo "demo-rnaseq: forced QUANT failure for ${sample}" >&2
        exit 137
    fi
    """
}

workflow PREPROCESS {
    take: samples
    main:
        FASTQC(samples)
        TRIM(FASTQC.out)
    emit:
        TRIM.out
}

workflow ALIGNMENT {
    take: trimmed
    main:
        ALIGN(trimmed)
        SORT(ALIGN.out)
    emit:
        SORT.out
}

workflow {
    Channel.of(1..params.samples)
        .map { "sample_${it}" }
        | PREPROCESS
        | ALIGNMENT
        | QUANT
}
