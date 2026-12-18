package com.example.stocksignal.ui.components

import com.example.stocksignal.data.translation.LlmBackend
import com.example.stocksignal.data.translation.LocalModelService.BackendStatus
import org.junit.Assert.assertEquals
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
    }
}
