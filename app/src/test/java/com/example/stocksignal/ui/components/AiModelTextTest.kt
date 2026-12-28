package com.example.stocksignal.ui.components

import com.example.stocksignal.data.translation.AiModelAdvisor
import com.example.stocksignal.data.translation.BackendMeasurement
import com.example.stocksignal.data.translation.DeviceState
import com.example.stocksignal.data.translation.LlmBackend
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.BackendStatus
import com.example.stocksignal.data.translation.LocalModelSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiModelTextTest {

    @Test
    fun `free space is shown in decimal gigabytes`() {
        // Gemma 4 E2B's 2,588,147,712 bytes plus 20%.
        assertEquals("Not enough free space: the AI model needs 3.1 GB free.", AiModelText.notEnoughSpace(3_105_777_254L))
        assertEquals("Not enough free space: the AI model needs 0.5 GB free.", AiModelText.notEnoughSpace(517_629_542L))
    }

    @Test
    fun `free space uses a decimal point on any phone language`() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("Not enough free space: the AI model needs 3.1 GB free.", AiModelText.notEnoughSpace(3_105_777_254L))
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }

    @Test
    fun `runs-on text names the backend and says when it is only expected`() {
        assertEquals("GPU", AiModelText.runsOn(BackendStatus(LlmBackend.GPU, confirmed = true)))
        assertEquals("CPU (slower)", AiModelText.runsOn(BackendStatus(LlmBackend.CPU, confirmed = true)))
        assertEquals("GPU (expected)", AiModelText.runsOn(BackendStatus(LlmBackend.GPU, confirmed = false)))
        assertEquals("CPU (expected, slower)", AiModelText.runsOn(BackendStatus(LlmBackend.CPU, confirmed = false)))
        assertEquals(
            "CPU (faster than the GPU on this phone)",
            AiModelText.runsOn(BackendStatus(LlmBackend.CPU, confirmed = true, cpuFasterThanGpu = true))
        )
    }

    @Test
    fun `sizes, memory and times read the way phones show them`() {
        assertEquals("2.6 GB", AiModelText.downloadSize(2_588_147_712L))
        assertEquals("1.2 GB", AiModelText.downloadSize(1_151_270_624L))
        assertEquals("519 MB", AiModelText.downloadSize(519_426_592L))
        assertEquals("1.8", AiModelText.memory(1_860))
        assertEquals("26 s", AiModelText.duration(25.8))
        assertEquals("1.5 min", AiModelText.duration(92.7))
        assertEquals(
            "Bonsai 2 2B is a 519 MB download. On mobile data it can use a lot of your data plan.",
            AiModelText.mobileDataMessage(LocalModelSpec.BONSAI_2_2B)
        )
    }

    @Test
    fun `each model's note gives size, memory, time and the share correct (57A)`() {
        val gemma = LocalModelSpec.GEMMA_4_E2B
        assertEquals(
            "2.6 GB download · about 1.8 GB of memory while running · about 14 s a stock · 93% correct on our tests",
            AiModelText.modelNote(gemma, gemma.referenceFor(LlmBackend.GPU))
        )
        // Gemma's CPU figure has no phone speed: the time is left out.
        assertEquals(
            "2.6 GB download · about 2.9 GB of memory while running · 93% correct on our tests",
            AiModelText.modelNote(gemma, gemma.referenceFor(LlmBackend.CPU))
        )
        assertEquals("519 MB download · 83% correct on our tests", AiModelText.modelNote(LocalModelSpec.BONSAI_2_2B, null))
        assertEquals(
            "1.2 GB download · about 2.0 min a stock · 90% correct on our tests",
            AiModelText.modelNote(LocalModelSpec.BONSAI_2_4B, BackendMeasurement(17.0, 5.6, 0, "this phone"))
        )
        assertEquals("Measured on a Galaxy S21 FE's GPU.", AiModelText.measurementSource(gemma.referenceFor(LlmBackend.GPU), LlmBackend.GPU))
        assertEquals(
            "Memory measured on the 4 GB emulator's CPU; speed not measured on a phone.",
            AiModelText.measurementSource(gemma.referenceFor(LlmBackend.CPU), LlmBackend.CPU)
        )
        assertEquals("Not measured on a phone yet.", AiModelText.measurementSource(null, LlmBackend.GPU))
    }

    @Test
    fun `only bonsai 2 2B gets the thinking warning (61A)`() {
        assertEquals(
            "Thinking lowers this model's accuracy (83% → 71% correct on our tests).",
            AiModelText.thinkingWarning(LocalModelSpec.BONSAI_2_2B)
        )
        assertNull(AiModelText.thinkingWarning(LocalModelSpec.GEMMA_4_E2B))
        assertNull(AiModelText.thinkingWarning(LocalModelSpec.BONSAI_2_2B.copy(thinkingTestsCorrectPercent = 90)))
    }

    @Test
    fun `the recommendation says why`() {
        val s21 = AiModelAdvisor.recommend(DeviceState(5_365, 1_677, null))
        assertEquals("Recommended for this phone right now: Gemma 4 E2B on the GPU", AiModelText.recommendationTitle(s21))
        assertEquals(
            "This phone has 5.2 GB of memory and a GPU the model can use. About 2.4 GB can hold a model right now: " +
                "1.6 GB free plus about 0.8 GB Android frees by closing background apps. Gemma 4 E2B needs about 1.8 GB " +
                "on the GPU and is the most accurate model (93% correct on our tests) and the fastest.",
            AiModelText.recommendationReason(s21)
        )
        val noGpu8 = AiModelText.recommendationReason(AiModelAdvisor.recommend(DeviceState(7_500, 4_000, "OpenCL not available")))
        assertEquals(true, noGpu8.contains("its GPU can't be used (OpenCL not available)"))
        assertEquals(true, noGpu8.endsWith("Gemma 4 E2B needs about 2.9 GB on the CPU and is the most accurate model (93% correct on our tests)."))
        val noGpu6 = AiModelText.recommendationReason(AiModelAdvisor.recommend(DeviceState(5_500, 2_500, "emulator detected")))
        assertEquals(
            true,
            noGpu6.endsWith(
                "Without a GPU, Gemma 4 E2B needs about 2.9 GB, too much for a phone with less than 8 GB. " +
                    "Bonsai 2 4B needs about 1.9 GB and is the next most accurate (90% correct on our tests)."
            )
        )
        val small = AiModelText.recommendationReason(AiModelAdvisor.recommend(DeviceState(3_700, 1_500, null)))
        assertEquals(true, small.endsWith("With less than 6 GB, the smallest model is the safe choice: Bonsai 2 2B needs about 1.1 GB (83% correct on our tests)."))
        val stepped = AiModelText.recommendationReason(AiModelAdvisor.recommend(DeviceState(5_365, 1_000, null)))
        assertEquals(
            true,
            stepped.endsWith(
                "Gemma 4 E2B suits a phone like this, but it needs about 1.8 GB, more than is free right now. " +
                    "Bonsai 2 2B needs about 1.1 GB (83% correct on our tests). Close some apps and open Settings again " +
                    "to see Gemma 4 E2B recommended."
            )
        )
        val none = AiModelText.recommendationReason(AiModelAdvisor.recommend(DeviceState(3_700, 300, null)))
        assertEquals(true, none.endsWith("Even Bonsai 2 2B, the smallest model, needs about 1.1 GB, more than is free right now. Close some apps before it runs."))
    }

    @Test
    fun `the speed test summary gives both backends and the choice`() {
        val both = LocalModelService.SpeedTestResult(
            modelId = "bonsai-2-2b",
            gpu = LocalModelService.BackendSpeed(224.79, 10.29, 1_140),
            cpu = LocalModelService.BackendSpeed(22.81, 6.67, null),
            chosen = LlmBackend.GPU,
            gpuNote = null,
            cpuNote = null
        )
        assertEquals(
            "Speed test on this phone: GPU 225 / 10.3 tokens a second, 1.1 GB of memory; CPU 22.8 / 6.7 tokens a second. " +
                "Uses the GPU, about 26 s a stock.",
            AiModelText.speedTestSummary(both)
        )
        val gpuOnly = both.copy(cpu = null, cpuNote = "it needs about 2.9 GB, more than is free right now")
        assertEquals(true, AiModelText.speedTestSummary(gpuOnly).contains("CPU not tested: it needs about 2.9 GB, more than is free right now."))
        val nothing = both.copy(gpu = null, cpu = null, chosen = null, gpuNote = null, cpuNote = null)
        assertEquals(
            "Speed test on this phone: GPU not used: not tested; CPU not tested: not tested. Neither started on this phone.",
            AiModelText.speedTestSummary(nothing)
        )
        assertEquals(
            true,
            AiModelText.speedTestSummary(both.copy(gpu = null, gpuNote = "emulator detected", chosen = LlmBackend.CPU))
                .endsWith("GPU not used: emulator detected; CPU 22.8 / 6.7 tokens a second. Uses the CPU, about 1.5 min a stock.")
        )
    }
}
