package app.sweepphoto.analysis

/**
 * Deterministic, dependency-free JSON codec for the internal Phase B defect signals
 * (ADR-0017/ADR-0019/ADR-0020: eye + blur). The payloads are internal only: they are persisted in
 * `photo_features.qualitySignals` / `similar_groups.qualitySummary` and are never shown in the UI.
 *
 * The format is root-level flat JSON with an explicit `schema` version. Decoding fails closed:
 * anything malformed, a future schema version, or an unknown state yields `null`, which callers
 * must interpret as UNKNOWN evidence (never as OPEN/CLOSED; unknown is never excluded).
 */
object DefectCodec {
    /** Bump when the eye payload shape changes; an incompatible payload decodes to null. */
    const val EYE_SCHEMA_VERSION = 1

    /** Bump when the blur payload shape changes; incompatible payloads decode to null. */
    const val BLUR_SCHEMA_VERSION = 1

    /** Bump when the group summary shape changes. */
    const val GROUP_SUMMARY_SCHEMA_VERSION = 1

    /** S5 internal exposure payload schema (nested under `exposure`, no product behavior). */
    const val EXPOSURE_SCHEMA_VERSION = 1

    private const val JSON_NULL = "null"

    private const val KEY_SCHEMA = "schema"
    private const val KEY_STATE = "state"
    private const val KEY_RULE_VERSION = "ruleVersion"
    private const val KEY_FACE_COUNT = "faceCount"
    private const val KEY_RELIABLE_FACE_COUNT = "reliableFaceCount"
    private const val KEY_MIN_EYE_BLINK = "minEyeBlink"
    private const val KEY_FACE_RATIO = "faceRatio"
    private const val KEY_FULL_RATIO = "fullRatio"
    private const val KEY_CONFOUND = "confound"
    private const val KEY_HARD = "hard"
    private const val KEY_EXPOSURE = "exposure"
    private const val KEY_BRIGHT_FRACTION = "brightFraction"
    private const val KEY_DARK_FRACTION = "darkFraction"
    private const val KEY_MEAN_LUMA = "meanLuma"
    private const val KEY_CHECKED = "checked"
    private const val KEY_CLOSED = "closed"
    private const val KEY_UNKNOWN = "unknown"

    /** Encodes one photo's eye evidence; [evidence] null encodes to the JSON literal `null`. */
    fun encodeEye(evidence: EyeEvidence?): String {
        if (evidence == null) return JSON_NULL
        val blink = evidence.minEyeBlink?.takeIf { value -> value.isFinite() }
        return buildString {
            append('{')
            appendKey(KEY_SCHEMA); append(EYE_SCHEMA_VERSION); append(',')
            appendKey(KEY_STATE); appendQuoted(evidence.state.name); append(',')
            appendKey(KEY_RULE_VERSION); append(evidence.ruleVersion); append(',')
            appendKey(KEY_FACE_COUNT); append(evidence.faceCount); append(',')
            appendKey(KEY_RELIABLE_FACE_COUNT); append(evidence.reliableFaceCount); append(',')
            appendKey(KEY_MIN_EYE_BLINK)
            if (blink == null) append(JSON_NULL) else append(blink.toString())
            append('}')
        }
    }

    /** Decodes [encodeEye] output; null/garbage/incompatible payloads decode to `null`. */
    fun decodeEye(json: String?): EyeEvidence? {
        if (json.isNullOrBlank()) return null
        val fields = RootObjectParser(json).parseOrNull() ?: return null
        if (fields.int(KEY_SCHEMA) != EYE_SCHEMA_VERSION) return null
        val state = fields.text(KEY_STATE)?.let { name -> EyeState.entries.firstOrNull { it.name == name } }
            ?: return null
        val ruleVersion = fields.int(KEY_RULE_VERSION) ?: return null
        val faceCount = fields.int(KEY_FACE_COUNT) ?: return null
        val reliableFaceCount = fields.int(KEY_RELIABLE_FACE_COUNT) ?: return null
        if (faceCount < 0 || reliableFaceCount < 0 || reliableFaceCount > faceCount) return null
        val minEyeBlink = when (val token = fields[KEY_MIN_EYE_BLINK]) {
            null, JsonToken.Null -> null
            is JsonToken.Number -> token.raw.toFloatOrNull()?.takeIf { value -> value.isFinite() }
                ?: return null
            else -> return null
        }
        return EyeEvidence(
            state = state,
            ruleVersion = ruleVersion,
            faceCount = faceCount,
            reliableFaceCount = reliableFaceCount,
            minEyeBlink = minEyeBlink
        )
    }

