package com.example.stocksignal.data.translation

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class LlmRuntimeModule {

    @Binds
    @Singleton
    abstract fun bindLocalLlmRuntimeFactory(
        factory: LiteRtLlmRuntimeFactory
    ): LocalLlmRuntimeFactory

    companion object {
        /** The model the app downloads and runs (tests pass their own small spec). */
        @Provides
        fun provideLocalModelSpec(): LocalModelSpec = LocalModelSpec.GEMMA_4_E2B
    }
}
