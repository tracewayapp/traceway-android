package com.tracewayapp.traceway.internal

/**
 * Whether [url] is selected by [entry], a string of `TracewayOptions.propagateTraceHeaderUrls`.
 *
 * An entry is a prefix of the URL. Its scheme and authority (up to the first `/`, `?` or `#` after `://`)
 * compare without regard to case, the rest exactly. An entry that ends inside the authority
 * (`https://api.example.com`) names the whole host: the URL has to end there or go on with `/`, `?`, `#` or,
 * when the entry has no port, with a port. So `https://api.example.com.other.net/` and
 * `https://api.example.com@other.host/` are other hosts and get no `traceparent` header. An entry without
 * `://`, or with nothing after it (`http`, `https://`), is a plain prefix.
 */
internal fun traceHeaderUrlMatches(entry: String, url: String): Boolean {
    val schemeEnd = entry.indexOf("://")
    val authorityStart = schemeEnd + 3
    if (schemeEnd < 0 || authorityStart == entry.length) return url.startsWith(entry)
    var authorityEnd = entry.length
    for (i in authorityStart until entry.length) {
        val c = entry[i]
        if (c == '/' || c == '?' || c == '#') {
            authorityEnd = i
            break
        }
    }
    if (url.length < entry.length) return false
    for (i in 0 until authorityEnd) if (asciiLower(url[i]) != asciiLower(entry[i])) return false
    if (authorityEnd < entry.length) return url.startsWith(entry.substring(authorityEnd), authorityEnd)
    // The entry ends inside the authority: what follows it in the URL must not be more of the host or a "@".
    if (isAuthorityEnd(url, entry.length)) return true
    // A ":" after the host (after the "]" of an IPv6 address, after the "@" of user info) starts the entry's port.
    val host = entry.substring(maxOf(entry.lastIndexOf('@'), entry.lastIndexOf(']'), authorityStart - 1) + 1)
    if (host.indexOf(':') >= 0 || url[entry.length] != ':') return false
    var i = entry.length + 1
    while (i < url.length && url[i] in '0'..'9') i++
    return i > entry.length + 1 && isAuthorityEnd(url, i)
}

private fun isAuthorityEnd(url: String, index: Int): Boolean =
    index == url.length || url[index] == '/' || url[index] == '?' || url[index] == '#'

/** Host names are ASCII: a letter of another script that only looks the same in upper case is another host. */
private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') c + 32 else c