    /**
     * Decodes eye evidence from `photo_features.qualitySignals`, whether wrapped inside the
     * combined [encodePhotoSignals] envelope or stored as legacy flat [encodeEye] JSON.
     */
    fun decodeEyeFromSignals(qualitySignals: String?): EyeEvidence? {
        if (qualitySignals.isNullOrBlank()) return null
        val nested = extractObject(qualitySignals, "eye")
        return if (nested != null) decodeEye(nested) else decodeEye(qualitySignals)
    }

    /** True only when [qualitySignals] carries valid eye evidence from [expectedRuleVersion]. */
    fun hasEyeRuleVersion(qualitySignals: String?, expectedRuleVersion: Int): Boolean =
        decodeEyeFromSignals(qualitySignals)?.ruleVersion == expectedRuleVersion

    /**
     * Combined internal photo payload for S4: eye + blur in one `photo_features.qualitySignals`
     * value. Both null encodes to the JSON literal `null`; the nested eye/blur payloads keep their
     * own schema and fail-closed decoders.
     */
    fun encodePhotoSignals(eye: EyeEvidence?, blur: BlurEvidence?): String {
        if (eye == null && blur == null) return JSON_NULL
        return buildString {
            append('{')
            appendKey(KEY_SCHEMA); append(1); append(',')
            appendKey("eye"); append(encodeEye(eye)); append(',')
            appendKey("blur"); append(encodeBlur(blur))
            append('}')
        }
    }

    /**
     * Phase A exposure payload stored in `photo_features.qualitySignals`. It is merged with the
     * Phase B eye/blur payload by [mergeExposure]; it never affects recommendation or UI.
     */
    fun encodeExposureSignals(exposure: ExposureEvidence?): String {
        if (exposure == null) return JSON_NULL
        return buildString {
            append('{')
            appendKey(KEY_SCHEMA); append(EXPOSURE_SCHEMA_VERSION); append(',')
            appendKey(KEY_EXPOSURE); append(encodeExposure(exposure))
            append('}')
        }
    }

    fun encodeExposure(exposure: ExposureEvidence): String = buildString {
        append('{')
        appendKey(KEY_BRIGHT_FRACTION); append(exposure.brightFraction); append(',')
        appendKey(KEY_DARK_FRACTION); append(exposure.darkFraction); append(',')
        appendKey(KEY_MEAN_LUMA); append(exposure.meanLuma); append(',')
        appendKey(KEY_RULE_VERSION); append(exposure.ruleVersion)
        append('}')
    }

    fun decodeExposure(json: String?): ExposureEvidence? {
        if (json.isNullOrBlank()) return null
        val fields = RootObjectParser(json).parseOrNull() ?: return null
        val bright = fields.floatOrNull(KEY_BRIGHT_FRACTION) ?: return null
        val dark = fields.floatOrNull(KEY_DARK_FRACTION) ?: return null
        val mean = fields.floatOrNull(KEY_MEAN_LUMA) ?: return null
        val ruleVersion = fields.int(KEY_RULE_VERSION) ?: return null
        if (bright !in 0f..1f || dark !in 0f..1f || mean !in 0f..1f) return null
        return ExposureEvidence(bright, dark, mean, ruleVersion)
    }

    /**
     * Persists Phase A exposure when Phase B later replaces qualitySignals with eye/blur data.
     * The exposure object is extracted from the existing payload and appended to the incoming one.
     */
    fun mergeExposure(existing: String?, incoming: String): String {
        if (existing.isNullOrBlank() || !existing.contains("\"$KEY_EXPOSURE\"")) return incoming
        if (incoming.contains("\"$KEY_EXPOSURE\"")) return incoming
        val exposure = extractObject(existing, KEY_EXPOSURE) ?: return incoming
        val trimmed = incoming.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return incoming
        return trimmed.dropLast(1) + ",\"$KEY_EXPOSURE\":" + exposure + "}"
    }

    /** Test-only access to the deterministic exposure object extraction. */
    internal fun extractForTest(json: String, key: String): String? = extractObject(json, key)

    /** Extracts a top-level object value by key; only used for the flat internal exposure payload. */
    private fun extractObject(json: String, key: String): String? {
        val marker = "\"$key\":"
        val start = json.indexOf(marker)
        if (start < 0) return null
        var index = start + marker.length
        while (index < json.length && json[index].isWhitespace()) index++
        if (index >= json.length || json[index] != '{') return null
        val objectStart = index
        var depth = 0
        while (index < json.length) {
            when (json[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return json.substring(objectStart, index + 1)
                }
            }
            index++
        }
        return null
    }

