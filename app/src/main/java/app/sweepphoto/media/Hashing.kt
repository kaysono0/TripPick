package app.sweepphoto.media

import java.security.MessageDigest
import java.util.Locale

/** Lowercase SHA-256 hex of [bytes]; used for provenance/hashes in diagnostics and evidence. */
fun ByteArray.sha256Hex(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(this)
    return buildString(digest.size * 2) {
        for (byte in digest) append(String.format(Locale.ROOT, "%02x", byte.toInt() and 255))
    }
}
