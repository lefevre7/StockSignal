package com.example.stocksignal.ui.settings

import com.example.stocksignal.data.translation.AiModelAdvisor
import com.example.stocksignal.data.translation.DeviceState
import com.example.stocksignal.data.translation.LlmBackend
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.SpeedTestState
import com.example.stocksignal.data.translation.LocalModelSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiModelsStateTest {

    private val s21 = AiModelAdvisor.recommend(DeviceState(5_365, 1_677, null))
    private val noGpu = AiModelAdvisor.recommend(DeviceState(5_500, 2_500, "emulator detected"))

    @Test
    fun `with no model on the phone every row shows its reference phone's figures`() {
        val card = AiModelsState.build(LocalModelSpec.ALL, active = null, recommendation = s21, speedTest = null, speedTestState = SpeedTestState.Idle)

        assertFalse(card.hasModel)
        assertNull(card.speedTest)
        assertEquals(listOf(false, false, false), card.rows.map { it.onPhone })
        assertEquals(listOf(true, false, false), card.rows.map { it.recommended })
        assertEquals(listOf("2.6 GB", "1.2 GB", "519 MB"), card.rows.map { it.downloadSize })
        assertTrue(card.rows.all { it.source == "Measured on a Galaxy S21 FE's GPU." })
        assertEquals("Thinking lowers this model's accuracy (83% → 71% correct on our tests).", card.rows[2].thinkingWarning)
        assertEquals("Created using Bonsai by Prism ML (Apache-2.0).", card.rows[1].attribution)
        assertNull(card.rows[0].attribution)
    }

    @Test
    fun `a phone without a working gpu shows the cpu figures`() {
        val card = AiModelsState.build(LocalModelSpec.ALL, active = null, recommendation = noGpu, speedTest = null, speedTestState = SpeedTestState.Idle)

        assertEquals("Bonsai 2 4B", card.rows.single { it.recommended }.label)
        assertEquals("Memory measured on the 4 GB emulator's CPU; speed not measured on a phone.", card.rows[0].source)
        assertEquals("Measured on a Galaxy S21 FE's CPU.", card.rows[2].source)
    }

    @Test
    fun `the model on the phone shows this phone's speed test`() {
        val active = LocalModelSpec.BONSAI_2_2B
        val tested = LocalModelService.SpeedTestResult(
            modelId = active.id,
            gpu = LocalModelService.BackendSpeed(100.0, 5.0, 1_000),
            cpu = LocalModelService.BackendSpeed(200.0, 20.0, 1_200),
            chosen = LlmBackend.CPU,
            gpuNote = null,
            cpuNote = null
        )

        val card = AiModelsState.build(LocalModelSpec.ALL, active, s21, tested, SpeedTestState.Done(tested))

        val row = card.rows.single { it.id == active.id }
        assertTrue(row.onPhone)
        assertEquals("Measured on this phone's CPU.", row.source)
        assertEquals(
            "519 MB download · about 1.2 GB of memory while running · about 17 s a stock · 83% correct on our tests",
            row.note
        )
        assertTrue(card.speedTest!!.startsWith("Speed test on this phone:"))
        assertFalse(card.speedTestRunning)
    }

    @Test
    fun `the speed test line says when it runs or hasn't run`() {
        val active = LocalModelSpec.GEMMA_4_E2B
        val running = AiModelsState.build(LocalModelSpec.ALL, active, null, null, SpeedTestState.Running)
        assertEquals("Testing speed on this phone…", running.speedTest)
        assertTrue(running.speedTestRunning)
        assertNull(running.recommendationTitle)
        // With no recommendation the rows assume a GPU.
        assertEquals("Measured on a Galaxy S21 FE's GPU.", running.rows[0].source)

        val untested = AiModelsState.build(LocalModelSpec.ALL, active, s21, null, SpeedTestState.Idle)
        assertEquals("Not speed-tested on this phone yet.", untested.speedTest)
        // A result for another model doesn't count.
        val other = LocalModelService.SpeedTestResult("bonsai-2-2b", null, null, null, "x", "y")
        assertEquals("Not speed-tested on this phone yet.", AiModelsState.build(LocalModelSpec.ALL, active, s21, other, SpeedTestState.Idle).speedTest)
        // A test where nothing started leaves the reference figures.
        val failed = LocalModelService.SpeedTestResult(active.id, null, null, null, "it didn't start", "it didn't start")
        val card = AiModelsState.build(LocalModelSpec.ALL, active, s21, failed, SpeedTestState.Done(failed))
        assertEquals("Measured on a Galaxy S21 FE's GPU.", card.rows[0].source)
        assertTrue(card.speedTest!!.endsWith("Neither started on this phone."))
    }
}