    /**
     * Encodes the internal group summary persisted in `similar_groups.qualitySummary`.
     * [checked] photos were processed in the group, [closed] are reliable-closed, [unknown] are
     * every non-OPEN/non-CLOSED state (UNKNOWN, NO_FACE, PARTIAL).
     */
    fun encodeGroupSummary(ruleVersion: Int, checked: Int, closed: Int, unknown: Int): String =
        buildString {
            append('{')
            appendKey(KEY_SCHEMA); append(GROUP_SUMMARY_SCHEMA_VERSION); append(',')
            appendKey(KEY_RULE_VERSION); append(ruleVersion); append(',')
            appendKey(KEY_CHECKED); append(checked); append(',')
            appendKey(KEY_CLOSED); append(closed); append(',')
            appendKey(KEY_UNKNOWN); append(unknown)
            append('}')
        }

    /** Encodes one photo's blur evidence; [evidence] null encodes to the JSON literal `null`. */
    fun encodeBlur(evidence: BlurEvidence?): String {
        if (evidence == null) return JSON_NULL
        val faceRatio = evidence.faceRatio?.takeIf { value -> value.isFinite() }
        val fullRatio = evidence.fullRatio?.takeIf { value -> value.isFinite() }
        return buildString {
            append('{')
            appendKey(KEY_SCHEMA); append(BLUR_SCHEMA_VERSION); append(',')
            appendKey(KEY_STATE); appendQuoted(evidence.state.name); append(',')
            appendKey(KEY_RULE_VERSION); append(evidence.ruleVersion); append(',')
            appendKey(KEY_FACE_RATIO)
            if (faceRatio == null) append(JSON_NULL) else append(faceRatio.toString())
            append(',')
            appendKey(KEY_FULL_RATIO)
            if (fullRatio == null) append(JSON_NULL) else append(fullRatio.toString())
            append(',')
            appendKey(KEY_CONFOUND); append(evidence.confound)
            append('}')
        }
    }

    /** Decodes [encodeBlur] output; null/garbage/incompatible payloads decode to `null` (UNKNOWN). */
    fun decodeBlur(json: String?): BlurEvidence? {
        if (json.isNullOrBlank()) return null
        val fields = RootObjectParser(json).parseOrNull() ?: return null
        if (fields.int(KEY_SCHEMA) != BLUR_SCHEMA_VERSION) return null
        val state = fields.text(KEY_STATE)?.let { name ->
            BlurState.entries.firstOrNull { it.name == name }
        } ?: return null
        val ruleVersion = fields.int(KEY_RULE_VERSION) ?: return null
        val faceRatio = fields.floatOrNull(KEY_FACE_RATIO) ?: if (fields[KEY_FACE_RATIO] == JsonToken.Null) null else return null
        val fullRatio = fields.floatOrNull(KEY_FULL_RATIO) ?: if (fields[KEY_FULL_RATIO] == JsonToken.Null) null else return null
        if (faceRatio != null && !faceRatio.isFinite()) return null
        if (fullRatio != null && !fullRatio.isFinite()) return null
        val confound = fields.bool(KEY_CONFOUND) ?: false
        return BlurEvidence(
            state = state,
            ruleVersion = ruleVersion,
            faceRatio = faceRatio,
            fullRatio = fullRatio,
            confound = confound
        )
    }

    /** Encodes the internal S4 blur group summary. */
    fun encodeBlurGroupSummary(ruleVersion: Int, checked: Int, hard: Int, unknown: Int): String =
        buildString {
            append('{')
            appendKey(KEY_SCHEMA); append(GROUP_SUMMARY_SCHEMA_VERSION); append(',')
            appendKey(KEY_RULE_VERSION); append(ruleVersion); append(',')
            appendKey(KEY_CHECKED); append(checked); append(',')
            appendKey(KEY_HARD); append(hard); append(',')
            appendKey(KEY_UNKNOWN); append(unknown)
            append('}')
        }

    private fun StringBuilder.appendKey(key: String) {
        appendQuoted(key)
        append(':')
    }

    private fun StringBuilder.appendQuoted(value: String) {
        append('"')
        for (character in value) {
            when {
                character == '"' -> append("\\\"")
                character == '\\' -> append("\\\\")
                character < ' ' -> append("\\u").append(character.code.toString(16).padStart(4, '0'))
                else -> append(character)
            }
        }
        append('"')
    }

    private fun Map<String, JsonToken>.text(key: String): String? =
        (this[key] as? JsonToken.Text)?.value

