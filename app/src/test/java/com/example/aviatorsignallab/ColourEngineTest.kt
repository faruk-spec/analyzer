package com.example.aviatorsignallab

import com.example.aviatorsignallab.engine.colour.ColourChoice
import com.example.aviatorsignallab.engine.colour.ColourDraw
import com.example.aviatorsignallab.engine.colour.ColourPredictionModel
import com.example.aviatorsignallab.engine.colour.ColourProtocolEngine
import com.example.aviatorsignallab.engine.colour.ColourRoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ColourEngineTest {

    @Test
    fun testGetHistoryIssuePageParsingAndRoomSeparation() {
        val engine = ColourProtocolEngine()

        assertEquals(ColourRoom.ROOM_30S, ColourRoom.fromPeriodId("20260929100052317"))
        assertEquals(ColourRoom.ROOM_1M, ColourRoom.fromPeriodId("20260929100011158"))
        assertEquals(ColourRoom.ROOM_3M, ColourRoom.fromPeriodId("20260929100020386"))
        assertEquals(ColourRoom.ROOM_5M, ColourRoom.fromPeriodId("20260929100030231"))

        val payload1m = """
        {
          "data": {
            "list": [
              {"issueNumber":"20260929100011122","number":"6","color":"red","premium":"6","sum":0},
              {"issueNumber":"20260929100011121","number":"5","color":"green,violet","premium":"5","sum":0},
              {"issueNumber":"20260929100011120","number":"0","color":"red,violet","premium":"0","sum":0},
              {"issueNumber":"20260929100011119","number":"3","color":"green","premium":"3","sum":0}
            ]
          },
          "code": 0
        }
        """.trimIndent()

        val payload30s = """
        {"data":{"list":[{"issueNumber":"20260929100052317","number":"7","color":"green","premium":"7","sum":0}]}}
        """.trimIndent()

        engine.processPayload("FETCH", "https://draw.ar-lottery06.com/WinGo/WinGo_1M/GetHistoryIssuePage.json", payload1m)
        engine.processPayload("FETCH", "https://draw.ar-lottery06.com/WinGo/WinGo_30S/GetHistoryIssuePage.json", payload30s)

        val hist1m = engine.getRecentResults(ColourRoom.ROOM_1M)
        val hist30s = engine.getRecentResults(ColourRoom.ROOM_30S)

        assertEquals(4, hist1m.size)
        assertEquals(6, hist1m[0].number)
        assertEquals("RED", hist1m[0].baseColour)
        assertFalse(hist1m[0].isViolet)

        assertEquals(5, hist1m[1].number)
        assertEquals("GREEN", hist1m[1].baseColour)
        assertTrue(hist1m[1].isViolet)

        assertEquals(0, hist1m[2].number)
        assertEquals("RED", hist1m[2].baseColour)
        assertTrue(hist1m[2].isViolet)

        assertEquals(1, hist30s.size)
        assertEquals(7, hist30s[0].number)
    }

    @Test
    fun testPredictionTargetPeriodAlignmentAndLiveAudit() {
        val engine = ColourProtocolEngine()
        engine.setActiveRoom(ColourRoom.ROOM_30S)

        // Feed 16 initial draws (ending at ...0016)
        val initialDraws = (16 downTo 1).map { idx ->
            val num = if (idx % 3 == 0) 1 else 3 // strong Green trend so model commits an actionable or directional prediction
            makeDraw("202609291000500%02d".format(idx), num)
        }
        engine.updateRoomHistory(ColourRoom.ROOM_30S, initialDraws)

        val state = engine.roomStates[ColourRoom.ROOM_30S]!!
        assertEquals("20260929100050017", state.prediction.targetPeriod)
        assertTrue(state.pendingPredictions.containsKey("20260929100050017"))

        // Now draw 17 arrives as number 7 (GREEN)
        val draw17 = makeDraw("20260929100050017", 7)
        engine.updateRoomHistory(ColourRoom.ROOM_30S, listOf(draw17))

        val stats = engine.getAuditStats(ColourRoom.ROOM_30S)
        assertEquals(1, stats.totalAudited)
        assertEquals("20260929100050018", state.prediction.targetPeriod)
    }

    @Test
    fun testColourModelCalibrationAndProbabilitiesSumCleanly() {
        // 30 draws with alternating Red/Green + occasional digits
        val draws = (30 downTo 1).map { i ->
            val digit = when {
                i % 5 == 0 -> 1 // GREEN
                i % 2 == 0 -> 7 // GREEN
                else -> 2       // RED
            }
            makeDraw("202609291000100%02d".format(i), digit)
        }

        val pred = ColourPredictionModel.predict(draws, "20260929100010031")
        assertEquals("20260929100010031", pred.targetPeriod)
        assertTrue(abs((pred.greenProbabilityPct + pred.redProbabilityPct) - 100.0) <= 0.25)
        assertTrue(abs((pred.bigProbabilityPct + pred.smallProbabilityPct) - 100.0) <= 0.25)
        assertTrue(pred.walkForwardSampleCount > 0)
        assertEquals(6, pred.subModelSignals.size)
        assertEquals(10, pred.allDigits.size)
        assertEquals(3, pred.topDigits.size)

        val digitSum = pred.allDigits.sumOf { it.probabilityPct }
        assertTrue("Digit probabilities should sum near 100%, got $digitSum", abs(digitSum - 100.0) <= 1.5)
    }

    @Test
    fun testPendingPredictionUpgradesWhenDelayedPreviousDrawArrives() {
        val engine = ColourProtocolEngine()
        engine.setActiveRoom(ColourRoom.ROOM_30S)

        val initial = (10 downTo 1).map { idx ->
            makeDraw("202609291000500%02d".format(idx), if (idx % 2 == 0) 2 else 7)
        }
        engine.updateRoomHistory(ColourRoom.ROOM_30S, initial)

        // DOM advances to period 12 before period 11 draw arrives from CDN
        engine.updateRoomIssue(ColourRoom.ROOM_30S, "20260929100050012", 29, false, "DOM")
        val state = engine.roomStates[ColourRoom.ROOM_30S]!!
        val beforeBasedOn = state.pendingPredictions["20260929100050012"]?.basedOnLatestPeriod
        assertEquals("20260929100050010", beforeBasedOn)

        // Now period 11 arrives from CDN -> pending prediction for period 12 MUST upgrade to include 11
        engine.updateRoomHistory(ColourRoom.ROOM_30S, listOf(makeDraw("20260929100050011", 9)))
        val afterBasedOn = state.pendingPredictions["20260929100050012"]?.basedOnLatestPeriod
        assertEquals("20260929100050011", afterBasedOn)
    }

    @Test
    fun testInsufficientHistoryReturnsHoldWithoutFabrication() {
        val twoDraws = listOf(
            makeDraw("20260929100010002", 4),
            makeDraw("20260929100010001", 9)
        )
        val pred = ColourPredictionModel.predict(twoDraws)
        assertFalse(pred.isActionable)
        assertEquals("HOLD", pred.recommendedMarket)
        assertEquals(ColourChoice.HOLD, pred.predictedColour)
    }

    private fun makeDraw(periodId: String, number: Int): ColourDraw {
        return ColourDraw(
            periodId = periodId,
            number = number,
            size = if (number >= 5) "BIG" else "SMALL",
            colour = when (number) {
                0 -> "RED_VIOLET"
                5 -> "GREEN_VIOLET"
                1, 3, 7, 9 -> "GREEN"
                else -> "RED"
            },
            baseColour = if (number % 2 == 1) "GREEN" else "RED",
            isViolet = (number == 0 || number == 5)
        )
    }
}
