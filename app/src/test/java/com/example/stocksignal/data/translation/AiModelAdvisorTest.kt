package com.example.stocksignal.data.translation

import com.example.stocksignal.data.translation.AiModelAdvisor.Fit
import org.junit.Assert.assertEquals
import org.junit.Test

/** The owner's answers 55A (tiers by total memory and GPU) and 64 (free memory right now can step the pick down). */
class AiModelAdvisorTest {

    private fun phone(totalMb: Int, freeMb: Int, gpu: Boolean = true) =
        DeviceState(totalMemoryMb = totalMb, availableMemoryMb = freeMb, gpuBlockedReason = if (gpu) null else "OpenCL not available")

    private fun assertPick(device: DeviceState, spec: LocalModelSpec, backend: LlmBackend, fit: Fit) {
        val rec = AiModelAdvisor.recommend(device)
        assertEquals(spec.label, rec.spec.label)
        assertEquals(backend, rec.backend)
        assertEquals(fit, rec.fit)
    }

    @Test
    fun `the owner's s21 fe gets gemma on the gpu`() {
        // 5,365 MB reported for its 6 GB, 1,677 MB free: 1,677 + 804 = 2,481 MB can hold a model; Gemma needs 1,860.
        val s21 = phone(5_365, 1_677)
        assertEquals(804, s21.reclaimableMemoryMb)
        assertEquals(2_481, s21.memoryBudgetMb)
        assertPick(s21, LocalModelSpec.GEMMA_4_E2B, LlmBackend.GPU, Fit.FITS)
        assertEquals(1_860, AiModelAdvisor.recommend(s21).peakMemoryMb)
    }

    @Test
    fun `tiers follow total memory and the gpu`() {
        assertPick(phone(7_500, 4_000, gpu = false), LocalModelSpec.GEMMA_4_E2B, LlmBackend.CPU, Fit.FITS)
        assertPick(phone(5_500, 2_000, gpu = false), LocalModelSpec.BONSAI_2_4B, LlmBackend.CPU, Fit.FITS)
        assertPick(phone(3_700, 1_500), LocalModelSpec.BONSAI_2_2B, LlmBackend.GPU, Fit.FITS)
        assertPick(phone(3_700, 1_500, gpu = false), LocalModelSpec.BONSAI_2_2B, LlmBackend.CPU, Fit.FITS)
        // The 6 GB line is 5 GiB as reported; just under it counts as a 4 GB phone.
        assertPick(phone(5_119, 3_000), LocalModelSpec.BONSAI_2_2B, LlmBackend.GPU, Fit.FITS)
        assertPick(phone(5_120, 3_000), LocalModelSpec.GEMMA_4_E2B, LlmBackend.GPU, Fit.FITS)
        // The 8 GB line is 7 GiB.
        assertPick(phone(7_167, 3_000, gpu = false), LocalModelSpec.BONSAI_2_4B, LlmBackend.CPU, Fit.FITS)
    }

    @Test
    fun `too little free right now steps down to a smaller model`() {
        // 1,000 + 804 = 1,804 MB: Gemma (1,860) doesn't fit; the 4B needs more still on the GPU, so the 2B (1,140).
        val rec = AiModelAdvisor.recommend(phone(5_365, 1_000))
        assertEquals(LocalModelSpec.BONSAI_2_2B, rec.spec)
        assertEquals(Fit.STEPPED_DOWN, rec.fit)
        assertEquals(LocalModelSpec.GEMMA_4_E2B, rec.tierSpec)
        assertEquals(1_860, rec.tierPeakMemoryMb)
        // Without a GPU on an 8 GB phone: Gemma on the CPU (3,016) doesn't fit 1,500 + 1,125; the 4B (1,919) does.
        assertPick(phone(7_500, 1_500, gpu = false), LocalModelSpec.BONSAI_2_4B, LlmBackend.CPU, Fit.STEPPED_DOWN)
    }

    @Test
    fun `when nothing fits the smallest model is recommended anyway`() {
        val rec = AiModelAdvisor.recommend(phone(3_700, 300))
        assertEquals(LocalModelSpec.BONSAI_2_2B, rec.spec)
        assertEquals(Fit.TOO_LITTLE_FREE, rec.fit)
        assertPick(phone(0, 0, gpu = false), LocalModelSpec.BONSAI_2_2B, LlmBackend.CPU, Fit.TOO_LITTLE_FREE)
    }

    @Test
    fun `seconds per stock come from the typical prompt and answer`() {
        // Gemma on the S21 FE's GPU: 1,430 / 409.8 + 200 / 19.5 = 13.7 s.
        assertEquals(13.75, LocalModelSpec.GEMMA_4_E2B.reference.gpu!!.secondsPerStock()!!, 0.01)
        assertEquals(null, LocalModelSpec.GEMMA_4_E2B.reference.cpu!!.secondsPerStock())
        assertEquals(null, BackendMeasurement(0.0, 1.0, 1, "x").secondsPerStock())
        assertEquals(null, BackendMeasurement(1.0, null, 1, "x").secondsPerStock())
    }
}
