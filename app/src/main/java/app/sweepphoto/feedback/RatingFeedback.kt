package app.sweepphoto.feedback

/** The five aspects the settings rating dialog asks about, in display order. */
enum class RatingAspect { UI, FEATURES, SELECTION, SPEED, STABILITY }

/**
 * One rating submission: a 1–5 score for every aspect plus the facts needed to read the scores.
 * Kept free of Android types so the content and the multipart body are plain JVM tests.
 */
data class RatingFeedback(
    val scores: Map<RatingAspect, Int>,
    val version: String,
    val device: String,
    val android: String
) {
    val isComplete: Boolean
        get() = RatingAspect.entries.all { scores[it] in MIN_SCORE..MAX_SCORE }

    /** The `content` field the feedback endpoint stores and shows in its inbox. */
    fun content(labels: Map<RatingAspect, String>): String {
        require(isComplete) { "every aspect needs a score" }
        return buildString {
            appendLine("【拾途评分】")
            RatingAspect.entries.forEach { aspect ->
                append(labels.getValue(aspect))
                append(' ')
                append(scores.getValue(aspect))
                append('/')
                appendLine(MAX_SCORE)
            }
            append("版本 ")
            append(version)
            append(" · ")
            append(device)
            append(" · ")
            append(android)
        }
    }

    /**
     * Builds the multipart/form-data body the site's feedback route parses. The only fields are the
     * rating text and a page marker; no photos, identifiers or contact details are attached.
     */
    fun multipartBody(boundary: String, labels: Map<RatingAspect, String>): ByteArray {
        val body = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"content\"\r\n")
            append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
            append(content(labels)).append("\r\n")
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"pageUrl\"\r\n\r\n")
            append(PAGE_URL).append("\r\n")
            append("--").append(boundary).append("--\r\n")
        }
        return body.toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val MIN_SCORE = 1
        const val MAX_SCORE = 5
        const val PAGE_URL = "sweepphoto://settings/rating"
    }
}
