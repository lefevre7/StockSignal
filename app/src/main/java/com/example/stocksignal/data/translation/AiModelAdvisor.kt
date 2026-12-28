package com.example.stocksignal.data.translation

/**
 * What the phone has right now, for the recommendation (answer 54A, first step): its total memory and the memory free at
 * this moment as Android reports them, and why its GPU can't be used (null when it can).
 */
data class DeviceState(
    val totalMemoryMb: Int,
    val availableMemoryMb: Int,
    val gpuBlockedReason: String?
) {
    val gpuUsable: Boolean get() = gpuBlockedReason == null

    /** What Android can usually free by closing background apps, counted as [AiModelAdvisor.RECLAIMABLE_SHARE] of the total. */
    val reclaimableMemoryMb: Int get() = (totalMemoryMb * AiModelAdvisor.RECLAIMABLE_SHARE).toInt()

    /** Memory that can hold a model right now: what is free plus what closing background apps frees (answer 64). */
    val memoryBudgetMb: Int get() = availableMemoryMb + reclaimableMemoryMb
}

/**
 * Which model to recommend for this phone right now (the owner's answers 55A and 64, 2026-12-28): the tiers of 55A pick a
 * model from the phone's total memory and whether its GPU works; then the memory free right now can step that pick down
 * to a smaller model that fits. Peak memory per model comes from [LocalModelSpec.reference] (measured on a Galaxy S21 FE;
 * Gemma 4 E2B's CPU figure on the 4 GB emulator).
 */
object AiModelAdvisor {
    /**
     * Phones report less memory than they are sold with (the 6 GB S21 FE reports 5,365 MB), so 5 GiB counts as a 6 GB
     * phone and 7 GiB as an 8 GB phone.
     */
    const val SIX_GB_PHONE_MB = 5 * 1024
    const val EIGHT_GB_PHONE_MB = 7 * 1024

    /**
     * Share of the total memory Android can usually free by closing background apps. On the S21 FE (5,365 MB) that is
     * about 0.8 GB; in the owner's phone runs Android freed about 0.1–1.4 GB that way.
     */
    const val RECLAIMABLE_SHARE = 0.15

    enum class Fit {
        /** The tier's model fits in what is free right now. */
        FITS,
        /** The tier's model doesn't fit right now; a smaller one does. */
        STEPPED_DOWN,
        /** Not even the smallest model fits right now: it is recommended anyway, with advice to close apps. */
        TOO_LITTLE_FREE
    }

    data class Recommendation(
        val spec: LocalModelSpec,
        val backend: LlmBackend,
        val fit: Fit,
        /** The model the tiers picked before the free-memory check (the same as [spec] when it fits). */
        val tierSpec: LocalModelSpec,
        val device: DeviceState
    ) {
        val peakMemoryMb: Int? get() = spec.referenceFor(backend)?.peakMemoryMb
        val tierPeakMemoryMb: Int? get() = tierSpec.referenceFor(backend)?.peakMemoryMb
    }

    fun recommend(device: DeviceState): Recommendation {
        val backend = if (device.gpuUsable) LlmBackend.GPU else LlmBackend.CPU
        val tier = when {
            device.gpuUsable && device.totalMemoryMb >= SIX_GB_PHONE_MB -> LocalModelSpec.GEMMA_4_E2B
            !device.gpuUsable && device.totalMemoryMb >= EIGHT_GB_PHONE_MB -> LocalModelSpec.GEMMA_4_E2B
            !device.gpuUsable && device.totalMemoryMb >= SIX_GB_PHONE_MB -> LocalModelSpec.BONSAI_2_4B
            else -> LocalModelSpec.BONSAI_2_2B
        }
        val budget = device.memoryBudgetMb
        fun peak(spec: LocalModelSpec): Int = spec.referenceFor(backend)?.peakMemoryMb ?: Int.MAX_VALUE
        if (peak(tier) <= budget) return Recommendation(tier, backend, Fit.FITS, tier, device)
        // Step down only: the most accurate model, no more accurate than the tier's pick, that fits right now.
        val smaller = LocalModelSpec.ALL
            .filter { it.id != tier.id && it.testsCorrectPercent <= tier.testsCorrectPercent }
            .sortedByDescending { it.testsCorrectPercent }
            .firstOrNull { peak(it) <= budget }
        if (smaller != null) return Recommendation(smaller, backend, Fit.STEPPED_DOWN, tier, device)
        val smallest = LocalModelSpec.ALL.minBy { peak(it) }
        return Recommendation(smallest, backend, Fit.TOO_LITTLE_FREE, tier, device)
    }
}
