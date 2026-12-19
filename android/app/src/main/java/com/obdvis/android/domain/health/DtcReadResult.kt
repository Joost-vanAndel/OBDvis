package com.obdvis.android.domain.health

data class CodeClear(val timeMs: Long, val codes: DtcReadResult)

enum class DtcStatus { UNREAD, VALID, FAILED }

/** Each mode retains its last successful codes and timestamp across failed refreshes. */
data class DtcReadResult(
    val stored:  List<String> = emptyList(),
    val pending: List<String> = emptyList(),
    val storedStatus: DtcStatus = DtcStatus.VALID,
    val pendingStatus: DtcStatus = DtcStatus.VALID,
    val storedAtMs: Long? = null,
    val pendingAtMs: Long? = null,
) {
    companion object {
        val UNREAD = DtcReadResult(storedStatus = DtcStatus.UNREAD, pendingStatus = DtcStatus.UNREAD)
        val FAILED = DtcReadResult(storedStatus = DtcStatus.FAILED, pendingStatus = DtcStatus.FAILED)
    }

    val storedValid get() = storedStatus == DtcStatus.VALID
    val pendingValid get() = pendingStatus == DtcStatus.VALID
    val complete get() = storedValid && pendingValid
    val confirmedCount get() = (if (storedValid) stored.size else 0) + (if (pendingValid) pending.size else 0)

    /** Clear history must never include codes retained from a failed mode. */
    fun confirmedCodes() = DtcReadResult(
        stored = if (storedValid) stored else emptyList(),
        pending = if (pendingValid) pending else emptyList(),
    )

    fun refreshedBy(scan: DtcReadResult, nowMs: Long) = scan.copy(
        stored = if (scan.storedValid) scan.stored else stored,
        pending = if (scan.pendingValid) scan.pending else pending,
        storedAtMs = if (scan.storedValid) nowMs else storedAtMs,
        pendingAtMs = if (scan.pendingValid) nowMs else pendingAtMs,
    )

    val isEmpty: Boolean get() = stored.isEmpty() && pending.isEmpty()
    val totalCount: Int  get() = stored.size + pending.size
}
