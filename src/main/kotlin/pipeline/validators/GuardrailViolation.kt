package pipeline.validators

import pipeline.stages.GuardrailViolationCategory

/**
 * Common view over the stage-specific guard violation records.
 *
 * Guardrail telemetry used to treat violations opaquely, so every row was
 * written as [GuardrailViolationCategory.EXECUTABLE_EDIT] with a null file
 * path. That made signature tampering indistinguishable from a real executable
 * edit in `guardrail_events`. Each guard's violation type now exposes the
 * fields the recorder needs, and [pipeline.stages.appendViolationEvents]
 * writes the real category and location.
 */
interface GuardrailViolationView {
    val category: GuardrailViolationCategory
    val filePath: String?
    val message: String
}
