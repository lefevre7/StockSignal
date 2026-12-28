package com.example.stocksignal.data.translation

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.stocksignal.core.ExternalExecutionGate
import com.example.stocksignal.data.translation.LocalModelService.BackendStatus
import com.example.stocksignal.data.translation.LocalModelService.DownloadCheck
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class LocalModelServiceTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var modelDir: File
    private val payload = "pretend-model-bytes-0123456789".toByteArray()

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        context = RuntimeEnvironment.getApplication()
        modelDir = File(context.filesDir, "llm").apply { deleteRecursively() }
        context.getSharedPreferences("local_model_check", Context.MODE_PRIVATE).edit().clear().commit()
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        modelDir.deleteRecursively()
        unmockkStatic(Log::class)
    }

    private fun spec(bytes: ByteArray = payload, maxTokens: Int = 4096) = LocalModelSpec(
        label = "Test model",
        fileName = "test-model.litertlm",
        url = server.url("/model.litertlm").toString(),
        expectedBytes = bytes.size.toLong(),
        expectedSha256 = sha256(bytes),
        maxTokens = maxTokens,
        replacedFileNames = listOf("old-model.litertlm")
    )

    private fun service(
        spec: LocalModelSpec = spec(),
        factory: LocalLlmRuntimeFactory = FakeRuntimeFactory(),
        gpu: (() -> Boolean)? = { false },
        memory: (() -> Pair<Int, Int>)? = { 5_365 to 1_677 },
        rss: () -> Int? = { null },
        others: List<LocalModelSpec> = emptyList()
    ) = LocalModelService(context, factory, ExternalExecutionGate(), LocalModelCatalog(listOf(spec) + others), gpu, memory, rss)

    private fun writeModel(bytes: ByteArray = payload): File =
        File(modelDir.apply { mkdirs() }, "test-model.litertlm").apply { writeBytes(bytes) }

    @Test
    fun `gemma 4 e2b spec is pinned on hugging face`() {
        val spec = LocalModelSpec.GEMMA_4_E2B
        assertEquals("gemma-4-E2B-it.litertlm", spec.fileName)
        assertTrue(spec.url.startsWith("https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/b3ca0d2f"))
        assertEquals(2_588_147_712L, spec.expectedBytes)
        assertEquals(64, spec.expectedSha256.length)
        assertEquals(4096, spec.maxTokens)
        assertTrue(spec.replacedFileNames.contains("gemma3-1b-it-int4.litertlm"))
        assertEquals(true, spec.enableYnnpack)
        assertEquals(LocalModelCatalog(LocalModelSpec.ALL), LlmRuntimeModule.provideLocalModelCatalog())
    }

    @Test
    fun `the bonsai files are pinned to the commit that added them, with their attribution`() {
        val base = "https://media.githubusercontent.com/media/lefevre7/StockSignal/48103da11e48c9e7b0d7d5aa2326872bc00d3f70/ai_models/"
        assertEquals(base + "bonsai2-2b-int2-cpu-4k.litertlm", LocalModelSpec.BONSAI_2_2B.url)
        assertEquals(base + "bonsai2-4b-int2-cpu-4k.litertlm", LocalModelSpec.BONSAI_2_4B.url)
        assertEquals(519_426_592L, LocalModelSpec.BONSAI_2_2B.expectedBytes)
        assertEquals(1_151_270_624L, LocalModelSpec.BONSAI_2_4B.expectedBytes)
        assertEquals("261d7ef5488820d95c13c98da15dedc62980334fb6e9afe08fa33c817cf372f4", LocalModelSpec.BONSAI_2_2B.expectedSha256)
        assertEquals("a0fe748407853d0ca7b7f82e03c6d75c5a111279dbccdf0e51ac41524dd8b2fe", LocalModelSpec.BONSAI_2_4B.expectedSha256)
        listOf(LocalModelSpec.BONSAI_2_2B, LocalModelSpec.BONSAI_2_4B).forEach { spec ->
            assertEquals(true, spec.enableYnnpack)
            assertEquals(4096, spec.maxTokens)
            assertEquals("Created using Bonsai by Prism ML (Apache-2.0).", spec.attribution)
        }
        // Most accurate first; ids are stable preference values.
        assertEquals(listOf("gemma-4-e2b", "bonsai-2-4b", "bonsai-2-2b"), LocalModelSpec.ALL.map { it.id })
        assertEquals(listOf(93, 90, 83), LocalModelSpec.ALL.map { it.testsCorrectPercent })
        assertEquals(71, LocalModelSpec.BONSAI_2_2B.thinkingTestsCorrectPercent)
    }

    @Test
    fun `the catalog needs models with different ids`() {
        assertEquals(LocalModelSpec.BONSAI_2_4B, LocalModelCatalog(LocalModelSpec.ALL).byId("bonsai-2-4b"))
        assertNull(LocalModelCatalog(LocalModelSpec.ALL).byId(null))
        assertTrue(runCatching { LocalModelCatalog(emptyList()) }.isFailure)
        assertTrue(runCatching { LocalModelCatalog(listOf(LocalModelSpec.GEMMA_4_E2B, LocalModelSpec.GEMMA_4_E2B)) }.isFailure)
    }

    @Test
    fun `path label and sizes come from the spec`() {
        val service = service()
        assertTrue(service.getLocalModelFilePath().endsWith("llm/test-model.litertlm"))
        assertEquals("Test model", service.getLocalModelLabel())
        assertEquals(payload.size.toLong(), service.getLocalModelExpectedBytes())
        assertEquals(payload.size.toLong() * 12 / 10, service.getLocalModelRequiredBytes())
        assertEquals("", service.getLocalModelSha256())
        assertFalse(service.isLocalModelIncompatible())
        assertNull(service.getLocalModelIncompatibilityMessage())
    }

    @Test
    fun `missing or wrong size model is not available`() = runTest {
        val service = service()
        assertFalse(service.isLocalModelAvailable())
        writeModel("short".toByteArray())
        assertFalse(service.isLocalModelAvailable())
        assertFalse(service.isLocalModelUsable())
    }

    @Test
    fun `checked model is remembered and not hashed again`() = runTest {
        val file = writeModel()
        val service = service()
        assertTrue(service.isLocalModelAvailable())
        assertEquals(sha256(payload), service.getLocalModelSha256())
        // Same size and time, different bytes: the remembered check answers without hashing.
        val modified = file.lastModified()
        file.writeBytes(payload.reversedArray())
        file.setLastModified(modified)
        assertTrue(service(spec()).isLocalModelAvailable())
    }

    @Test
    fun `wrong hash is remembered as invalid`() = runTest {
        writeModel(payload.reversedArray())
        val service = service()
        assertFalse(service.isLocalModelAvailable())
        assertFalse(service.isLocalModelAvailable())
        assertEquals("", service.getLocalModelSha256())
    }

    @Test
    fun `a file whose hash is known to be wrong is not read again`() = runTest {
        val file = writeModel(payload.reversedArray())
        assertFalse(service().isLocalModelAvailable())
        // Same size and time: the remembered (wrong) hash answers, even though the bytes are now right.
        val modified = file.lastModified()
        file.writeBytes(payload)
        file.setLastModified(modified)
        assertFalse(service().isLocalModelAvailable())
        // A new time means a new file: it is hashed again and passes.
        file.setLastModified(modified + 2_000)
        assertTrue(service().isLocalModelAvailable())
    }

    @Test
    fun `stopping a download keeps the partial file and the next download resumes it`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(payload)).throttleBody(4, 150, TimeUnit.MILLISECONDS))
        val part = File(modelDir, "test-model.litertlm.part")
        val service = service()

        val download = launch { service.downloadLocalModel { } }
        testScheduler.runCurrent() // starts the download on its IO thread
        val deadline = System.currentTimeMillis() + 10_000
        while (part.length() == 0L && System.currentTimeMillis() < deadline) Thread.sleep(10)
        download.cancelAndJoin()

        val kept = part.length()
        assertTrue("partial file kept ($kept bytes)", kept in 1 until payload.size.toLong())
        assertFalse(File(modelDir, "test-model.litertlm").exists())
        Thread.sleep(400)
        assertEquals("nothing more is written after stopping", kept, part.length())

        server.enqueue(
            MockResponse().setResponseCode(206).setBody(Buffer().write(payload.copyOfRange(kept.toInt(), payload.size)))
        )
        assertTrue(service.downloadLocalModel { })
        server.takeRequest()
        assertEquals("bytes=$kept-", server.takeRequest().getHeader("Range"))
        assertTrue(File(modelDir, "test-model.litertlm").readBytes().contentEquals(payload))
    }

    @Test
    fun `delete waits for the answer being generated before closing the model`() = runTest {
        writeModel()
        val release = CompletableDeferred<Unit>()
        val factory = FakeRuntimeFactory(release = release)
        val service = service(factory = factory)

        val answer = async { service.generateLocalResponse("hi", 0f, 1) }
        factory.generating.await()
        val deleting = async { service.deleteLocalModel() }
        testScheduler.runCurrent() // the delete runs up to the point where it waits for the answer
        val runtime = factory.runtimes.single()
        assertFalse("not closed under a running answer", runtime.closed)
        assertFalse(deleting.isCompleted)

        release.complete(Unit)
        assertEquals("ok", answer.await())
        assertTrue(deleting.await())
        assertTrue(runtime.closed)
        assertFalse(File(modelDir, "test-model.litertlm").exists())
    }

    @Test
    fun `download checks the file then replaces old models and caches`() = runTest {
        File(modelDir.apply { mkdirs() }, "old-model.litertlm").writeText("old")
        File(modelDir, "old-model.litertlm.part").writeText("old part")
        File(modelDir, "cache").apply { mkdirs() }.resolve("stale.bin").writeText("x")
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val progress = mutableListOf<Int>()
        val service = service()

        assertTrue(service.downloadLocalModel { progress += it })

        assertEquals(100, progress.last())
        assertTrue(File(modelDir, "test-model.litertlm").readBytes().contentEquals(payload))
        assertFalse(File(modelDir, "old-model.litertlm").exists())
        assertFalse(File(modelDir, "old-model.litertlm.part").exists())
        assertFalse(File(modelDir, "cache").exists())
        assertEquals(sha256(payload), service.getLocalModelSha256())
        assertTrue(service.isLocalModelUsable())
    }

    @Test
    fun `download resumes a partial file with a range request`() = runTest {
        val half = payload.size / 2
        File(modelDir.apply { mkdirs() }, "test-model.litertlm.part").writeBytes(payload.copyOfRange(0, half))
        server.enqueue(
            MockResponse().setResponseCode(206).setBody(Buffer().write(payload.copyOfRange(half, payload.size)))
        )

        assertTrue(service().downloadLocalModel { })

        assertEquals("bytes=$half-", server.takeRequest().getHeader("Range"))
        assertTrue(File(modelDir, "test-model.litertlm").readBytes().contentEquals(payload))
    }

    @Test
    fun `download starts over when the server ignores the range`() = runTest {
        File(modelDir.apply { mkdirs() }, "test-model.litertlm.part").writeBytes(payload.copyOfRange(0, 5))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))

        assertTrue(service().downloadLocalModel { })
        assertTrue(File(modelDir, "test-model.litertlm").readBytes().contentEquals(payload))
    }

    @Test
    fun `download restarts an oversized part file`() = runTest {
        File(modelDir.apply { mkdirs() }, "test-model.litertlm.part").writeBytes(payload + payload)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        assertTrue(service().downloadLocalModel { })
        assertEquals(null, server.takeRequest().getHeader("Range"))
    }

    @Test
    fun `download fails on http error short file or wrong hash`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertFalse(service().downloadLocalModel { })

        server.enqueue(MockResponse().setBody(Buffer().write(payload.copyOfRange(0, 4))))
        assertFalse(service().downloadLocalModel { })
        assertTrue(File(modelDir, "test-model.litertlm.part").exists()) // kept to resume

        File(modelDir, "test-model.litertlm.part").delete()
        server.enqueue(MockResponse().setBody(Buffer().write(payload.reversedArray())))
        assertFalse(service().downloadLocalModel { })
        assertFalse(File(modelDir, "test-model.litertlm.part").exists())
        assertFalse(File(modelDir, "test-model.litertlm").exists())
    }

    @Test
    fun `download fails when the connection breaks`() = runTest {
        val unreachable = spec().copy(url = "http://127.0.0.1:1/model.litertlm")
        assertFalse(service(spec = unreachable).downloadLocalModel { })
    }

    @Test
    fun `download is skipped when the model is already there`() = runTest {
        writeModel()
        val progress = mutableListOf<Int>()
        assertTrue(service().downloadLocalModel { progress += it })
        assertEquals(listOf(100), progress)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `delete removes the model marks caches and the remembered check`() = runTest {
        writeModel()
        File(modelDir, "test-model.litertlm.gpu-crashed").writeText("")
        File(modelDir, "old-model.litertlm").writeText("old")
        val service = service()
        assertTrue(service.isLocalModelAvailable())

        assertTrue(service.deleteLocalModel())

        assertFalse(File(modelDir, "test-model.litertlm").exists())
        assertFalse(File(modelDir, "test-model.litertlm.gpu-crashed").exists())
        assertFalse(File(modelDir, "old-model.litertlm").exists())
        assertEquals("", service.getLocalModelSha256())
        assertTrue(service.deleteLocalModel()) // nothing left: still fine
    }

    @Test
    fun `prompt budget leaves room for the answer`() {
        val service = service()
        assertEquals(((4096 - 512 - 64) * 1.8).toInt(), service.maxInputChars(512))
        assertEquals(((4096 - 1536 - 64) * 1.8).toInt(), service.maxInputChars(1536))
        assertEquals((256 * 1.8).toInt(), service(spec(maxTokens = 600)).maxInputChars(512))
    }

    @Test
    fun `generate needs a checked model`() = runTest {
        assertNull(service().generateLocalResponse("hello", temperature = 0f, topK = 1))
    }

    @Test
    fun `generate passes thinking and the answer budget and cuts long prompts`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory()
        val service = service(factory = factory)
        val long = "x".repeat(10_000)

        val answer = service.generateLocalResponse(
            long, temperature = 0.1f, topK = 99, topP = 2f, enableThinking = true, maxOutputTokens = 1536
        )

        assertEquals("ok", answer)
        val runtime = factory.runtimes.single()
        assertEquals(LlmBackend.CPU, factory.configs.single().backend)
        assertEquals(4096, factory.configs.single().maxTokens)
        assertTrue(factory.configs.single().cacheDir!!.endsWith("llm/cache"))
        val sampling = runtime.samplings.single()
        assertTrue(sampling.enableThinking)
        assertEquals(1536, sampling.maxOutputTokens)
        assertEquals(40, sampling.topK)
        assertEquals(1.0, sampling.topP, 0.0)
        assertEquals(service.maxInputChars(1536), runtime.prompts.single().length)
        assertTrue(runtime.prompts.single().endsWith("... [truncated]"))
        // The runtime is reused for the next answer.
        service.generateLocalResponse("short", temperature = 0f, topK = 1)
        assertEquals(1, factory.runtimes.size)
        assertEquals(512, runtime.samplings.last().maxOutputTokens)
    }

    @Test
    fun `empty answer is returned as empty text`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory(answer = "   ")
        assertEquals("", service(factory = factory).generateLocalResponse("hi", 0f, 1))
    }

    @Test
    fun `gpu failure falls back to the cpu and remembers it`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory(failOn = setOf(LlmBackend.GPU))
        val service = service(factory = factory, gpu = { true })

        assertEquals("ok", service.generateLocalResponse("hi", 0f, 1))

        assertEquals(listOf(LlmBackend.GPU, LlmBackend.CPU), factory.configs.map { it.backend })
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = true), service.getBackendStatus())
        assertFalse(File(modelDir, "test-model.litertlm.gpu-starting").exists())
    }

    @Test
    fun `backend is expected until a start uses it, remembered, and forgotten on delete`() = runTest {
        writeModel()
        val service = service(gpu = { true })
        assertEquals(BackendStatus(LlmBackend.GPU, confirmed = false), service.getBackendStatus())

        service.generateLocalResponse("hi", 0f, 1)
        assertEquals(BackendStatus(LlmBackend.GPU, confirmed = true), service.getBackendStatus())
        // Remembered for the next app start.
        assertEquals(BackendStatus(LlmBackend.GPU, confirmed = true), service(gpu = { true }).getBackendStatus())

        assertTrue(service.deleteLocalModel())
        assertEquals(BackendStatus(LlmBackend.GPU, confirmed = false), service.getBackendStatus())
    }

    @Test
    fun `expected backend follows the gpu checks and marks`() {
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = false), service(gpu = { false }).getBackendStatus())
        // A start mark left by an earlier process means that GPU start crashed.
        File(modelDir.apply { mkdirs() }, "test-model.litertlm.gpu-starting").writeText("")
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = false), service(gpu = { true }).getBackendStatus())
        File(modelDir, "test-model.litertlm.gpu-starting").delete()
        File(modelDir, "test-model.litertlm.gpu-crashed").writeText("")
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = false), service(gpu = { true }).getBackendStatus())
        // An unknown remembered name counts as nothing remembered.
        context.getSharedPreferences("local_model_check", Context.MODE_PRIVATE).edit().putString("backend", "NPU").commit()
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = false), service(gpu = { true }).getBackendStatus())
    }

    @Test
    fun `a gpu start in progress is not mistaken for a crash`() = runTest {
        writeModel()
        var seenDuringStart: BackendStatus? = null
        lateinit var service: LocalModelService
        val factory = FakeRuntimeFactory(onCreate = { seenDuringStart = service.getBackendStatus() })
        service = service(factory = factory, gpu = { true })

        service.generateLocalResponse("hi", 0f, 1)

        assertEquals(BackendStatus(LlmBackend.GPU, confirmed = false), seenDuringStart)
    }

    @Test
    fun `gpu start that never returned is not tried again`() = runTest {
        writeModel()
        File(modelDir, "test-model.litertlm.gpu-starting").writeText("")
        val factory = FakeRuntimeFactory()
        val service = service(factory = factory, gpu = { true })

        service.generateLocalResponse("hi", 0f, 1)

        assertEquals(listOf(LlmBackend.CPU), factory.configs.map { it.backend })
        assertTrue(File(modelDir, "test-model.litertlm.gpu-crashed").exists())
    }

    @Test
    fun `gpu is used when offered and starts`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory()
        service(factory = factory, gpu = { true }).generateLocalResponse("hi", 0f, 1)
        assertEquals(listOf(LlmBackend.GPU), factory.configs.map { it.backend })
    }

    @Test
    fun `app checks for an emulator and opencl when no override is given`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory()
        service(factory = factory, gpu = null).generateLocalResponse("hi", 0f, 1)
        // Robolectric has no OpenCL library, so the CPU is chosen.
        assertEquals(LlmBackend.CPU, factory.configs.single().backend)
    }

    @Test
    fun `cpu start failure marks the model incompatible`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory(failOn = setOf(LlmBackend.CPU))
        val service = service(factory = factory)

        assertNull(service.generateLocalResponse("hi", 0f, 1))

        assertTrue(service.isLocalModelIncompatible())
        assertFalse(service.isLocalModelUsable())
        assertEquals("The Test model AI model is not usable on this device.", service.getLocalModelIncompatibilityMessage())
        assertNull(service.generateLocalResponse("again", 0f, 1))
        assertTrue(service.deleteLocalModel())
        assertFalse(service.isLocalModelIncompatible())
    }

    @Test
    fun `generation error from the model marks it incompatible`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory(generateError = IllegalStateException("LiteRT model signature error"))
        val service = service(factory = factory)
        assertNull(service.generateLocalResponse("hi", 0f, 1))
        assertTrue(service.isLocalModelIncompatible())
        assertTrue(factory.runtimes.single().closed)
    }

    @Test
    fun `other generation errors just return nothing`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory(generateError = IllegalStateException("out of time"))
        val service = service(factory = factory)
        assertNull(service.generateLocalResponse("hi", 0f, 1))
        assertFalse(service.isLocalModelIncompatible())
    }

    @Test
    fun `storage and wifi checks never throw`() {
        val service = service()
        assertFalse(service.hasEnoughStorage(Long.MAX_VALUE))
        service.isOnWifi() // Robolectric's network varies; it must simply not throw
    }

    @Test
    fun `required space leaves out what a partial download already has`() {
        val part = File(modelDir.apply { mkdirs() }, "test-model.litertlm.part")
        part.writeBytes(payload.copyOf(10))
        assertEquals(30L - 10 + 6, service().getLocalModelRequiredBytes())
        part.writeBytes(ByteArray(40))
        assertEquals(6L, service().getLocalModelRequiredBytes())
    }

    @Test
    fun `free space comes first, then wi-fi`() {
        assertEquals(DownloadCheck.READY, LocalModelService.downloadCheck(alreadyDownloaded = true, enoughSpace = false, onWifi = false))
        assertEquals(DownloadCheck.NOT_ENOUGH_SPACE, LocalModelService.downloadCheck(alreadyDownloaded = false, enoughSpace = false, onWifi = false))
        assertEquals(DownloadCheck.NOT_ON_WIFI, LocalModelService.downloadCheck(alreadyDownloaded = false, enoughSpace = true, onWifi = false))
        assertEquals(DownloadCheck.READY, LocalModelService.downloadCheck(alreadyDownloaded = false, enoughSpace = true, onWifi = true))
    }

    @Test
    fun `check before download uses the real checks and passes a downloaded model`() = runTest {
        val service = service()
        val expected = LocalModelService.downloadCheck(
            alreadyDownloaded = false,
            enoughSpace = service.hasEnoughStorage(service.getLocalModelRequiredBytes()),
            onWifi = service.isOnWifi()
        )
        assertEquals(expected, service.checkBeforeDownload())

        writeModel()
        assertEquals(DownloadCheck.READY, service.checkBeforeDownload())
    }

    private val otherPayload = "another-pretend-model-0123456789-xyz".toByteArray()

    private fun otherSpec() = LocalModelSpec(
        label = "Other model",
        fileName = "other-model.litertlm",
        url = server.url("/other.litertlm").toString(),
        expectedBytes = otherPayload.size.toLong(),
        expectedSha256 = sha256(otherPayload),
        maxTokens = 2048,
        id = "other",
        enableYnnpack = true
    )

    @Test
    fun `downloading another model checks it, then deletes the model on the phone`() = runTest {
        writeModel()
        val other = otherSpec()
        val service = service(others = listOf(other))
        assertTrue(service.isLocalModelAvailable())
        assertEquals("test-model.litertlm", service.getActiveModel()?.fileName)
        File(modelDir, "cache").apply { mkdirs() }.resolve("stale.bin").writeText("x")
        server.enqueue(MockResponse().setBody(Buffer().write(otherPayload)))

        assertTrue(service.downloadLocalModel(other) { })

        assertEquals(other, service.getActiveModel())
        assertFalse(File(modelDir, "test-model.litertlm").exists())
        assertFalse(File(modelDir, "cache").exists())
        assertTrue(service.isLocalModelAvailable())
        assertEquals(sha256(otherPayload), service.getLocalModelSha256())
        assertEquals("Other model", service.getLocalModelLabel())
        assertEquals(((2048 - 512 - 64) * 1.8).toInt(), service.maxInputChars(512))
        assertEquals(listOf(LocalModelSpec("Test model", "test-model.litertlm", spec().url, payload.size.toLong(), sha256(payload), 4096, listOf("old-model.litertlm")), other), service.getModels())
        // Asking again for the model on the phone downloads nothing.
        assertTrue(service.downloadLocalModel(other) { })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a failed download of another model keeps the model on the phone`() = runTest {
        writeModel()
        val other = otherSpec()
        val service = service(others = listOf(other))
        server.enqueue(MockResponse().setBody(Buffer().write(otherPayload.reversedArray())))

        assertFalse(service.downloadLocalModel(other) { })

        assertTrue(File(modelDir, "test-model.litertlm").exists())
        assertEquals("test-model.litertlm", service.getActiveModel()?.fileName)
        assertTrue(service.isLocalModelAvailable())
    }

    @Test
    fun `a file of another model already there is checked and switched to without a download`() = runTest {
        writeModel()
        val other = otherSpec()
        File(modelDir, other.fileName).writeBytes(otherPayload)
        val service = service(others = listOf(other))

        assertTrue(service.downloadLocalModel(other) { })

        assertEquals(0, server.requestCount)
        assertEquals(other, service.getActiveModel())
        assertFalse(File(modelDir, "test-model.litertlm").exists())
    }

    @Test
    fun `a partial download of another model goes when a new download starts`() = runTest {
        val other = otherSpec()
        File(modelDir.apply { mkdirs() }, "other-model.litertlm.part").writeBytes(otherPayload.copyOf(5))
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        assertTrue(service(others = listOf(other)).downloadLocalModel { })

        assertFalse(File(modelDir, "other-model.litertlm.part").exists())
    }

    @Test
    fun `space and the download check are for the model asked for`() = runTest {
        writeModel()
        val other = otherSpec()
        val service = service(others = listOf(other))
        assertEquals(otherPayload.size.toLong() * 12 / 10, service.getLocalModelRequiredBytes(other))
        val expected = LocalModelService.downloadCheck(
            alreadyDownloaded = false,
            enoughSpace = service.hasEnoughStorage(service.getLocalModelRequiredBytes(other)),
            onWifi = service.isOnWifi()
        )
        assertEquals(expected, service.checkBeforeDownload(other))
        assertEquals(DownloadCheck.READY, service.checkBeforeDownload())
    }

    @Test
    fun `a check saved before models had ids still counts for its model`() = runTest {
        val file = writeModel()
        val modified = file.lastModified()
        val prefs = context.getSharedPreferences("local_model_check", Context.MODE_PRIVATE)
        // What the app saved before 2026-12-28: no model id.
        prefs.edit().putLong("size", file.length()).putLong("last_modified", modified)
            .putString("sha256", sha256(payload)).putBoolean("valid", true).commit()
        // Different bytes, same size and time: only the remembered check can say yes.
        file.writeBytes(payload.reversedArray())
        file.setLastModified(modified)
        assertTrue(service(others = listOf(otherSpec())).isLocalModelAvailable())

        // A check without an id holding another model's hash doesn't count: the file is read again, and it is wrong.
        prefs.edit().putString("sha256", "0".repeat(64)).commit()
        assertFalse(service().isLocalModelAvailable())
    }

    @Test
    fun `delete removes every model and the speed test`() = runTest {
        writeModel()
        val other = otherSpec()
        File(modelDir, other.fileName).writeBytes(otherPayload)
        File(modelDir, "other-model.litertlm.gpu-crashed").writeText("")
        val service = service(others = listOf(other), gpu = { true })
        assertTrue(service.runSpeedTest() != null)

        assertTrue(service.deleteLocalModel())

        assertFalse(File(modelDir, "test-model.litertlm").exists())
        assertFalse(File(modelDir, other.fileName).exists())
        assertFalse(File(modelDir, "other-model.litertlm.gpu-crashed").exists())
        assertNull(service.getActiveModel())
        assertNull(service.getSpeedTestResult())
    }

    @Test
    fun `speed test times the gpu and the cpu, uses the faster one and remembers it`() = runTest {
        writeModel()
        // GPU: 1,430 / 200 + 200 / 10 = 27.2 s a stock; CPU: 1,430 / 400 + 200 / 30 = 10.2 s.
        val factory = FakeRuntimeFactory(
            speeds = mapOf(
                LlmBackend.GPU to LlmBenchmark(10.0, 200.0, 10.0),
                LlmBackend.CPU to LlmBenchmark(2.0, 400.0, 30.0)
            )
        )
        var rss = 900
        val service = service(factory = factory, gpu = { true }, rss = { rss.also { rss += 100 } })

        val result = service.runSpeedTest()!!

        assertEquals(listOf(LlmBackend.GPU, LlmBackend.CPU), factory.benchmarks.map { it.backend })
        assertTrue(factory.benchmarks.all { it.maxTokens == 4096 && it.cacheDir!!.endsWith("llm/cache") })
        assertEquals(LlmBackend.CPU, result.chosen)
        assertEquals(200.0, result.gpu!!.prefillTokensPerSecond, 0.0)
        assertTrue(result.gpu!!.peakMemoryMb!! >= 900)
        assertTrue(result.cpu!!.peakMemoryMb!! > result.gpu!!.peakMemoryMb!!)
        assertEquals(result, service.getSpeedTestResult())
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = false, cpuFasterThanGpu = true), service.getBackendStatus())
        assertFalse(File(modelDir, "test-model.litertlm.gpu-starting").exists())

        service.generateLocalResponse("hi", 0f, 1)
        assertEquals(LlmBackend.CPU, factory.configs.last().backend)
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = true, cpuFasterThanGpu = true), service.getBackendStatus())
    }

    @Test
    fun `speed test keeps the gpu when it is faster`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory()
        val service = service(factory = factory, gpu = { true })

        assertEquals(LlmBackend.GPU, service.runSpeedTest()!!.chosen)
        assertNull(service.getSpeedTestResult()!!.gpu!!.peakMemoryMb) // memory not readable in this test

        service.generateLocalResponse("hi", 0f, 1)
        assertEquals(LlmBackend.GPU, factory.configs.last().backend)
    }

    @Test
    fun `speed test skips the cpu when the model would not fit in free memory`() = runTest {
        writeModel()
        val big = spec().copy(reference = ModelMeasurements(cpu = BackendMeasurement(null, null, 3_000, "a phone")))
        val factory = FakeRuntimeFactory()
        // 1,000 MB free plus 15% of 5,365 MB = 1,804 MB, less than the 3,000 MB the CPU run needs.
        val service = service(spec = big, factory = factory, gpu = { true }, memory = { 5_365 to 1_000 })

        val result = service.runSpeedTest()!!

        assertEquals(listOf(LlmBackend.GPU), factory.benchmarks.map { it.backend })
        assertNull(result.cpu)
        assertEquals("it needs about 2.9 GB, more than is free right now", result.cpuNote)
        assertEquals(LlmBackend.GPU, result.chosen)
    }

    @Test
    fun `speed test falls back to the cpu when the gpu fails`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory(failOn = setOf(LlmBackend.GPU))

        val result = service(factory = factory, gpu = { true }).runSpeedTest()!!

        assertNull(result.gpu)
        assertEquals("it didn't start", result.gpuNote)
        assertEquals(LlmBackend.CPU, result.chosen)
        assertFalse(File(modelDir, "test-model.litertlm.gpu-starting").exists())
    }

    @Test
    fun `speed test where nothing starts marks the model unusable`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory(failOn = setOf(LlmBackend.GPU, LlmBackend.CPU))
        val service = service(factory = factory, gpu = { true })

        val result = service.runSpeedTest()!!

        assertNull(result.chosen)
        assertEquals("it didn't start", result.cpuNote)
        assertTrue(service.isLocalModelIncompatible())
    }

    @Test
    fun `speed test needs a checked model, and a blocked gpu says why`() = runTest {
        assertNull(service().runSpeedTest())
        writeModel("short".toByteArray())
        assertNull(service().runSpeedTest())
        writeModel()

        val result = service(gpu = { false }).runSpeedTest()!!

        assertEquals("GPU not offered", result.gpuNote)
        assertEquals(LlmBackend.CPU, result.chosen)
        assertEquals(BackendStatus(LlmBackend.CPU, confirmed = false), service(gpu = { false }).getBackendStatus())
    }

    @Test
    fun `startSpeedTest runs in the background and reports the result`() = runTest {
        writeModel()
        val service = service(gpu = { true })
        assertEquals(LocalModelService.SpeedTestState.Idle, service.speedTestState.value)

        service.startSpeedTest()
        service.startSpeedTest() // a second call while running changes nothing
        val deadline = System.currentTimeMillis() + 5_000
        while (service.speedTestState.value !is LocalModelService.SpeedTestState.Done && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val done = service.speedTestState.value as LocalModelService.SpeedTestState.Done
        assertEquals(LlmBackend.GPU, done.result.chosen)
        assertTrue(service.deleteLocalModel())
        assertEquals(LocalModelService.SpeedTestState.Idle, service.speedTestState.value)
    }

    @Test
    fun `startSpeedTest without a model ends idle`() {
        val service = service()
        service.startSpeedTest()
        val deadline = System.currentTimeMillis() + 5_000
        while (service.speedTestState.value is LocalModelService.SpeedTestState.Running && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(LocalModelService.SpeedTestState.Idle, service.speedTestState.value)
    }

    @Test
    fun `releasing the runtime frees the model until the next answer`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory()
        val service = service(factory = factory)
        service.generateLocalResponse("hi", 0f, 1)

        service.releaseRuntime()

        assertTrue(factory.runtimes.single().closed)
        assertEquals("ok", service.generateLocalResponse("again", 0f, 1))
        assertEquals(2, factory.runtimes.size)
    }

    @Test
    fun `the runtime gets the model's YNNPACK setting`() = runTest {
        writeModel()
        val factory = FakeRuntimeFactory()
        service(spec = spec().copy(enableYnnpack = true), factory = factory).generateLocalResponse("hi", 0f, 1)
        assertEquals(true, factory.configs.single().enableYnnpack)
    }

    @Test
    fun `device state and the recommendation come from the phone's memory and gpu`() {
        assertEquals(DeviceState(5_365, 1_677, null), service(gpu = { true }).readDeviceState())
        assertEquals(LocalModelSpec.GEMMA_4_E2B, service(gpu = { true }).recommendModel().spec)
        assertEquals("GPU not offered", service(gpu = { false }).readDeviceState().gpuBlockedReason)
        // Without the test's numbers it asks Android (Robolectric answers) and doesn't throw.
        service(memory = null).readDeviceState()
    }

    @Test
    fun `speeds are saved and read back`() {
        val speed = LocalModelService.BackendSpeed(224.8, 10.29, 1_140)
        assertEquals(speed, LocalModelService.BackendSpeed.decode(speed.encode()))
        // As measured on the emulator: every digit comes back, even on a phone set to a comma language.
        val measured = LocalModelService.BackendSpeed(131.48683636564243, 32.77023430708313, 1_678)
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals(measured, LocalModelService.BackendSpeed.decode(measured.encode()))
        } finally {
            java.util.Locale.setDefault(saved)
        }
        assertEquals(LocalModelService.BackendSpeed(22.8, 6.7, null), LocalModelService.BackendSpeed.decode("22.800,6.700,-1"))
        assertNull(LocalModelService.BackendSpeed.decode("garbage"))
        assertNull(LocalModelService.BackendSpeed.decode("x,1,3"))
        assertNull(LocalModelService.BackendSpeed.decode("1,x,3"))
        assertNull(LocalModelService.BackendSpeed.decode("1,2,x"))
        assertEquals(Double.MAX_VALUE, LocalModelService.BackendSpeed(0.0, 0.0, null).secondsPerStock(), 0.0)
        assertEquals("1.8", LocalModelService.gigabytes(1_860))
    }

    @Test
    fun `resident memory is read where proc exists`() {
        val mb = readResidentMemoryMb()
        // Robolectric on a Mac has no /proc; on Linux it does. Either way it doesn't throw.
        assertTrue(mb == null || mb > 0)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class FakeRuntimeFactory(
        private val answer: String = "ok",
        /** What the speed test measures on each backend. */
        private val speeds: Map<LlmBackend, LlmBenchmark> = mapOf(
            LlmBackend.GPU to LlmBenchmark(10.0, 200.0, 10.0),
            LlmBackend.CPU to LlmBenchmark(2.0, 20.0, 6.0)
        ),
        private val failOn: Set<LlmBackend> = emptySet(),
        private val generateError: Exception? = null,
        private val onCreate: () -> Unit = {},
        /** When set, each answer waits for it (to test what happens while an answer is being generated). */
        private val release: CompletableDeferred<Unit>? = null
    ) : LocalLlmRuntimeFactory {
        val configs = mutableListOf<LocalLlmRuntimeConfig>()
        val runtimes = mutableListOf<FakeRuntime>()
        /** Completed once an answer has started. */
        val generating = CompletableDeferred<Unit>()

        override fun create(config: LocalLlmRuntimeConfig): LocalLlmRuntime {
            configs += config
            onCreate()
            if (config.backend in failOn) throw IllegalStateException("LiteRT init failed on ${config.backend}")
            return FakeRuntime(answer, generateError, release, generating).also { runtimes += it }
        }

        val benchmarks = mutableListOf<LocalLlmRuntimeConfig>()

        override fun benchmark(config: LocalLlmRuntimeConfig, prefillTokens: Int, decodeTokens: Int): LlmBenchmark {
            benchmarks += config
            onCreate()
            if (config.backend in failOn) throw IllegalStateException("LiteRT init failed on ${config.backend}")
            return speeds.getValue(config.backend)
        }
    }

    private class FakeRuntime(
        private val answer: String,
        private val generateError: Exception?,
        private val release: CompletableDeferred<Unit>? = null,
        private val generating: CompletableDeferred<Unit>? = null
    ) : LocalLlmRuntime {
        val prompts = mutableListOf<String>()
        val samplings = mutableListOf<LlmSamplingConfig>()
        @Volatile var closed = false

        override suspend fun generate(prompt: String, sampling: LlmSamplingConfig): String {
            prompts += prompt
            samplings += sampling
            generating?.complete(Unit)
            release?.await()
            check(!closed) { "generate on a closed runtime" }
            generateError?.let { throw it }
            return answer
        }

        override fun close() {
            closed = true
        }
    }
}
