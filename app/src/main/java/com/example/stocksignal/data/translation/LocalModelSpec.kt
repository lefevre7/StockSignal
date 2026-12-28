package com.example.stocksignal.data.translation

/**
 * An on-device model the app can download, pinned by size and SHA-256 (owner's answers 45, 2026-12-16, and 50A–63A,
 * 2026-12-28). [maxTokens] is LiteRT-LM's `maxNumTokens`: the prompt and the answer together.
 */
data class LocalModelSpec(
    val label: String,
    val fileName: String,
    val url: String,
    val expectedBytes: Long,
    val expectedSha256: String,
    val maxTokens: Int,
    /** Files of models this one replaced; deleted once it is downloaded and checked. */
    val replacedFileNames: List<String> = emptyList(),
    /** Stable id, saved in preferences. */
    val id: String = fileName,
    /**
     * YNNPACK on the CPU. Bonsai's 2-bit weights need it to be fast (about 9× on the owner's phone), and Gemma 4 E2B
     * crashed without it on the emulator (see [GEMMA_4_E2B]); null leaves LiteRT-LM's default, which turns it on only
     * for models with SDPA ops.
     */
    val enableYnnpack: Boolean? = null,
    /** Share of the 114 checks on the 30 app-shaped test prompts it got right with thinking off (gemma-lab). */
    val testsCorrectPercent: Int = 0,
    /** The same with thinking on, when that is lower (only Bonsai 2 2B): shown as a warning under the model. */
    val thinkingTestsCorrectPercent: Int? = null,
    /** Speed and memory measured on a reference phone, shown until this phone's speed test replaces them. */
    val reference: ModelMeasurements = ModelMeasurements(),
    /** A line of attribution the model's license asks for, shown under it. */
    val attribution: String? = null
) {
    /** The reference measurement for [backend], if any. */
    fun referenceFor(backend: LlmBackend): BackendMeasurement? = when (backend) {
        LlmBackend.GPU -> reference.gpu
        LlmBackend.CPU -> reference.cpu
    }

    companion object {
        private const val S21_FE = "a Galaxy S21 FE"
        private const val EMULATOR = "the 4 GB emulator"

        /**
         * The two Bonsai files live in this repo's `ai_models/` (Git LFS, answer 52B) and are fetched from the commit
         * that added them, so a later change to the folder can't change what an installed app downloads.
         */
        private const val BONSAI_BASE_URL =
            "https://media.githubusercontent.com/media/lefevre7/StockSignal/48103da11e48c9e7b0d7d5aa2326872bc00d3f70/ai_models/"

        /**
         * Gemma 4 E2B for LiteRT-LM (Apache-2.0), the same pinned file ListenAndLearn uses. It replaces Gemma 3 1B
         * (and the old 270M fallback). Hugging Face hosts it: Git LFS on GitHub Free/Pro rejects files over 2 GB.
         * 106 of 114 test checks right (93%), 109 with thinking (96%). On the S21 FE's GPU: 410 / 19.5 tokens a second,
         * 1,860 MB peak (gemma-lab, 2026-12-14); its CPU run was measured only on the 4 GB emulator (3,016 MB peak).
         */
        val GEMMA_4_E2B = LocalModelSpec(
            label = "Gemma 4 E2B",
            fileName = "gemma-4-E2B-it.litertlm",
            url = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/" +
                "b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1/gemma-4-E2B-it.litertlm",
            expectedBytes = 2_588_147_712L,
            expectedSha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            maxTokens = 4096,
            replacedFileNames = listOf("gemma3-1b-it-int4.litertlm", "gemma3-270m-it-q8.litertlm"),
            id = "gemma-4-e2b",
            // As measured on the owner's phone (gemma-lab ran it with YNNPACK on). Without it our LiteRT-LM build took
            // XNNPACK's path on the CPU, which died with an illegal instruction (SIGILL) on the emulator of an M4 Mac:
            // its virtual CPU reports SVE2, which the Mac can't run (2026-12-28).
            enableYnnpack = true,
            testsCorrectPercent = 93,
            reference = ModelMeasurements(
                gpu = BackendMeasurement(409.8, 19.5, peakMemoryMb = 1_860, measuredOn = S21_FE),
                cpu = BackendMeasurement(null, null, peakMemoryMb = 3_016, measuredOn = EMULATOR)
            )
        )

        /**
         * Prism ML's Ternary Bonsai 2 4B (built from Qwen3.5-4B), its ternary weights copied exactly into a 2-bit
         * `.litertlm` (gemma-lab/bonsai2). 103 of 114 test checks (90%), 108 with thinking (95%). On the S21 FE: GPU
         * 85.6 / 9.4 tokens a second, 2,037 MB peak; CPU with YNNPACK 17.0 / 5.6, 1,919 MB.
         */
        val BONSAI_2_4B = LocalModelSpec(
            label = "Bonsai 2 4B",
            fileName = "bonsai2-4b-int2-cpu-4k.litertlm",
            url = BONSAI_BASE_URL + "bonsai2-4b-int2-cpu-4k.litertlm",
            expectedBytes = 1_151_270_624L,
            expectedSha256 = "a0fe748407853d0ca7b7f82e03c6d75c5a111279dbccdf0e51ac41524dd8b2fe",
            maxTokens = 4096,
            id = "bonsai-2-4b",
            enableYnnpack = true,
            testsCorrectPercent = 90,
            reference = ModelMeasurements(
                gpu = BackendMeasurement(85.6, 9.4, peakMemoryMb = 2_037, measuredOn = S21_FE),
                cpu = BackendMeasurement(17.0, 5.6, peakMemoryMb = 1_919, measuredOn = S21_FE)
            ),
            attribution = "Created using Bonsai by Prism ML (Apache-2.0)."
        )

        /**
         * Prism ML's Ternary Bonsai 2 2B (built from Qwen3.5-2B), exact 2-bit like the 4B. 95 of 114 test checks (83%),
         * but only 81 with thinking on (71%). On the S21 FE: GPU 224.8 / 10.3 tokens a second, 1,140 MB peak; CPU with
         * YNNPACK 22.8 / 6.7, 1,186 MB (gemma-lab, 2026-12-28).
         */
        val BONSAI_2_2B = LocalModelSpec(
            label = "Bonsai 2 2B",
            fileName = "bonsai2-2b-int2-cpu-4k.litertlm",
            url = BONSAI_BASE_URL + "bonsai2-2b-int2-cpu-4k.litertlm",
            expectedBytes = 519_426_592L,
            expectedSha256 = "261d7ef5488820d95c13c98da15dedc62980334fb6e9afe08fa33c817cf372f4",
            maxTokens = 4096,
            id = "bonsai-2-2b",
            enableYnnpack = true,
            testsCorrectPercent = 83,
            thinkingTestsCorrectPercent = 71,
            reference = ModelMeasurements(
                gpu = BackendMeasurement(224.8, 10.3, peakMemoryMb = 1_140, measuredOn = S21_FE),
                cpu = BackendMeasurement(22.8, 6.7, peakMemoryMb = 1_186, measuredOn = S21_FE)
            ),
            attribution = "Created using Bonsai by Prism ML (Apache-2.0)."
        )

        /** Every model the app offers, most accurate first (answer 50A). */
        val ALL: List<LocalModelSpec> = listOf(GEMMA_4_E2B, BONSAI_2_4B, BONSAI_2_2B)
    }
}