    private fun Map<String, JsonToken>.int(key: String): Int? =
        (this[key] as? JsonToken.Number)?.raw?.toIntOrNull()

    private fun Map<String, JsonToken>.floatOrNull(key: String): Float? =
        (this[key] as? JsonToken.Number)?.raw?.toFloatOrNull()?.takeIf { it.isFinite() }

    private fun Map<String, JsonToken>.bool(key: String): Boolean? =
        (this[key] as? JsonToken.Bool)?.value
}

private sealed interface JsonToken {
    data class Text(val value: String) : JsonToken
    data class Number(val raw: String) : JsonToken
    data class Bool(val value: Boolean) : JsonToken
    data object Null : JsonToken
}

/** Strict root-object-only parser for the fixed codec payloads; any deviation yields null. */
private class RootObjectParser(private val text: String) {
    private var position = 0

    fun parseOrNull(): Map<String, JsonToken>? = try {
        val fields = parseObject()
        skipWhitespace()
        if (position != text.length) null else fields
    } catch (error: RuntimeException) {
        null
    }

    private fun parseObject(): Map<String, JsonToken> {
        skipWhitespace()
        expect('{')
        val fields = LinkedHashMap<String, JsonToken>()
        skipWhitespace()
        if (peekOrNull() == '}') {
            position++
            return fields
        }
        while (true) {
            skipWhitespace()
            val key = parseString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            fields[key] = parseValue()
            skipWhitespace()
            when (next()) {
                ',' -> continue
                '}' -> return fields
                else -> throw IllegalArgumentException("Expected , or } at $position")
            }
        }
    }

    private fun parseValue(): JsonToken {
        skipWhitespace()
        return when (val character = peek()) {
            '"' -> JsonToken.Text(parseString())
            't' -> {
                expectLiteral("true")
                JsonToken.Bool(true)
            }
            'f' -> {
                expectLiteral("false")
                JsonToken.Bool(false)
            }
            'n' -> {
                expectLiteral(JSON_NULL)
                JsonToken.Null
            }
            '-', in '0'..'9' -> parseNumber()
            else -> throw IllegalArgumentException("Unexpected value start '$character' at $position")
        }
    }

    private fun parseNumber(): JsonToken.Number {
        val start = position
        if (peekOrNull() == '-') position++
        while (true) {
            val character = peekOrNull() ?: break
            val isNumberCharacter = character in '0'..'9' || character == '.' ||
                character == 'e' || character == 'E' || character == '+' || character == '-'
            if (!isNumberCharacter) break
            position++
        }
        if (position == start) throw IllegalArgumentException("Empty number at $start")
        return JsonToken.Number(text.substring(start, position))
    }

    private fun parseString(): String {
        expect('"')
        val builder = StringBuilder()
        while (true) {
            when (val character = next()) {
                '"' -> return builder.toString()
                '\\' -> when (val escaped = next()) {
                    '"' -> builder.append('"')
                    '\\' -> builder.append('\\')
                    '/' -> builder.append('/')
                    'b' -> builder.append('\b')
                    'f' -> builder.append('\u000C')
                    'n' -> builder.append('\n')
                    'r' -> builder.append('\r')
                    't' -> builder.append('\t')
                    'u' -> {
                        if (position + 4 > text.length) throw IllegalArgumentException("Bad unicode escape")
                        builder.append(text.substring(position, position + 4).toInt(16).toChar())
                        position += 4
                    }
                    else -> throw IllegalArgumentException("Bad escape '$escaped' at $position")
                }
                else -> builder.append(character)
            }
        }
    }

    private fun skipWhitespace() {
        while (true) {
            val character = peekOrNull() ?: return
            if (character != ' ' && character != '\n' && character != '\r' && character != '\t') return
            position++
        }
    }

    private fun expect(expected: Char) {
        if (next() != expected) throw IllegalArgumentException("Expected '$expected' at ${position - 1}")
    }

    private fun expectLiteral(literal: String) {
        if (!text.startsWith(literal, position)) {
            throw IllegalArgumentException("Expected '$literal' at $position")
        }
        position += literal.length
    }

    private fun next(): Char = if (position < text.length) {
        text[position++]
    } else {
        throw IllegalArgumentException("Unexpected end of JSON")
    }

    private fun peek(): Char = peekOrNull() ?: throw IllegalArgumentException("Unexpected end of JSON")

    private fun peekOrNull(): Char? = if (position < text.length) text[position] else null

    private companion object {
        const val JSON_NULL = "null"
    }
}
