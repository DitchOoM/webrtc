package com.ditchoom.webrtc

/**
 * SDP as strictly as its grammar has it, and no more of it than we write. It shares nothing with the parsers of this library, which take more than
 * we may write, as other peers' do until one does not: a candidate with another character in its foundation is dropped without a word by a browser.
 * An attribute it does not know is a fault as well, so whoever writes a new one has to add its grammar.
 *
 * RFC 8866 section 9 (the lines), RFC 8839 section 5 (candidates and ICE), RFC 8122 section 5 (fingerprint), RFC 8841 (SCTP), RFC 8842 (tls-id),
 * RFC 5888 (group and mid), RFC 4145 (setup), RFC 8840 (end-of-candidates).
 */
internal object SdpGrammar {
    private const val ICE_CHAR = "[A-Za-z0-9+/]"
    private const val TOKEN = "[!#-'*+\\-.0-9A-Z^-~]+"
    private const val NON_WS = "[!-~\\u0080-\\uFFFF]+"
    private const val DIGITS = "[0-9]+"
    private const val TIME = "(?:0|[1-9][0-9]{9,})"

    /** What is wrong with [description], line by line. */
    fun faultsOf(description: String): List<String> {
        val faults = ArrayList<String>()
        if (!description.endsWith("\r\n")) faults += "the last line has no CRLF"
        val lines = description.removeSuffix("\r\n").split("\r\n")
        for (line in lines) {
            if (line.length < 3 || line[1] != '=' || line.any { it == '\r' || it == '\n' || it == '\u0000' }) faults += "not a line: $line"
        }
        if (faults.isNotEmpty()) return faults
        val sections = ArrayList<MutableList<String>>().also { it += ArrayList<String>() }
        for (line in lines) {
            if (line.startsWith("m=")) sections += ArrayList<String>()
            sections.last() += line
        }
        faults += orderOf(sections.first(), "vos(?:i)?(?:u)?e*p*(?:c)?b*(?:tr*)+(?:k)?a*")
        for (media in sections.drop(1)) faults += orderOf(media, "m(?:i)?c*b*(?:k)?a*")
        val session = sections.first()
        val mids = sections.drop(1).flatMap { media -> media.filter { it.startsWith("a=mid:") }.map { it.removePrefix("a=mid:") } }
        for (line in lines) lineFault(line, mids)?.let { faults += "$it: $line" }
        for (attribute in SESSION_ONLY) {
            if (sections.drop(1).flatten().any { it.startsWith("a=$attribute") }) {
                faults +=
                    "$attribute at a medium"
            }
        }
        for (attribute in MEDIA_ONLY) if (session.any { it.startsWith("a=$attribute") }) faults += "$attribute at the session"
        for (section in sections) {
            for (attribute in ONCE) {
                if (section.count { it.startsWith("a=$attribute") } >
                    1
                ) {
                    faults += "$attribute twice"
                }
            }
        }
        return faults
    }

    private fun orderOf(
        section: List<String>,
        order: String,
    ): List<String> {
        val types = section.joinToString("") { it.take(1) }
        return if (Regex(order).matches(types)) emptyList() else listOf("lines in the order $types")
    }

    private fun lineFault(
        line: String,
        mids: List<String>,
    ): String? {
        val value = line.drop(2)
        val isValid =
            when (line[0]) {
                'v' -> value == "0"
                'o' ->
                    Regex(
                        "$NON_WS $DIGITS $DIGITS IN (IP4|IP6) (.+)",
                    ).matchEntire(value)?.let { isAddress(it.groupValues[2], it.groupValues[1]) }
                        ?: false
                's' -> true
                't' -> Regex("$TIME $TIME").matches(value)
                'c' -> Regex("IN (IP4|IP6) (.+)").matchEntire(value)?.let { isAddress(it.groupValues[2], it.groupValues[1]) } ?: false
                'm' -> Regex("$TOKEN $DIGITS $TOKEN(?:/$TOKEN)*(?: $TOKEN)+").matches(value)
                'a' -> return attributeFault(value, mids)
                else -> return "a line we do not write"
            }
        return if (isValid) null else "not in the grammar"
    }

    private fun attributeFault(
        attribute: String,
        mids: List<String>,
    ): String? {
        val name = attribute.substringBefore(':')
        val value = attribute.substringAfter(':', missingDelimiterValue = "")
        val grammar =
            when (name) {
                "candidate" -> return candidateFault(attribute)
                "end-of-candidates" -> return if (attribute == name) null else "it has no value"
                "group" -> {
                    if (value.split(' ').drop(1).any { it !in mids }) return "a mid that is not there"
                    "$TOKEN(?: $TOKEN)*"
                }
                "mid" -> TOKEN
                "ice-ufrag" -> "$ICE_CHAR{4,256}"
                "ice-pwd" -> "$ICE_CHAR{22,256}"
                "ice-options" -> "$ICE_CHAR+(?: $ICE_CHAR+)*"
                "ice-pacing" -> "[0-9]{1,10}"
                "fingerprint" -> "sha-256 [0-9A-F]{2}(?::[0-9A-F]{2}){31}"
                "setup" -> "active|passive|actpass|holdconn"
                "tls-id" -> "[A-Za-z0-9+/\\-_]{20,255}"
                "sctp-port" -> return if (Regex("[0-9]{1,5}").matches(value) && value.toInt() <= 65_535) null else "no port"
                "max-message-size" -> DIGITS
                else -> return "an attribute this grammar does not know"
            }
        return if (Regex(grammar).matches(value)) null else "not in the grammar"
    }

    /** What is wrong with a candidate, without the `a=` before it. */
    fun candidateFault(line: String): String? {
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

    private fun isAddress(
        field: String,
        family: String,
    ) = if (family == "IP4") isIp4(field) else isIp6(field)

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

    private val SESSION_ONLY = listOf("group:", "ice-pacing:")
    private val MEDIA_ONLY = listOf("mid:", "sctp-port:", "max-message-size:", "candidate:")
    private val ONCE =
        listOf("mid:", "ice-ufrag:", "ice-pwd:", "ice-pacing:", "setup:", "tls-id:", "sctp-port:", "max-message-size:", "end-of-candidates")
}
