package app.sweepphoto.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackComposerTest {

    private val newline = Char(10)

    private fun facts() = FeedbackFacts(
        appVersion = "0.4.1 (20) · debug",
        algorithm = "analysis 2 / rules 6",
        device = "HUAWEI LNA-AL00 · HWLYA · arm64-v8a",
        system = "Android 12 (API 31) · LNA-AL00 4.2.0.120",
        locale = "zh_CN",
        display = "1080×2340 @ 440dpi",
        runtime = "照片权限 完全访问 · 可用存储 12.4 GB · 堆上限 512 MB",
        sentAt = "2026-11-20 06:48 -05:00 (America/New_York)"
    )

    private fun draft(
        stars: Int = 4,
        message: String = "  想说的都在这里" + newline + "第二行  ",
        to: String = "owner@example.com",
        facts: List<String> = facts().lines()
    ) = FeedbackDraft(stars, message, to, facts)

    @Test
    fun bodyCarriesStarsTextAndEnvironmentFacts() {
        val body = FeedbackComposer.body(draft())
        val prefix = "整体评价：4 / 5 星" + newline + newline
        assertTrue(body.startsWith(prefix))
        assertTrue(body.contains("想说的都在这里" + newline + "第二行"))
        assertTrue(body.contains("——"))
        assertTrue(body.contains("版本：0.4.1 (20) · debug"))
        assertTrue(body.contains("算法：analysis 2 / rules 6"))
        assertTrue(body.contains("设备：HUAWEI LNA-AL00 · HWLYA · arm64-v8a"))
        assertTrue(body.contains("系统：Android 12 (API 31) · LNA-AL00 4.2.0.120"))
        assertTrue(body.contains("语言/地区：zh_CN · 屏幕 1080×2340 @ 440dpi"))
        assertTrue(body.contains("运行环境：照片权限 完全访问 · 可用存储 12.4 GB · 堆上限 512 MB"))
        assertTrue(body.contains("发送时间：2026-11-20 06:48 -05:00 (America/New_York)"))
        assertFalse(body.contains("  想说的"))
    }

    @Test
    fun factsLinesAreStableAndReproducibleEnough() {
        val lines = facts().lines()
        assertEquals(7, lines.size)
        val labels = listOf("版本", "算法", "设备", "系统", "语言/地区", "运行环境", "发送时间")
        labels.forEachIndexed { index, label -> assertTrue(lines[index].startsWith("$label：")) }
        assertFalse(lines.any { it.contains("/storage/") || it.contains(".jpg") })
    }

    @Test
    fun bodyWithoutFactsHasNoSeparator() {
        val body = FeedbackComposer.body(draft(facts = emptyList()))
        assertFalse(body.contains("——"))
        assertTrue(body.startsWith("整体评价：4 / 5 星"))
    }

    @Test
    fun bodyMarksUnselectedStars() {
        val body = FeedbackComposer.body(draft(stars = 0, message = ""))
        assertTrue(body.contains("整体评价：未选择"))
    }

    @Test
    fun canSendRequiresAnAddressAndUserInput() {
        assertFalse(FeedbackComposer.canSend(0, "", ""))
        assertFalse(FeedbackComposer.canSend(5, "", ""))
        assertFalse(FeedbackComposer.canSend(0, "", "owner@example.com"))
        assertFalse(FeedbackComposer.canSend(0, "   ", "owner@example.com"))
        assertFalse(FeedbackComposer.canSend(6, "", "owner@example.com"))
    }

    @Test
    fun canSendAcceptsAnyStarCountOrTextOnly() {
        assertTrue(FeedbackComposer.canSend(0, "想说的都在这里", "owner@example.com"))
        assertTrue(FeedbackComposer.canSend(1, "", "owner@example.com"))
        assertTrue(FeedbackComposer.canSend(4, "", "owner@example.com"))
        assertTrue(FeedbackComposer.canSend(5, "", "owner@example.com"))
        assertTrue(FeedbackComposer.canSend(3, "补充", "owner@example.com"))
    }

    @Test
    fun withReasonWritesReasonIntoTheEditor() {
        assertEquals("推荐不准", FeedbackEditor.withReason("", "推荐不准"))
        assertEquals(
            "十月份要等半分钟" + newline + "推荐不准",
            FeedbackEditor.withReason("十月份要等半分钟", "推荐不准")
        )
    }

    @Test
    fun withReasonDoesNotDuplicateAnExistingLine() {
        val message = "推荐不准" + newline + "分析太慢"
        assertEquals(message, FeedbackEditor.withReason(message, "推荐不准"))
    }

    @Test
    fun withoutReasonTakesBackOnlyItsOwnLine() {
        val message = "十月份要等半分钟" + newline + "推荐不准" + newline + "分析太慢"
        assertEquals(
            "十月份要等半分钟" + newline + "分析太慢",
            FeedbackEditor.withoutReason(message, "推荐不准")
        )
        assertEquals("", FeedbackEditor.withoutReason("推荐不准", "推荐不准"))
    }

    @Test
    fun withoutReasonLeavesUnrelatedTextAlone() {
        val message = "十月份要等半分钟" + newline + "第二行"
        assertEquals(message, FeedbackEditor.withoutReason(message, "卡顿闪退"))
    }
}
