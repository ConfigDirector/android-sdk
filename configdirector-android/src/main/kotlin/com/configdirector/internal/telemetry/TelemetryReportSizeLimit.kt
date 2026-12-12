package com.configdirector.internal.telemetry

internal const val TELEMETRY_REPORT_SIZE_LIMIT_BYTES: Int = 10_485_760

private const val ENTRY_SEPARATOR_BYTES = 1

internal interface TelemetryReportWriter {
    fun evaluationJsonOf(evaluation: AggregatedEvent): String

    fun bodyOf(evaluations: List<AggregatedEvent>, droppedEvaluationCount: Int): String
}

internal sealed class BoundedTelemetryReport {
    abstract val body: String

    data class Whole(override val body: String) : BoundedTelemetryReport()

    data class EntriesLeftOut(override val body: String, val evaluationsLeftOut: Int) : BoundedTelemetryReport()
}

internal fun boundTelemetryReport(
    evaluations: List<AggregatedEvent>,
    evaluationsDroppedByTheQueue: Int,
    writer: TelemetryReportWriter,
): BoundedTelemetryReport {
    val bytesAroundTheDroppedCount =
        byteCountOf(writer.bodyOf(emptyList(), evaluationsDroppedByTheQueue)) - digitsOf(evaluationsDroppedByTheQueue)
    var fittingEntryCount = 0
    var fittingEntryBytes = 0
    var evaluationsLeftOut = evaluations.sumOf { it.count }
    for (evaluation in evaluations) {
        val separatorBytes = if (fittingEntryCount == 0) 0 else ENTRY_SEPARATOR_BYTES
        val entryBytes = separatorBytes + byteCountOf(writer.evaluationJsonOf(evaluation))
        val evaluationsLeftOutIfKept = evaluationsLeftOut - evaluation.count
        val reportBytesIfKept = bytesAroundTheDroppedCount +
            digitsOf(evaluationsDroppedByTheQueue + evaluationsLeftOutIfKept) +
            fittingEntryBytes +
            entryBytes
        if (reportBytesIfKept > TELEMETRY_REPORT_SIZE_LIMIT_BYTES) break

        fittingEntryCount += 1
        fittingEntryBytes += entryBytes
        evaluationsLeftOut = evaluationsLeftOutIfKept
    }
    val everyEvaluationFits = evaluationsLeftOut == 0

    if (everyEvaluationFits) {
        return BoundedTelemetryReport.Whole(writer.bodyOf(evaluations, evaluationsDroppedByTheQueue))
    }

    return BoundedTelemetryReport.EntriesLeftOut(
        writer.bodyOf(evaluations.take(fittingEntryCount), evaluationsDroppedByTheQueue + evaluationsLeftOut),
        evaluationsLeftOut,
    )
}

private fun digitsOf(count: Int): Int = count.toString().length

private fun byteCountOf(json: String): Int = json.toByteArray(Charsets.UTF_8).size