/** Speed and memory of one model on one backend; a null speed was not measured. */
data class BackendMeasurement(
    val prefillTokensPerSecond: Double?,
    val decodeTokensPerSecond: Double?,
    val peakMemoryMb: Int,
    val measuredOn: String
) {
    /**
     * Seconds for one AI score: the app's typical prompt read at [prefillTokensPerSecond] and a typical answer written
     * at [decodeTokensPerSecond], thinking off, not counting the one-time load; null when a speed is unknown.
     */
    fun secondsPerStock(): Double? {
        val prefill = prefillTokensPerSecond?.takeIf { it > 0 } ?: return null
        val decode = decodeTokensPerSecond?.takeIf { it > 0 } ?: return null
        return TYPICAL_PROMPT_TOKENS / prefill + TYPICAL_ANSWER_TOKENS / decode
    }

    companion object {
        /** The lean AI prompt averaged 1,429–1,430 tokens over the lab's 1,500 stock-days (§16, §18). */
        const val TYPICAL_PROMPT_TOKENS = 1_430.0
        /** Bonsai 2 2B's answers averaged 203 tokens (lab §18); Gemma's are about the same length. */
        const val TYPICAL_ANSWER_TOKENS = 200.0
    }
}

/** A model's measurements on its GPU and CPU. */
data class ModelMeasurements(val gpu: BackendMeasurement? = null, val cpu: BackendMeasurement? = null)

/** The models the app offers ([LocalModelSpec.ALL] in the app; tests pass their own). */
data class LocalModelCatalog(val models: List<LocalModelSpec>) {
    init {
        require(models.isNotEmpty()) { "the catalog needs at least one model" }
        require(models.map { it.id }.toSet().size == models.size) { "model ids must be unique" }
    }

    fun byId(id: String?): LocalModelSpec? = models.firstOrNull { it.id == id }
}
