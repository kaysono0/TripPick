package app.sweepphoto.feedback

import app.sweepphoto.BuildConfig
import java.net.HttpURLConnection
import java.net.URL

/**
 * Posts one rating to an optional HTTPS feedback endpoint configured via `local.properties`
 * (`ratingEndpoint`). Called only from the settings dialog after the user taps 发送; no retries,
 * no background work. When unconfigured (blank), no network request is made.
 */
object RatingFeedbackClient {
    /** Optional HTTPS feedback endpoint configured at build time; blank in open-source builds. */
    val ENDPOINT: String
        get() = BuildConfig.RATING_ENDPOINT

    fun isConfigured(endpoint: String = ENDPOINT): Boolean =
        endpoint.startsWith("https://") && endpoint.length > "https://".length

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    /**
     * Returns true only for a 2xx response. I/O failures are raised to the caller so the dialog can
     * keep the scores and let the user retry.
     */
    fun submit(
        feedback: RatingFeedback,
        labels: Map<RatingAspect, String>,
        userAgent: String,
        endpoint: String = ENDPOINT
    ): Boolean {
        require(feedback.isComplete) { "every aspect needs a score" }
        require(isConfigured(endpoint)) { "feedback endpoint must be a configured HTTPS URL" }

        val boundary = "----TripPickRating${System.currentTimeMillis()}"
        val body = feedback.multipartBody(boundary, labels)
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", userAgent)
            setFixedLengthStreamingMode(body.size)
        }
        try {
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            stream?.use { it.readBytes() }
            return isSuccess(code)
        } finally {
            connection.disconnect()
        }
    }

    internal fun isSuccess(code: Int): Boolean = code in 200..299
}
