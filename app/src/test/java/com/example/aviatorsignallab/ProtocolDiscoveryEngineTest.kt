package com.example.aviatorsignallab

import com.example.aviatorsignallab.protocol.GameState
import com.example.aviatorsignallab.protocol.ProtocolDiscoveryEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolDiscoveryEngineTest {

    @Test
    fun testLobbyNoiseDoesNotTriggerFalseRounds() {
        val engine = ProtocolDiscoveryEngine()

        // Test 1: Random banner ID and lottery countdown from lobby
        val lobbyPayload1 = """{"id": "banner_top_1", "text": "Win up to 500.00", "v": 2.50}"""
        engine.processRawEvent("FETCH", "INCOMING", lobbyPayload1)

        assertEquals(GameState.UNKNOWN, engine.currentState)
        assertEquals("--", engine.currentRoundId)
        assertNull(engine.activeRound)

        // Test 2: Lottery issue draw number
        val lobbyPayload2 = """{"issue": "20260929103001", "val": 1.25, "time": 17200000}"""
        engine.processRawEvent("XHR", "INCOMING", lobbyPayload2)

        assertEquals(GameState.UNKNOWN, engine.currentState)
        assertEquals("--", engine.currentRoundId)
        assertNull(engine.activeRound)
    }

    @Test
    fun testAuthenticAviatorRoundLifecycle() {
        val engine = ProtocolDiscoveryEngine()

        // 1. Authentic Aviator Start with round_id
        val startPayload = """{"type": "round_start", "round_id": "spribe_9827361", "multiplier": 1.00}"""
        engine.processRawEvent("WEBSOCKET", "INCOMING", startPayload)

        assertEquals("spribe_9827361", engine.currentRoundId)
        assertEquals(GameState.ROUND_START, engine.currentState)

        // 2. Flying ticks
        val tickPayload = """{"type": "stage", "multiplier": 1.45}"""
        engine.processRawEvent("WEBSOCKET", "INCOMING", tickPayload)

        assertEquals(GameState.LIVE, engine.currentState)
        assertEquals(1.45, engine.currentMultiplier, 0.001)

        // 3. Crash signal
        val crashPayload = """{"type": "crash", "multiplier": 2.18, "status": "flew_away"}"""
        engine.processRawEvent("WEBSOCKET", "INCOMING", crashPayload)

        assertEquals(GameState.CRASH, engine.currentState)
        assertEquals(2.18, engine.currentMultiplier, 0.001)
    }

    @Test
    fun testSpribeAviatorExactProtocolLifecycle() {
        val engine = ProtocolDiscoveryEngine()

        // 1. Spribe Aviator cmd 84, sta 1 with rbd "25068823"
        val initPayload = """{"cmd":84,"sta":1,"rbd":"25068823","ttl":5}"""
        engine.processRawEvent("WEBSOCKET", "INCOMING", initPayload)

        assertEquals("25068823", engine.currentRoundId)
        assertEquals(GameState.ROUND_START, engine.currentState)

        // 2. Takeoff: cmd 84, sta 2, mul "1.00"
        val takeoffPayload = """{"cmd":84,"sta":2,"mul":"1.00"}"""
        engine.processRawEvent("WEBSOCKET", "INCOMING", takeoffPayload)

        assertEquals(GameState.LIVE, engine.currentState)
        assertEquals(1.00, engine.currentMultiplier, 0.001)

        // 3. Flight tick: cmd 85, mul "1.36"
        val tickPayload = """{"cmd":85,"mul":"1.36"}"""
        engine.processRawEvent("WEBSOCKET", "INCOMING", tickPayload)

        assertEquals(GameState.LIVE, engine.currentState)
        assertEquals(1.36, engine.currentMultiplier, 0.001)

        // 4. Crash: cmd 84, sta 3, mul "3.36"
        val crashPayload = """{"cmd":84,"sta":3,"mul":"3.36","ss":"6eRsQm7aJs9ZPrbw9LE7TRv2aTbFDb"}"""
        engine.processRawEvent("WEBSOCKET", "INCOMING", crashPayload)

        assertEquals(GameState.CRASH, engine.currentState)
        assertEquals(3.36, engine.currentMultiplier, 0.001)
    }

    @Test
    fun testCasinoLobbyRtpAndBlackjackRejected() {
        val engine = ProtocolDiscoveryEngine()

        // 1. Lobby RTP percentage should be rejected
        val rtpPayload = """{"type":"DOM_MULTIPLIER_UPDATE","multiplier":"97.22","rawText":"RTP\n97.22%"}"""
        engine.processRawEvent("DOM", "INTERNAL", rtpPayload)

        assertEquals(GameState.UNKNOWN, engine.currentState)
        assertEquals("--", engine.currentRoundId)

        // 2. Lobby platformList containing blackjack game should be rejected as round ID
        val lobbyCatalog = """{"data":{"popular":{"platformList":[{"vendorId":23,"gameNameEn":"MultihandBlackjackPro2","winOdds":96.01}]}}}"""
        engine.processRawEvent("XHR", "INCOMING", lobbyCatalog)

        assertEquals(GameState.UNKNOWN, engine.currentState)
        assertEquals("--", engine.currentRoundId)
    }

    @Test
    fun testCrashPacketCapturesServerSeedAndFinalMultiplier() {
        var crashCount = 0
        var crashMult = 0.0

        val listener = object : com.example.aviatorsignallab.protocol.StateChangeListener {
            override fun onStateChanged(previousState: GameState, newState: GameState, currentRoundId: String, multiplier: Double) {}
            override fun onRoundCrashDetected(roundId: String, finalMultiplier: Double, crashTimestamp: Long) {
                crashCount++
                crashMult = finalMultiplier
            }
            override fun onRoundStarted(roundId: String, startTimestamp: Long) {}
        }

        val engine = ProtocolDiscoveryEngine(listener)

        val t0 = 10000L
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":1,"rbd":"25068823","ttl":5}""", t0)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":2,"mul":"1.00"}""", t0 + 1000L)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":85,"mul":"2.45"}""", t0 + 2000L)

        assertEquals(0, crashCount)

        engine.processRawEvent(
            "WEBSOCKET",
            "INCOMING",
            """{"cmd":84,"sta":3,"mul":"2.45","ss":"6eRsQm7aJs9ZPrbw9LE7TRv2aTbFDb"}""",
            t0 + 2500L
        )

        assertEquals(1, crashCount)
        assertEquals(2.45, crashMult, 0.001)
        assertEquals("6eRsQm7aJs9ZPrbw9LE7TRv2aTbFDb", engine.lastCapturedServerSeed)
    }

    @Test
    fun testDuplicateCrashPacketDoesNotDoubleFireCrashCallback() {
        var crashCount = 0

        val listener = object : com.example.aviatorsignallab.protocol.StateChangeListener {
            override fun onStateChanged(previousState: GameState, newState: GameState, currentRoundId: String, multiplier: Double) {}
            override fun onRoundCrashDetected(roundId: String, finalMultiplier: Double, crashTimestamp: Long) {
                crashCount++
            }
            override fun onRoundStarted(roundId: String, startTimestamp: Long) {}
        }

        val engine = ProtocolDiscoveryEngine(listener)

        val t0 = 10000L
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":1,"rbd":"30001","ttl":5}""", t0)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":2,"mul":"1.00"}""", t0 + 1000L)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":85,"mul":"2.50"}""", t0 + 3000L)

        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":3,"mul":"2.50"}""", t0 + 3500L)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":3,"mul":"2.50"}""", t0 + 3600L)

        assertEquals(1, crashCount)
    }

    // --- Regression tests for the animation micro-blink / pre-crash alert reliability fixes ---

    @Test
    fun testLastCrashFinalMultiplierSurvivesNextRoundStart() {
        val engine = ProtocolDiscoveryEngine()

        val t0 = 10000L
        // Round A: takeoff, climb to 3.50x, crash
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":1,"rbd":"40001","ttl":5}""", t0)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":2,"mul":"1.00"}""", t0 + 500L)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":85,"mul":"3.50"}""", t0 + 1000L)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":3,"mul":"3.50"}""", t0 + 1500L)

        assertEquals(GameState.CRASH, engine.currentState)
        assertEquals(3.50, engine.lastCrashFinalMultiplier, 0.001)

        // Round B starts immediately after
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":1,"rbd":"40002","ttl":5}""", t0 + 2000L)

        // Bug fixed: previously activeRound?.finalMultiplier reset to 1.0 as soon as the next round's
        // GameRound was created; callers needing "what did the previous round crash at" must survive
        // past round start, since onAnimationStutter's stale-multiplier guard depends on this.
        assertEquals(3.50, engine.lastCrashFinalMultiplier, 0.001)
        assertEquals(1.0, engine.activeRound?.finalMultiplier ?: -1.0, 0.001)
    }

    @Test
    fun testLastCrashTimestampIsNotResetByNextRoundStart() {
        val engine = ProtocolDiscoveryEngine()

        val t0 = 10000L
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":1,"rbd":"50001","ttl":5}""", t0)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":2,"mul":"1.00"}""", t0 + 500L)
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":3,"mul":"2.00"}""", t0 + 1000L)

        assertEquals(t0 + 1000L, engine.lastCrashTimestamp)

        // lastCrashTimestamp must remain the real crash time across a fast-starting next round so the
        // Kotlin-side post-crash cooldown checks in onAnimationStutter cannot be defeated by the next
        // round starting quickly after the crash.
        engine.processRawEvent("WEBSOCKET", "INCOMING", """{"cmd":84,"sta":1,"rbd":"50002","ttl":5}""", t0 + 1200L)
        assertEquals(t0 + 1000L, engine.lastCrashTimestamp)
    }
}
