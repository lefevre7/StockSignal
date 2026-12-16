package com.example.stocksignal.data.translation

/**
 * The on-device model the app downloads, pinned by size and SHA-256 (owner's answer 45, 2026-12-16).
 * [maxTokens] is LiteRT-LM's `maxNumTokens`: the prompt and the answer together.
 */
data class LocalModelSpec(
    val label: String,
    val fileName: String,
    val url: String,
    val expectedBytes: Long,
    val expectedSha256: String,
    val maxTokens: Int,
    /** Files of models this one replaced; deleted once it is downloaded and checked. */
    val replacedFileNames: List<String> = emptyList()
) {
    companion object {
        /**
         * Gemma 4 E2B for LiteRT-LM (Apache-2.0), the same pinned file ListenAndLearn uses. It replaces Gemma 3 1B
         * (and the old 270M fallback). Hugging Face hosts it: Git LFS on GitHub Free/Pro rejects files over 2 GB.
         */
        val GEMMA_4_E2B = LocalModelSpec(
            label = "Gemma 4 E2B",
            fileName = "gemma-4-E2B-it.litertlm",
            url = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/" +
                "b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1/gemma-4-E2B-it.litertlm",
            expectedBytes = 2_588_147_712L,
            expectedSha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            maxTokens = 4096,
            replacedFileNames = listOf("gemma3-1b-it-int4.litertlm", "gemma3-270m-it-q8.litertlm")
        )
    }
}
