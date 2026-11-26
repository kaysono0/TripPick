package app.sweepphoto.feedback

/**
 * The environment facts appended below the user's own words in a feedback mail.
 *
 * Every value comes from a public Android build/runtime API. There are no identifiers, accounts,
 * photo paths, file names or media counts here. This type stays plain Kotlin so the mail body can
 * be checked on the JVM; Android-side collection lives in [FeedbackFactsCollector].
 */
data class FeedbackFacts(
    val appVersion: String,
    val algorithm: String,
    val device: String,
    val system: String,
    val locale: String,
    val display: String,
    val runtime: String,
    val sentAt: String
) {
    /** Stable, compact lines for the mail body. The dialog shows a one-line summary instead. */
    fun lines(): List<String> = listOf(
        "版本：$appVersion",
        "算法：$algorithm",
        "设备：$device",
        "系统：$system",
        "语言/地区：$locale · 屏幕 $display",
        "运行环境：$runtime",
        "发送时间：$sentAt"
    )
}
