package app.lxmusic.core.download

import app.lxmusic.core.metadata.TagExpectation
import app.lxmusic.core.metadata.TagVerification
import app.lxmusic.core.metadata.TagWriteResult
import app.lxmusic.core.metadata.TrackMetadata
import app.lxmusic.core.metadata.TagWriter
import app.lxmusic.core.model.DownloadState
import app.lxmusic.core.model.FallbackEntry
import app.lxmusic.core.model.MusicInfo
import app.lxmusic.core.model.Quality
import app.lxmusic.core.net.AudioUrlValidator
import app.lxmusic.core.net.UrlCheck
import app.lxmusic.core.source.Candidate
import app.lxmusic.core.source.FallbackMode
import app.lxmusic.core.source.SourceResolver
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SegmentStateDto(
    val i: Int,
    val s: Long,
    val e: Long,
    val d: Long,
    val c: Boolean,
)

@Serializable
data class TaskRecord(
    val id: String,
    val state: DownloadState,
    val url: String? = null,
    val urlFetchedAt: Long = 0,
    val sourceId: String? = null,
    val targetQuality: Quality,
    val actualQuality: Quality? = null,
    val filePath: String? = null,
    val contentUri: String? = null,
    val totalBytes: Long = 0,
    val downloadedBytes: Long = 0,
    val segmentStateJson: String? = null,
    val attemptCount: Int = 0,
    val refreshCount: Int = 0,
    val musicInfoJson: String = "",
    val fallbackLogJson: String? = null,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

interface TaskStore {
    suspend fun upsert(record: TaskRecord)
    suspend fun loadAll(): List<TaskRecord>
    suspend fun load(id: String): TaskRecord?
}

class InMemoryTaskStore : TaskStore {
    private val map = mutableMapOf<String, TaskRecord>()
    private val mutex = Mutex()
    override suspend fun upsert(record: TaskRecord) = mutex.withLock { map[record.id] = record }
    override suspend fun loadAll(): List<TaskRecord> = mutex.withLock { map.values.toList() }
    override suspend fun load(id: String): TaskRecord? = mutex.withLock { map[id] }
}

/** 平台随机写通道：桌面 FileChannel，Android MediaStore FD（陷阱 5：commit 必须在标签写完后再做）。 */
interface RandomAccessSink {
    suspend fun writeAt(offset: Long, buffer: ByteArray, offsetInBuffer: Int, length: Int)
    suspend fun flush()
    suspend fun commit(finalSize: Long)
    suspend fun abort()
}

data class SinkHandle(
    val sink: RandomAccessSink,
    val filePath: String,
    val contentUri: String? = null,
)

interface SinkFactory {
    suspend fun create(job: DownloadJob): SinkHandle
}

interface AudioVerifier {
    /** 第一层：容器与音频流是否可解析、时长 > 0。 */
    suspend fun verifyAudio(handle: SinkHandle): Boolean

    /** 第二层：独立读取器回读标签（禁止用写入库回读，A4）。 */
    suspend fun verifyTags(handle: SinkHandle, expectation: TagExpectation): TagVerification
}

data class DownloadJob(
    val taskId: String,
    val musicInfo: MusicInfo,
    val songSource: String?,
    val targetQuality: Quality,
    val metadata: TrackMetadata,
    val mode: FallbackMode = FallbackMode.QUALITY_FIRST,
    /** 断点续传：上次留下的文件路径（C3）。 */
    val resumePath: String? = null,
)

data class FetchedUrl(val url: String, val quality: Quality)

/** 从音源脚本取 URL 的抽象，便于测试替身。 */
interface SourceUrlProvider {
    suspend fun fetch(candidate: Candidate, musicInfo: MusicInfo): FetchedUrl
}

data class CandidateFailure(val candidate: Candidate, val reason: String, val refreshable: Boolean = false)

class DownloadFailedException(
    val failures: List<CandidateFailure>,
    message: String = "所有候选均失败: " + failures.joinToString("; ") { "${it.candidate}: ${it.reason}" },
) : Exception(message)

data class DownloadOutcome(
    val handle: SinkHandle,
    val actualQuality: Quality,
    val fallbackLog: List<CandidateFailure>,
    val verification: TagVerification?,
)

interface DownloadListener {
    suspend fun onState(state: DownloadState, detail: String? = null) {}
    suspend fun onProgress(downloaded: Long, total: Long) {}
    suspend fun onFallback(from: Quality, to: Quality, reason: String) {}
}

/**
 * 下载引擎（大纲 2.2）：探测 → 分段并发 + 动态重分段 → 403 单飞刷新 → 标签写入 → 双层核验。
 * 歌曲级并发由调用方（DownloadManager）用信号量控制，单曲分块并发在此处。
 */
class DownloadEngine(
    private val client: HttpClient,
    private val resolver: SourceResolver,
    private val provider: SourceUrlProvider,
    private val validator: AudioUrlValidator,
    private val refresher: UrlRefresher,
    private val sinkFactory: SinkFactory,
    private val tagWriter: TagWriter,
    private val verifier: AudioVerifier,
    private val store: TaskStore,
    private val clock: () -> Long = { 0L },
    private val chunkConcurrency: Int = 4,
    private val retry: RetryPolicy = RetryPolicy(),
    private val progressIntervalMillis: Long = 3_000L,
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    suspend fun download(job: DownloadJob, listener: DownloadListener = object : DownloadListener {}): DownloadOutcome {
        val candidates = resolver.candidates(job.songSource, job.targetQuality, job.mode)
        if (candidates.isEmpty()) {
            throw DownloadFailedException(emptyList(), "没有音源声明支持 ${job.targetQuality.label}")
        }

        val failures = mutableListOf<CandidateFailure>()
        listener.onState(DownloadState.PROBING, "候选 ${candidates.size} 个")

        for ((index, candidate) in candidates.withIndex()) {
            try {
                if (index > 0) {
                    listener.onFallback(candidates[index - 1].quality, candidate.quality, "上一候选失败")
                }
                return attempt(job, candidate, failures, listener)
            } catch (t: Throwable) {
                val reason = t.message ?: t::class.simpleName ?: "未知错误"
                failures += CandidateFailure(candidate, reason, t is UrlRefreshExhausted)
                persistFailure(job, failures)
            }
        }
        throw DownloadFailedException(failures)
    }

    private suspend fun attempt(
        job: DownloadJob,
        candidate: Candidate,
        failures: List<CandidateFailure>,
        listener: DownloadListener,
    ): DownloadOutcome {
        val fetched = provider.fetch(candidate, job.musicInfo)
        val check = validator.validate(fetched.url)
        if (check is UrlCheck.Fail) throw UrlRejectedException(check.reason)

        val acceptingRanges = check is UrlCheck.Ok && check.acceptsRanges
        val total = (check as? UrlCheck.Ok)?.contentLength ?: 0L

        val handle = sinkFactory.create(job)
        try {
            val actualSize = if (!acceptingRanges || total <= SINGLE_CONNECTION_LIMIT) {
                downloadSingle(job, fetched.url, handle.sink, total, listener)
            } else {
                downloadSegmented(job, fetched.url, handle.sink, total, listener)
            }
            handle.sink.flush()

            listener.onState(DownloadState.VERIFYING_AUDIO)
            if (!verifier.verifyAudio(handle)) throw CorruptedAudioException("容器/音频流解析失败")

            listener.onState(DownloadState.WRITING_TAGS)
            val writeResult: TagWriteResult = tagWriter.write(handle, job.metadata)

            listener.onState(DownloadState.VERIFYING_TAGS)
            val verification = verifier.verifyTags(handle, writeResult.expectation)

            handle.sink.commit(actualSize)
            return DownloadOutcome(handle, fetched.quality, failures, verification)
        } catch (t: Throwable) {
            runCatching { handle.sink.abort() }
            throw t
        }
    }

    // ---------------- 分段下载 ----------------

    private suspend fun downloadSegmented(
        job: DownloadJob,
        initialUrl: String,
        sink: RandomAccessSink,
        total: Long,
        listener: DownloadListener,
    ): Long = coroutineScope {
        val coordinator = SegmentationCoordinator(total, SegmentationCoordinator.defaultSegmentCount(total))
        val urlRef = UrlBox(initialUrl)
        var lastReported = 0L

        val ticker = launch {
            while (true) {
                delay(progressIntervalMillis)
                val done = coordinator.downloadedBytes()
                listener.onProgress(done, total)
                if (done != lastReported) {
                    lastReported = done
                    persistProgress(job, coordinator, done, total)
                }
            }
        }

        val workers = (0 until chunkConcurrency).map {
            async {
                while (true) {
                    val segment = coordinator.claim() ?: break
                    var current: SegmentationCoordinator.Snapshot? = segment
                    while (current != null) {
                        runSegment(job, current, coordinator, urlRef, sink, listener)
                        current = coordinator.complete(current.index)
                    }
                }
            }
        }
        try {
            workers.awaitAll()
        } finally {
            ticker.cancel()
        }
        coordinator.downloadedBytes()
    }

    private suspend fun runSegment(
        job: DownloadJob,
        segment: SegmentationCoordinator.Snapshot,
        coordinator: SegmentationCoordinator,
        urlRef: UrlBox,
        sink: RandomAccessSink,
        listener: DownloadListener,
    ) {
        var downloaded = segment.downloaded
        var transientAttempts = 0
        while (segment.start + downloaded <= segment.endInclusive) {
            val from = segment.start + downloaded
            var written = 0L
            val outcome = runCatching {
                fetchRange(urlRef.value, from, segment.endInclusive) { buffer, length ->
                    sink.writeAt(from + written, buffer, 0, length)
                    written += length
                    downloaded += length
                    coordinator.addProgress(segment.index, length.toLong())
                }
            }

            outcome.fold(
                onSuccess = { status ->
                    when {
                        status in AUTH_FAILURES -> {
                            // 凭据类错误：单飞刷新 URL 后立即从断点重试，不消耗 transient 配额
                            urlRef.value = refreshUrl(job, urlRef.value)
                        }

                        status == 416 -> throw CorruptedAudioException("服务器拒绝区间 $from-${segment.endInclusive}")
                        status !in listOf(200, 206) -> throw IllegalStateException("HTTP $status")
                        else -> return
                    }
                },
                onFailure = { t ->
                    transientAttempts++
                    if (transientAttempts > retry.transientRetryPerQuality) throw t
                    delay(300L * transientAttempts)
                },
            )
        }
    }

    private suspend fun refreshUrl(job: DownloadJob, current: String): String =
        refresher.refresh(job.taskId) {
            val candidate = resolver.candidates(job.songSource, job.targetQuality, job.mode).firstOrNull()
                ?: throw UrlRefreshExhausted("无可用候选用于刷新")
            provider.fetch(candidate, job.musicInfo).url
        }

    /** 单连接路径：服务器不支持 Range 或文件较小时（C1）。 */
    private suspend fun downloadSingle(
        job: DownloadJob,
        url: String,
        sink: RandomAccessSink,
        total: Long,
        listener: DownloadListener,
    ): Long {
        var written = 0L
        val status = fetchRange(url, start = null, endInclusive = null) { buffer, length ->
            sink.writeAt(written, buffer, 0, length)
            written += length
            listener.onProgress(written, total)
        }
        if (status in AUTH_FAILURES) throw UrlRejectedException("HTTP $status")
        if (status !in listOf(200, 206)) throw IllegalStateException("HTTP $status")
        return written
    }

    private suspend fun fetchRange(
        url: String,
        start: Long?,
        endInclusive: Long?,
        onChunk: suspend (ByteArray, Int) -> Unit,
    ): Int = client.prepareGet(url) {
        if (start != null && endInclusive != null) header("Range", "bytes=$start-$endInclusive")
    }.execute { response ->
        val status = response.status.value
        if (status in AUTH_FAILURES || status == 416 || status !in listOf(200, 206)) return@execute status
        val channel = response.bodyAsChannel()
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read <= 0) break
            onChunk(buffer.copyOf(read), read)
        }
        status
    }

    private class UrlBox(var value: String)

    private suspend fun persistProgress(
        job: DownloadJob,
        coordinator: SegmentationCoordinator,
        downloaded: Long,
        total: Long,
    ) {
        val snapshot = coordinator.snapshot().map {
            SegmentStateDto(it.index, it.start, it.endInclusive, it.downloaded, it.completed)
        }
        val existing = store.load(job.taskId)
        store.upsert(
            (existing ?: TaskRecord(
                id = job.taskId,
                state = DownloadState.DOWNLOADING,
                targetQuality = job.targetQuality,
                musicInfoJson = job.musicInfo.encodeToString(),
                createdAt = clock(),
            )).copy(
                state = DownloadState.DOWNLOADING,
                totalBytes = total,
                downloadedBytes = downloaded,
                segmentStateJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(SegmentStateDto.serializer()), snapshot),
                updatedAt = clock(),
            ),
        )
    }

    private suspend fun persistFailure(job: DownloadJob, failures: List<CandidateFailure>) {
        val existing = store.load(job.taskId)
        store.upsert(
            (existing ?: TaskRecord(
                id = job.taskId,
                state = DownloadState.FAILED,
                targetQuality = job.targetQuality,
                musicInfoJson = job.musicInfo.encodeToString(),
                createdAt = clock(),
            )).copy(
                state = DownloadState.FAILED,
                fallbackLogJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(FallbackDto.serializer()), failures.map {
                    FallbackDto(it.candidate.sourceId, it.candidate.quality.name, it.reason)
                }),
                updatedAt = clock(),
            ),
        )
    }

    @Serializable
    private data class FallbackDto(val sourceId: String, val quality: String, val reason: String)

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        const val SINGLE_CONNECTION_LIMIT = 2L * 1024 * 1024
        private val AUTH_FAILURES = AudioUrlValidator.AuthFailureStatuses
    }
}

class UrlRejectedException(reason: String) : Exception("URL 验证失败: $reason")
class CorruptedAudioException(reason: String) : Exception(reason)
class UrlRefreshExhausted(reason: String) : Exception(reason)
