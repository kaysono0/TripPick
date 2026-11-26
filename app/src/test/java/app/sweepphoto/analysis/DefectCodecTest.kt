package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Internal JSON codec used by the workspace controller to persist eye evidence. It must be
 * deterministic, dependency-free and fail closed: malformed/unknown payloads decode to UNKNOWN
 * (null), never to OPEN/CLOSED.
 */
class DefectCodecTest {

    @Test
    fun closedEvidenceEncodesToExactDeterministicJson() {
        val evidence = EyeEvidence(
            state = EyeState.CLOSED,
            ruleVersion = 1,
            faceCount = 2,
            reliableFaceCount = 1,
            minEyeBlink = 0.42f
        )

        assertEquals(
            "{\"schema\":1,\"state\":\"CLOSED\",\"ruleVersion\":1,\"faceCount\":2," +
                "\"reliableFaceCount\":1,\"minEyeBlink\":0.42}",
            DefectCodec.encodeEye(evidence)
        )
        assertEquals(DefectCodec.encodeEye(evidence), DefectCodec.encodeEye(evidence))
    }

    @Test
    fun nullEvidenceEncodesAndDecodesAsAbsent() {
        assertEquals("null", DefectCodec.encodeEye(null))
        assertNull(DefectCodec.decodeEye(null))
        assertNull(DefectCodec.decodeEye(""))
        assertNull(DefectCodec.decodeEye("   "))
        assertNull(DefectCodec.decodeEye("null"))
    }

    @Test
    fun everyStateRoundTrips() {
        for (state in EyeState.entries) {
            val evidence = EyeEvidence(
                state = state,
                ruleVersion = DefectRules.RULE_VERSION,
                faceCount = 3,
                reliableFaceCount = 2,
                minEyeBlink = 0.1234567f
            )
            assertEquals(evidence, DefectCodec.decodeEye(DefectCodec.encodeEye(evidence)))
        }
    }

    @Test
    fun nullBlinkRoundTrips() {
        val evidence = EyeEvidence(state = EyeState.NO_FACE, faceCount = 0, reliableFaceCount = 0)

        val decoded = DefectCodec.decodeEye(DefectCodec.encodeEye(evidence))

        assertEquals(evidence, decoded)
        assertNull(decoded?.minEyeBlink)
    }

    @Test
    fun nonFiniteBlinkIsPersistedAsAbsentInsteadOfInvalidJson() {
        val evidence = EyeEvidence(state = EyeState.PARTIAL, minEyeBlink = Float.NaN)

        val json = DefectCodec.encodeEye(evidence)

        assertTrue(json.contains("\"minEyeBlink\":null"))
        assertNull(DefectCodec.decodeEye(json)?.minEyeBlink)
    }

    @Test
    fun ruleVersionIsCarriedThroughForStalenessChecks() {
        val stale = EyeEvidence(state = EyeState.CLOSED, ruleVersion = 0, faceCount = 1, reliableFaceCount = 1)

        val decoded = DefectCodec.decodeEye(DefectCodec.encodeEye(stale))

        assertEquals(0, decoded?.ruleVersion)
    }

    @Test
    fun unknownOrFutureSchemaDecodesToAbsent() {
        assertNull(
            DefectCodec.decodeEye(
                "{\"schema\":2,\"state\":\"OPEN\",\"ruleVersion\":1,\"faceCount\":0," +
                    "\"reliableFaceCount\":0,\"minEyeBlink\":null}"
            )
        )
        assertNull(DefectCodec.decodeEye("{}"))
    }

    @Test
    fun malformedJsonDecodesToAbsent() {
        val malformed = listOf(
            "",
            "not json",
            "[]",
            "{\"schema\":1",
            "{\"schema\":1,\"state\":\"OPEN\"}",
            "{\"schema\":1,\"state\":\"SLEEPY\",\"ruleVersion\":1,\"faceCount\":0," +
                "\"reliableFaceCount\":0,\"minEyeBlink\":null}",
            "{\"schema\":1,\"state\":\"OPEN\",\"ruleVersion\":\"1\",\"faceCount\":0," +
                "\"reliableFaceCount\":0,\"minEyeBlink\":null}",
            "{\"schema\":1,\"state\":\"OPEN\",\"ruleVersion\":1,\"faceCount\":2," +
                "\"reliableFaceCount\":3,\"minEyeBlink\":null}",
            "{\"schema\":1,\"state\":\"OPEN\",\"ruleVersion\":1,\"faceCount\":1," +
                "\"reliableFaceCount\":1,\"minEyeBlink\":\"high\"}"
        )

        for (json in malformed) {
            assertNull("expected null for: $json", DefectCodec.decodeEye(json))
        }
    }

    @Test
    fun whitespaceAndUnknownKeysAreTolerated() {
        val json = " { \"schema\" : 1 , \"state\" : \"OPEN\" , \"ruleVersion\" : 1 , " +
            "\"faceCount\" : 1 , \"reliableFaceCount\" : 1 , \"minEyeBlink\" : 0.1 , \"future\" : true } "

        val decoded = DefectCodec.decodeEye(json)

        assertEquals(EyeState.OPEN, decoded?.state)
        assertEquals(0.1f, decoded!!.minEyeBlink!!, 0f)
    }

    @Test
    fun groupSummaryEncodesToExactDeterministicJson() {
        assertEquals(
            "{\"schema\":1,\"ruleVersion\":1,\"checked\":3,\"closed\":1,\"unknown\":1}",
            DefectCodec.encodeGroupSummary(ruleVersion = 1, checked = 3, closed = 1, unknown = 1)
        )
    }
}
