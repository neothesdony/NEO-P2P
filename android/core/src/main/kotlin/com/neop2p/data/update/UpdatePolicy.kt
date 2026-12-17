package com.neop2p.data.update

/**
 * Pure version policy for the GitHub-Releases update check.
 *
 * Tags are compared as dotted integers after stripping an optional
 * `RELEASE-`/`release-` prefix and a leading `v`/`V` — the repo's published
 * tags are `RELEASE-vX.Y.Z`, not the bare `vX.Y.Z` the fixtures use.
 * Anything that is not a plain dotted-numeric version (empty, `garbage`,
 * `1.2.0-rc1`, `1.2.0+build`) parses to `null` and therefore "not newer" —
 * the check fails closed and never prompts the user on an input it cannot
 * understand.
 */
object UpdatePolicy {

    /** True only when [latestTag] is a strictly greater dotted-numeric version than [current]. */
    fun isNewer(latestTag: String, current: String): Boolean {
        val latest = parse(latestTag) ?: return false
        val installed = parse(current) ?: return false
        val size = maxOf(latest.size, installed.size)
        for (i in 0 until size) {
            val a = latest.getOrElse(i) { 0 }
            val b = installed.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /** True when [latestTag] is newer than [current] and differs from the last tag we notified for. */
    fun shouldNotify(latestTag: String, current: String, lastNotifiedTag: String?): Boolean =
        isNewer(latestTag, current) && latestTag.trim() != lastNotifiedTag?.trim()

    /** L-4 (2026-12-17 audit): the release URL is opened in the browser; a
     *  tampered API response (or a MITM on the deliberately-unpinned
     *  api.github.com) must never redirect the user elsewhere. Allow only
     *  https on github.com — everything else fails closed. */
    fun releaseUrlAllowed(url: String): Boolean = runCatching {
        val u = java.net.URI(url)
        u.scheme == "https" && u.host == "github.com"
    }.getOrDefault(false)

    private fun parse(raw: String): List<Int>? {
        val stripped = raw.trim()
            .removePrefix("RELEASE-")
            .removePrefix("release-")
            .removePrefix("v")
            .removePrefix("V")
        if (stripped.isEmpty()) return null
        val parts = stripped.split(".")
        val out = ArrayList<Int>(parts.size)
        for (part in parts) {
            if (part.isEmpty() || !part.all { it.isDigit() }) return null
            out.add(part.toIntOrNull() ?: return null)
        }
        return out
    }
}
