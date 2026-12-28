package com.example.stocksignal.ui.settings

import com.example.stocksignal.data.translation.AiModelAdvisor
import com.example.stocksignal.data.translation.BackendMeasurement
import com.example.stocksignal.data.translation.LlmBackend
import com.example.stocksignal.data.translation.LocalModelService
import com.example.stocksignal.data.translation.LocalModelService.SpeedTestState
import com.example.stocksignal.data.translation.LocalModelSpec
import com.example.stocksignal.ui.components.AiModelText

/** One model in Settings' AI model card (answers 50A, 57A). */
data class AiModelRowState(
    val id: String,
    val label: String,
    /** "2.6 GB download · about 1.8 GB of memory while running · about 14 s a stock · 93% correct on our tests" */
    val note: String,
    /** "Measured on a Galaxy S21 FE's GPU." or "Measured on this phone's GPU." */
    val source: String,
    val downloadSize: String,
    val thinkingWarning: String? = null,
    val attribution: String? = null,
    val onPhone: Boolean = false,
    val recommended: Boolean = false
)

/** Settings' AI model card: the models, the recommendation for this phone and the speed test. */
data class AiModelsState(
    val rows: List<AiModelRowState> = emptyList(),
    val recommendationTitle: String? = null,
    val recommendationReason: String? = null,
    /** The speed test's summary, "Testing speed on this phone…", or null with no model on the phone. */
    val speedTest: String? = null,
    val speedTestRunning: Boolean = false,
    val hasModel: Boolean = false
) {
    companion object {
        /**
         * Builds the card from the catalog, the model on the phone, the recommendation and the speed test. The model on
         * the phone shows this phone's speed-test figures for the backend it uses; every other model shows its reference
         * phone's figures for the backend this phone would use.
         */
        fun build(
            models: List<LocalModelSpec>,
            active: LocalModelSpec?,
            recommendation: AiModelAdvisor.Recommendation?,
            speedTest: LocalModelService.SpeedTestResult?,
            speedTestState: SpeedTestState
        ): AiModelsState {
            val phoneBackend = recommendation?.backend ?: LlmBackend.GPU
            val rows = models.map { spec ->
                val onPhone = active?.id == spec.id
                val tested = speedTest?.takeIf { onPhone && it.modelId == spec.id }
                val testedBackend = tested?.chosen
                val testedSpeed = when (testedBackend) {
                    LlmBackend.GPU -> tested.gpu
                    LlmBackend.CPU -> tested.cpu
                    null -> null
                }
                val backend = testedBackend ?: phoneBackend
                val measurement = testedSpeed?.let {
                    BackendMeasurement(it.prefillTokensPerSecond, it.decodeTokensPerSecond, it.peakMemoryMb ?: 0, THIS_PHONE)
                } ?: spec.referenceFor(backend)
                AiModelRowState(
                    id = spec.id,
                    label = spec.label,
                    note = AiModelText.modelNote(spec, measurement),
                    source = AiModelText.measurementSource(measurement, backend),
                    downloadSize = AiModelText.downloadSize(spec.expectedBytes),
                    thinkingWarning = AiModelText.thinkingWarning(spec),
                    attribution = spec.attribution,
                    onPhone = onPhone,
                    recommended = recommendation?.spec?.id == spec.id
                )
            }
            val speedLine = when {
                active == null -> null
                speedTestState is SpeedTestState.Running -> AiModelText.SPEED_TEST_RUNNING
                speedTest != null && speedTest.modelId == active.id -> AiModelText.speedTestSummary(speedTest)
                else -> AiModelText.SPEED_TEST_NOT_RUN
            }
            return AiModelsState(
                rows = rows,
                recommendationTitle = recommendation?.let { AiModelText.recommendationTitle(it) },
                recommendationReason = recommendation?.let { AiModelText.recommendationReason(it) },
                speedTest = speedLine,
                speedTestRunning = speedTestState is SpeedTestState.Running,
                hasModel = active != null
            )
        }

        private const val THIS_PHONE = "this phone"
    }
}
