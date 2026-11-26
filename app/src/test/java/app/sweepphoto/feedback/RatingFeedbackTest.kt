package app.sweepphoto.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RatingFeedbackTest {
    private val labels = mapOf(
        RatingAspect.UI to "界面观感",
        RatingAspect.FEATURES to "功能满足",
        RatingAspect.SELECTION to "选片效果",
        RatingAspect.SPEED to "运行速度",
        RatingAspect.STABILITY to "稳定性"
    )

    private fun rated(score: Int = 4) = RatingFeedback(
        scores = RatingAspect.entries.associateWith { score },
        version = "0.4.1 (20)",
        device = "HUAWEI P60",
        android = "Android 14 (API 34)"
    )

    @Test
    fun completeOnlyWhenEveryAspectHasOneToFive() {
        assertTrue(rated().isComplete)
        assertFalse(rated().copy(scores = mapOf(RatingAspect.UI to 4)).isComplete)
        assertFalse(rated().copy(scores = RatingAspect.entries.associateWith { 0 }).isComplete)
        assertFalse(rated().copy(scores = RatingAspect.entries.associateWith { 6 }).isComplete)
        assertFalse(rated().copy(scores = RatingAspect.entries.associateWith { 4 } - RatingAspect.SPEED).isComplete)
    }

    @Test
    fun contentListsEveryAspectInOrderWithVersionAndDevice() {
        val text = rated().content(labels)

        assertEquals(
            """
            【拾途评分】
            界面观感 4/5
            功能满足 4/5
            选片效果 4/5
            运行速度 4/5
            稳定性 4/5
            版本 0.4.1 (20) · HUAWEI P60 · Android 14 (API 34)
            """.trimIndent(),
            text
        )
    }

    @Test
    fun incompleteRatingCannotBeComposed() {
        assertThrows(IllegalArgumentException::class.java) {
            rated().copy(scores = emptyMap()).content(labels)
        }
    }

    @Test
    fun multipartCarriesUtf8ContentAndPageMarkerOnly() {
        val boundary = "----SweepPhotoTest"
        val body = rated().multipartBody(boundary, labels).toString(Charsets.UTF_8)

        assertTrue(body.startsWith("--$boundary\r\n"))
        assertTrue(body.contains("Content-Disposition: form-data; name=\"content\"\r\n"))
        assertTrue(body.contains("Content-Type: text/plain; charset=UTF-8\r\n\r\n"))
        assertTrue(body.contains("界面观感 4/5"))
        assertTrue(body.contains("Content-Disposition: form-data; name=\"pageUrl\"\r\n"))
        assertTrue(body.contains("sweepphoto://settings/rating"))
        assertTrue(body.endsWith("\r\n--$boundary--\r\n"))
        assertFalse(body.contains("name=\"screenshot\""))
        assertFalse(body.contains("name=\"email\""))
    }

    @Test
    fun onlyTwoHundredAnswersCountAsDelivered() {
        listOf(200, 201, 204, 299).forEach { assertTrue("HTTP $it", RatingFeedbackClient.isSuccess(it)) }
        listOf(199, 300, 400, 429, 500).forEach { assertFalse("HTTP $it", RatingFeedbackClient.isSuccess(it)) }
    }

    @Test
    fun onlyConfiguredHttpsEndpointsAreAccepted() {
        assertTrue(RatingFeedbackClient.isConfigured("https://example.com/api/feedback"))
        assertFalse(RatingFeedbackClient.isConfigured(""))
        assertFalse(RatingFeedbackClient.isConfigured("https://"))
        assertFalse(RatingFeedbackClient.isConfigured("http://example.com/api/feedback"))
    }
}
