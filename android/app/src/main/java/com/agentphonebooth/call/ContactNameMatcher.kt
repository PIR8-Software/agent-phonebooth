package com.agentphonebooth.call

/** Pure name→number matching used by Pixel contact lookup. */
object ContactNameMatcher {
    fun matches(displayName: String, query: String): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return false
        val cleaned = displayName.trim()
        if (cleaned.equals(needle, ignoreCase = true)) return true
        val comma = cleaned.split(",", limit = 2)
        if (comma.size == 2) {
            val given = comma[1].trim().split(Regex("[^A-Za-z0-9]+")).firstOrNull().orEmpty()
            return given.equals(needle, ignoreCase = true)
        }
        val first = cleaned.split(Regex("[^A-Za-z0-9]+")).firstOrNull().orEmpty()
        return first.equals(needle, ignoreCase = true)
    }

    fun canonicalDigits(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length == 11 && digits.startsWith("1")) digits.substring(1) else digits
    }

    fun uniqueNumber(
        numbers: Collection<String>,
        preferred: Collection<String> = emptyList(),
    ): String? {
        val byCanon = linkedMapOf<String, String>()
        for (raw in numbers) {
            val canon = canonicalDigits(raw)
            if (canon.length !in 3..15) continue
            byCanon.putIfAbsent(canon, canon)
        }
        if (byCanon.size == 1) return byCanon.values.first()
        if (byCanon.isEmpty()) return null
        val preferredCanon = preferred.map { canonicalDigits(it) }.filter { it in byCanon }.toSet()
        if (preferredCanon.size == 1) return preferredCanon.first()
        return null
    }

    fun pickSingleContactNumber(
        numbers: Collection<String>,
        mobile: Collection<String> = emptyList(),
        primary: Collection<String> = emptyList(),
    ): String? {
        uniqueNumber(numbers)?.let { return it }
        uniqueNumber(numbers, preferred = primary)?.let { return it }
        uniqueNumber(numbers, preferred = mobile)?.let { return it }
        val ordered = primary + mobile + numbers
        for (raw in ordered) {
            val canon = canonicalDigits(raw)
            if (canon.length in 3..15) return canon
        }
        return null
    }
}
