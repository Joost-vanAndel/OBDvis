package com.obdvis.android.data.obd

/** Decode one response per ECU. Service bytes can also occur inside a code. */
object DtcParser {
    private const val TYPES = "PCBU"

    /** Convenience API for callers that only need the list of codes. */
    fun parse(response: String, responseMode: String = "43"): List<String> =
        parseOrNull(response, responseMode).orEmpty()

    /** null means the ECU did not return a valid result for this service. */
    fun parseOrNull(response: String, responseMode: String): List<String>? {
        if (responseMode != "43" && responseMode != "47") return null
        val lines = response.lineSequence().map { it.filterNot(Char::isWhitespace).uppercase() }
            .filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null
        val codes = linkedSetOf<String>()
        var index = 0
        while (index < lines.size) {
            var frame = lines[index++]
            // ELM long messages carry a three-digit byte count and numbered chunks.
            if (frame.length == 3) {
                val size = frame.toIntOrNull(16) ?: return null
                val data = StringBuilder()
                var sequence = 0
                while (data.length < size * 2) {
                    val line = lines.getOrNull(index++) ?: return null
                    val prefix = "${(sequence++ % 16).toString(16).uppercase()}:"
                    if (!line.startsWith(prefix) || line.length == prefix.length) return null
                    data.append(line.substring(prefix.length))
                }
                if (data.length != size * 2) return null
                frame = data.toString()
            }
            if (!frame.startsWith(responseMode) || frame.length % 2 != 0 ||
                frame.any { it !in "0123456789ABCDEF" }) return null
            var payload = frame.drop(responseMode.length)
            // CAN responses prefix the pairs with a count. Only zero padding may follow.
            if (payload.length % 4 == 2) {
                val count = payload.take(2).toInt(16)
                payload = payload.drop(2)
                if (count * 4 > payload.length || payload.drop(count * 4).any { it != '0' }) return null
            }
            for (pair in payload.chunked(4)) {
                if (pair == "0000") continue
                val nibble = pair.first().digitToInt(16)
                codes += "${TYPES[nibble shr 2]}${nibble and 3}${pair.drop(1)}"
            }
        }
        return codes.toList()
    }
}
