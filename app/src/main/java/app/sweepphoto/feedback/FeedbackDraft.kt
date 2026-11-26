package app.sweepphoto.feedback

/**
 * One feedback draft. Everything in here is plain Kotlin so the mail body, the send gate and the
 * editor text rules can be checked on the JVM. No photos, paths or analysis data are ever part of
 * a draft.
 *
 * `stars`: 0 means the user has not picked a rating yet, 1..5 is the chosen star count.
 * `facts`: the environment lines from [FeedbackFacts.lines], appended below a separator.
 */
data class FeedbackDraft(
    val stars: Int,
    val message: String,
    val to: String,
    val facts: List<String>
)

object FeedbackComposer {

    /** Mail body: the star rating, the editor text (which carries the selected reasons), then facts. */
    fun body(draft: FeedbackDraft): String = buildString {
        append("整体评价：")
        append(if (draft.stars in 1..5) "${draft.stars} / 5 星" else "未选择")
        append("\n\n")
        append(draft.message.trim())
        if (draft.facts.isNotEmpty()) {
            append("\n\n——\n")
            append(draft.facts.joinToString("\n"))
        }
    }

    /** A draft needs a destination address and at least one piece of user input. */
    fun canSend(stars: Int, message: String, address: String): Boolean =
        address.isNotBlank() && (stars in 1..5 || message.isNotBlank())
}

/**
 * Reason chips are not just decorations: selecting one writes its text into the free-text editor,
 * and deselecting it takes that line back out. The user stays free to edit any of those lines.
 */
object FeedbackEditor {

    fun withReason(message: String, reason: String): String {
        if (message.lines().any { it.trim() == reason }) return message.trimEnd()
        val base = message.trimEnd()
        return if (base.isEmpty()) reason else "$base\n$reason"
    }

    fun withoutReason(message: String, reason: String): String =
        message.lines()
            .filterNot { it.trim() == reason }
            .joinToString("\n")
            .trimEnd()
}
