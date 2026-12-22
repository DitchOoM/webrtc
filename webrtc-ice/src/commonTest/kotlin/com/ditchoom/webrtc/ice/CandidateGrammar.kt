package com.ditchoom.webrtc.ice

/**
 * The candidate attribute as strictly as its grammar has it (RFC 8839 section 5.1). It shares nothing with [IceCandidateLine], which reads more than
 * we may write.
 */
internal object CandidateGrammar {
    private const val ICE_CHAR = "[A-Za-z0-9+/]"
    private const val TOKEN = "[!#-'*+\\-.0-9A-Z^-~]+"
    private const val NON_WS = "[!-~\\u0080-\\uFFFF]+"

    /** What is wrong with a candidate, or null. Without the `a=` before it. */
    fun faultOf(line: String): String? {
        val fields = line.split(' ')
        if (fields.size < 8) return "too few fields"
        val typ = fields[6]
        val type = fields[7]
        val number = Regex("[0-9]{1,10}")
        when {
            !Regex("candidate:$ICE_CHAR{1,32}").matches(fields[0]) -> return "the foundation"
            !Regex("[0-9]{1,3}").matches(fields[1]) || fields[1].toInt() !in 1..256 -> return "the component"
            !Regex(TOKEN).matches(fields[2]) -> return "the transport"
            !number.matches(fields[3]) || fields[3].toLong() !in 1..Int.MAX_VALUE.toLong() -> return "the priority"
            !isConnectionAddress(fields[4]) -> return "the address"
            !isPort(fields[5]) -> return "the port"
            typ != "typ" -> return "no typ"
            type !in setOf("host", "srflx", "prflx", "relay") -> return "the type"
        }
        var rest = fields.drop(8)
        if (rest.firstOrNull() == "raddr") {
            if (!isConnectionAddress(rest.getOrElse(1) { "" })) return "the related address"
            rest = rest.drop(2)
            if (rest.firstOrNull() != "rport" || !isPort(rest.getOrElse(1) { "" })) return "the related port"
            rest = rest.drop(2)
        } else if (type != "host") {
            return "$type without a related address"
        }
        if (rest.size % 2 != 0) return "an extension without a value"
        return rest.firstOrNull { !Regex(NON_WS).matches(it) }?.let { "the extension $it" }
    }

    private fun isPort(field: String) = Regex("[0-9]{1,5}").matches(field) && field.toInt() <= 65_535

    private fun isConnectionAddress(field: String) =
        isIp4(field) || isIp6(field) || Regex("[A-Za-z0-9\\-.]{4,}").matches(field) && !field.all { it in "0123456789." }

    private fun isIp4(field: String): Boolean {
        val parts = field.split('.')
        return parts.size == 4 && parts.all { Regex("0|[1-9][0-9]{0,2}").matches(it) && it.toInt() <= 255 }
    }

    /** RFC 3986 section 3.2.2: eight groups, or fewer with one `::`; the last two may be an IPv4 address. No zone. */
    private fun isIp6(field: String): Boolean {
        val halves = field.split("::")
        if (halves.size > 2) return false

        fun groups(half: String): Int? {
            if (half.isEmpty()) return 0
            val parts = half.split(':')
            val withIp4 = isIp4(parts.last())
            val hex = if (withIp4) parts.dropLast(1) else parts
            return if (hex.all { Regex("[0-9A-Fa-f]{1,4}").matches(it) }) hex.size + (if (withIp4) 2 else 0) else null
        }
        val counts = halves.map { groups(it) ?: return false }
        return if (halves.size == 1) counts.sum() == 8 else counts.sum() <= 7
    }
}
