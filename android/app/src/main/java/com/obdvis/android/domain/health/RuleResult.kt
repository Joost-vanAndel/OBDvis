package com.obdvis.android.domain.health

/**
 * Result of evaluating a diagnostic rule.
 * [findings] — zero or more findings produced this cycle.
 * [eligibleIds] — all finding IDs whose rule was eligible to evaluate (preconditions met),
 *                 regardless of whether a finding actually fired.
 */
internal data class RuleResult(
    val findings: List<DiagnosticFinding> = emptyList(),
    val eligibleIds: Set<String> = emptySet(),
) {
    operator fun plus(other: RuleResult) = RuleResult(
        findings   = this.findings + other.findings,
        eligibleIds = this.eligibleIds + other.eligibleIds,
    )
    companion object {
        val NONE = RuleResult()
    }
}
