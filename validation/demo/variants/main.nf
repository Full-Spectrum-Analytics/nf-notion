#!/usr/bin/env nextflow

/*
 * demo-variants — synthetic germline-variant-calling-style pipeline used to
 * populate the nf-notion demonstration database. Two subworkflows
 * (MAPPING, CALLING) feed the top-level ANNOTATE process.
 *
 * Params:
 *   --samples N           number of synthetic samples (default 2)
 *   --sleep S             seconds each process sleeps (default 5)
 *   --fail_at PROC        BWA | MARKDUP | CALL_VARIANTS | ANNOTATE
 */

nextflow.enable.dsl = 2

params.samples = 2
params.sleep   = 5
params.fail_at = ''

process BWA {
    tag { sample }
    input:  val sample
    output: tuple val(sample), path('raw.bam')
    script:
    def must_fail = (params.fail_at == 'BWA') ? 1 : 0
    """
    sleep ${params.sleep}
    echo "bwa-mem aligned ${sample}" > raw.bam
    if [[ ${must_fail} -ne 0 ]]; then
        echo "demo-variants: forced BWA failure for ${sample}" >&2
        exit 1
    fi
    """
}

process MARKDUP {
    tag { sample }
    input:  tuple val(sample), path(bam)
    output: tuple val(sample), path('dedup.bam')
    script:
    def must_fail = (params.fail_at == 'MARKDUP') ? 1 : 0
    """
    sleep ${params.sleep}
    cat ${bam} > dedup.bam
    echo "dedup ${sample}" >> dedup.bam
    if [[ ${must_fail} -ne 0 ]]; then
        echo "demo-variants: forced MARKDUP failure for ${sample}" >&2
        exit 124
    fi
    """
}

process CALL_VARIANTS {
    tag { sample }
    input:  tuple val(sample), path(bam)
    output: tuple val(sample), path('raw.vcf')
    script:
    def must_fail = (params.fail_at == 'CALL_VARIANTS') ? 1 : 0
    """
    sleep ${params.sleep}
    echo "##fileformat=VCFv4.2" > raw.vcf
    echo "chr1\t100\t.\tA\tG\t40\tPASS\t." >> raw.vcf
    if [[ ${must_fail} -ne 0 ]]; then
        echo "demo-variants: forced CALL_VARIANTS failure for ${sample}" >&2
        exit 1
    fi
    """
}

process FILTER {
    tag { sample }
    input:  tuple val(sample), path(vcf)
    output: tuple val(sample), path('filtered.vcf')
    script:
    """
    sleep ${params.sleep}
    grep -v "^#" ${vcf} | head -100 > filtered.vcf || true
    """
}

process ANNOTATE {
    tag { sample }
    publishDir 'results', mode: 'copy'
    input:  tuple val(sample), path(vcf)
    output: path "${sample}.annotated.vcf"
    script:
    def must_fail = (params.fail_at == 'ANNOTATE') ? 1 : 0
    """
    sleep ${params.sleep}
    echo "##annotated=true" > ${sample}.annotated.vcf
    cat ${vcf} >> ${sample}.annotated.vcf
    if [[ ${must_fail} -ne 0 ]]; then
        echo "demo-variants: forced ANNOTATE failure for ${sample}" >&2
        exit 143
    fi
    """
}

workflow MAPPING {
    take: samples
    main:
        BWA(samples)
        MARKDUP(BWA.out)
    emit:
        MARKDUP.out
}

workflow CALLING {
    take: bams
    main:
        CALL_VARIANTS(bams)
        FILTER(CALL_VARIANTS.out)
    emit:
        FILTER.out
}

workflow {
    Channel.of(1..params.samples)
        .map { "sample_${it}" }
        | MAPPING
        | CALLING
        | ANNOTATE
}
