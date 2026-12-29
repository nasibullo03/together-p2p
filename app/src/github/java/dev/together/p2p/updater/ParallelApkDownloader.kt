package dev.together.p2p.updater

import dev.together.p2p.tor.TorHttpProxyConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
) {
    val progressPct: Int
        get() = if (totalBytes > 0L) {
            ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
}

private data class ByteChunk(
    val start: Long,
    val endInclusive: Long,
)

private data class ProbeResult(
    val finalUrl: String,
    val supportsRange: Boolean,
    val totalBytes: Long,
)

/**
 * Multi-connection HTTP/1.1 Range APK downloader tuned for high-RTT mobile networks.
 *
 * Uses HTTP/1.1 + IPv4-first DNS + parallel byte ranges to avoid HTTP/2 single-flow
 * congestion stalls, falling back to single-stream download when the origin does not
 * advertise 206 Partial Content.
 */
class ParallelApkDownloader(
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    private val minSegmentedBytes: Long = DEFAULT_MIN_SEGMENTED_BYTES,
    private val maxChunkRetries: Int = DEFAULT_MAX_CHUNK_RETRIES,
    private val progressIntervalMs: Long = DEFAULT_PROGRESS_INTERVAL_MS,
    private val torProxyProvider: () -> TorHttpProxyConfig? = { null },
    private val useTorProvider: () -> Boolean = { false },
) {
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            InetAddress.getAllByName(hostname).sortedBy { it is Inet6Address }
    }

    private val sharedPool = ConnectionPool(maxConcurrency.coerceAtLeast(6) + 2, 2, TimeUnit.MINUTES)

    private val directClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .dns(ipv4FirstDns)
        .connectionPool(sharedPool)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val torClientLock = Any()
    private var cachedTorPair: Pair<TorHttpProxyConfig, OkHttpClient>? = null

    private fun resolveClient(): OkHttpClient = if (!useTorProvider()) {
        directClient
    } else {
        val proxy = torProxyProvider()
            ?: throw IOException("Tor HTTP-прокси ещё не готов — загрузка через Tor приостановлена")
        synchronized(torClientLock) {
            val existing = cachedTorPair
            if (existing != null && existing.first == proxy) {
                existing.second
            } else {
                val built = OkHttpClient.Builder()
                    .protocols(listOf(Protocol.HTTP_1_1))
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                if (hostname == "127.0.0.1" || hostname.equals("localhost", ignoreCase = true)) {
                                    return Dns.SYSTEM.lookup(hostname)
                                }
                                throw UnknownHostException("Clearnet DNS disabled during Tor APK download")
                            }
                        }
                    )
                    .connectionPool(sharedPool)
                    .connectTimeout(25, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .let { proxy.applyTo(it) }
                    .build()
                cachedTorPair = proxy to built
                built
            }
        }
    }

    private suspend inline fun <T> withCancellableCall(
        httpClient: OkHttpClient,
        request: Request,
        crossinline block: suspend (Response) -> T,
    ): T {
        val call = httpClient.newCall(request)
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { call.cancel() }
        }
        return try {
            val resp = suspendCancellableCoroutine<Response> { cont ->
                cont.invokeOnCancellation { runCatching { call.cancel() } }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (cont.isCancelled) return
                            cont.resumeWith(Result.failure(e))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (!cont.isActive) {
                                runCatching { response.close() }
                                return
                            }
                            cont.resumeWith(Result.success(response))
                        }
                    }
                )
            }
            resp.use { r ->
                currentCoroutineContext().ensureActive()
                block(r)
            }
        } finally {
            handle?.dispose()
        }
    }

    suspend fun downloadFile(
        url: String,
        expectedSizeHint: Long,
        userAgent: String,
        targetFile: File,
        onProgress: (DownloadProgress) -> Unit,
    ) {
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        partFile.delete()
        // Snapshot the HTTP client once so direct and Tor chunks never mix mid-download.
        val activeClient = resolveClient()
        try {
            val probeReq = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", userAgent)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-0")
                .build()

            var probeResult: ProbeResult? = null
            withCancellableCall(activeClient, probeReq) { resp ->
                if (resp.code == 416) {
                    // Range probe rejected by server/CDN; fall back cleanly to unsegmented GET
                    probeResult = ProbeResult(finalUrl = url, supportsRange = false, totalBytes = expectedSizeHint.coerceAtLeast(0L))
                } else if (!resp.isSuccessful) {
                    throw IOException("Ошибка загрузки APK: HTTP ${resp.code}")
                } else {
                    val finalUrl = resp.request.url.toString()
                    if (url.startsWith("https://", ignoreCase = true) && !finalUrl.startsWith("https://", ignoreCase = true)) {
                        throw IOException("Небезопасный редирект с HTTPS на $finalUrl")
                    }
                    if (resp.code == 206) {
                        val rangeHeader = resp.header("Content-Range")
                        val total = parseProbe206Total(rangeHeader)
                            .takeIf { it > 0L }
                            ?: expectedSizeHint.coerceAtLeast(0L)
                        val validProbe = rangeHeader?.trim()?.startsWith("bytes 0-0/", ignoreCase = true) == true && total > 0L
                        probeResult = ProbeResult(finalUrl = finalUrl, supportsRange = validProbe, totalBytes = total)
                    } else {
                        // Server ignored Range -> reuse this open 200 OK body directly instead of reopening
                        val bodyTotal = resp.body?.contentLength()?.takeIf { it > 0L }
                            ?: expectedSizeHint.coerceAtLeast(0L)
                        streamSingleResponse(
                            response = resp,
                            totalBytes = bodyTotal,
                            targetFile = partFile,
                            onProgress = onProgress,
                        )
                        probeResult = null
                    }
                }
            }

            val probe = probeResult
            if (probe != null) {
                if (probe.supportsRange && probe.totalBytes >= minSegmentedBytes) {
                    downloadSegmented(
                        httpClient = activeClient,
                        initialUrl = url,
                        initialFinalUrl = probe.finalUrl,
                        totalBytes = probe.totalBytes,
                        targetFile = partFile,
                        userAgent = userAgent,
                        onProgress = onProgress,
                    )
                } else {
                    downloadSingleGet(
                        httpClient = activeClient,
                        url = probe.finalUrl,
                        originUrl = url,
                        expectedSizeHint = maxOf(probe.totalBytes, expectedSizeHint),
                        userAgent = userAgent,
                        targetFile = partFile,
                        onProgress = onProgress,
                    )
                }
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
        } catch (t: Throwable) {
            partFile.delete()
            if (t is CancellationException) throw t
            throw t
        }
    }

    private suspend fun downloadSegmented(
        httpClient: OkHttpClient,
        initialUrl: String,
        initialFinalUrl: String,
        totalBytes: Long,
        targetFile: File,
        userAgent: String,
        onProgress: (DownloadProgress) -> Unit,
    ) {
        RandomAccessFile(targetFile, "rw").use { raf ->
            raf.setLength(totalBytes)
        }

        val chunks = buildChunks(totalBytes, chunkSizeBytes.coerceAtLeast(16_384L))
        val nextChunkIndex = AtomicInteger(0)
        val downloaded = AtomicLong(0L)
        val resolvedUrlRef = AtomicReference(initialFinalUrl)

        val progressTracker = SpeedTracker(progressIntervalMs)
        progressTracker.maybeSample(0L, totalBytes, force = true)?.let(onProgress)

        FileChannel.open(targetFile.toPath(), StandardOpenOption.WRITE).use { channel ->
            coroutineScope {
                val workerCount = maxConcurrency.coerceAtLeast(1).coerceAtMost(chunks.size)
                repeat(workerCount) {
                    launch(Dispatchers.IO) {
                        val buf = ByteArray(IO_BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val idx = nextChunkIndex.getAndIncrement()
                            if (idx >= chunks.size) break
                            val chunk = chunks[idx]
                            val startedUrl = resolvedUrlRef.get()
                            val updatedUrl = downloadChunkWithRetry(
                                httpClient = httpClient,
                                initialUrl = initialUrl,
                                currentFinalUrl = startedUrl,
                                chunk = chunk,
                                totalBytes = totalBytes,
                                channel = channel,
                                userAgent = userAgent,
                                buffer = buf,
                                onBytesWritten = { count ->
                                    val nowBytes = downloaded.addAndGet(count).coerceIn(0L, totalBytes)
                                    progressTracker.maybeSample(nowBytes, totalBytes, force = false)?.let(onProgress)
                                },
                                onResolveRefresh = { refreshed -> resolvedUrlRef.compareAndSet(startedUrl, refreshed) },
                            )
                            if (updatedUrl != startedUrl) {
                                resolvedUrlRef.compareAndSet(startedUrl, updatedUrl)
                            }
                        }
                    }
                }
            }
            channel.force(false)
        }

        if (targetFile.length() != totalBytes) {
            throw IOException("Неполный файл обновления: ${targetFile.length()} из $totalBytes байт")
        }
        progressTracker.maybeSample(totalBytes, totalBytes, force = true)?.let(onProgress)
    }

    private suspend fun downloadChunkWithRetry(
        httpClient: OkHttpClient,
        initialUrl: String,
        currentFinalUrl: String,
        chunk: ByteChunk,
        totalBytes: Long,
        channel: FileChannel,
        userAgent: String,
        buffer: ByteArray,
        onBytesWritten: (Long) -> Unit,
        onResolveRefresh: (String) -> Unit,
    ): String {
        var activeUrl = currentFinalUrl
        var chunkOffset = 0L
        val chunkLength = chunk.endInclusive - chunk.start + 1L
        var lastError: Throwable? = null
        var attempt = 0
        var urlRefreshedForChunk = false

        while (attempt <= maxChunkRetries) {
            currentCoroutineContext().ensureActive()
            val reqStart = chunk.start + chunkOffset
            if (reqStart > chunk.endInclusive) return activeUrl

            var retryImmediatelyAfterRefresh = false
            try {
                val req = Request.Builder()
                    .url(activeUrl)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("User-Agent", userAgent)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=$reqStart-${chunk.endInclusive}")
                    .build()

                withCancellableCall(httpClient, req) { resp ->
                    if ((resp.code == 403 || resp.code == 410) && !urlRefreshedForChunk) {
                        urlRefreshedForChunk = true
                        activeUrl = refreshRedirectUrl(httpClient, initialUrl, userAgent)
                        onResolveRefresh(activeUrl)
                        retryImmediatelyAfterRefresh = true
                        return@withCancellableCall
                    }
                    val validSingle = reqStart == 0L && chunk.endInclusive == totalBytes - 1L && resp.code == 200
                    if (resp.code != 206 && !validSingle) {
                        throw IOException("Ошибка сегмента ${chunk.start}-${chunk.endInclusive}: HTTP ${resp.code}")
                    }
                    if (resp.code == 206) {
                        val contentRange = resp.header("Content-Range").orEmpty()
                        if (!contentRange.startsWith("bytes $reqStart-", ignoreCase = true)) {
                            throw IOException("Некорректный Content-Range сегмента: $contentRange (ожидалось bytes $reqStart-)")
                        }
                    }
                    val body = resp.body ?: throw IOException("Пустой ответ сегмента")
                    val expectedSlice = chunk.endInclusive - reqStart + 1L
                    var readThisAttempt = 0L
                    body.byteStream().use { input ->
                        while (readThisAttempt < expectedSlice) {
                            currentCoroutineContext().ensureActive()
                            val toRead = minOf(buffer.size.toLong(), expectedSlice - readThisAttempt).toInt()
                            val n = input.read(buffer, 0, toRead)
                            if (n <= 0) break
                            writeFully(channel, buffer, n, reqStart + readThisAttempt)
                            readThisAttempt += n
                            chunkOffset += n
                            onBytesWritten(n.toLong())
                        }
                    }
                    if (chunkOffset < chunkLength) {
                        throw IOException("Преждевременный конец сегмента: $chunkOffset из $chunkLength байт")
                    }
                }
                if (!retryImmediatelyAfterRefresh) {
                    return activeUrl
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
            }
            if (!retryImmediatelyAfterRefresh) {
                attempt++
            }
        }

        throw IOException(
            "Не удалось загрузить часть обновления: ${lastError?.localizedMessage ?: "сетевая ошибка"}",
            lastError,
        )
    }

    private suspend fun refreshRedirectUrl(
        httpClient: OkHttpClient,
        url: String,
        userAgent: String,
    ): String {
        val req = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", userAgent)
            .header("Range", "bytes=0-0")
            .build()
        return withCancellableCall(httpClient, req) { resp ->
            if (!resp.isSuccessful) throw IOException("Ошибка обновления ссылки APK: HTTP ${resp.code}")
            val refreshed = resp.request.url.toString()
            if (url.startsWith("https://", ignoreCase = true) && !refreshed.startsWith("https://", ignoreCase = true)) {
                throw IOException("Небезопасный редирект с HTTPS на $refreshed")
            }
            refreshed
        }
    }

    private suspend fun downloadSingleGet(
        httpClient: OkHttpClient,
        url: String,
        originUrl: String = url,
        expectedSizeHint: Long,
        userAgent: String,
        targetFile: File,
        onProgress: (DownloadProgress) -> Unit,
    ) {
        val urlsToTry = if (originUrl != url) listOf(url, originUrl) else listOf(url)
        var lastCode = 0
        for (targetUrl in urlsToTry) {
            val req = Request.Builder()
                .url(targetUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", userAgent)
                .header("Accept-Encoding", "identity")
                .build()
            var succeeded = false
            withCancellableCall(httpClient, req) { resp ->
                lastCode = resp.code
                if ((resp.code == 403 || resp.code == 410) && targetUrl != originUrl) {
                    return@withCancellableCall
                }
                if (!resp.isSuccessful) {
                    throw IOException("Ошибка загрузки APK: HTTP ${resp.code}")
                }
                val total = resp.body?.contentLength()?.takeIf { it > 0L } ?: expectedSizeHint.coerceAtLeast(0L)
                streamSingleResponse(resp, total, targetFile, onProgress)
                succeeded = true
            }
            if (succeeded) return
        }
        throw IOException("Ошибка загрузки APK: HTTP $lastCode")
    }

    private suspend fun streamSingleResponse(
        response: Response,
        totalBytes: Long,
        targetFile: File,
        onProgress: (DownloadProgress) -> Unit,
    ) {
        val body = response.body ?: throw IOException("Пустой ответ от сервера релизов")
        val resolvedTotal = body.contentLength().takeIf { it > 0L } ?: totalBytes.coerceAtLeast(0L)
        val tracker = SpeedTracker(progressIntervalMs)
        tracker.maybeSample(0L, resolvedTotal, force = true)?.let(onProgress)
        var copied = 0L

        body.byteStream().use { input ->
            FileOutputStream(targetFile).use { out ->
                val buf = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    copied += n
                    tracker.maybeSample(copied, maxOf(resolvedTotal, copied), force = false)?.let(onProgress)
                }
            }
        }
        if (resolvedTotal > 0L && copied < resolvedTotal) {
            throw IOException("Неполная загрузка APK: $copied из $resolvedTotal байт")
        }
        tracker.maybeSample(copied, maxOf(resolvedTotal, copied), force = true)?.let(onProgress)
    }

    private class SpeedTracker(private val intervalMs: Long) {
        private val lock = Any()
        private val startNs = System.nanoTime()
        private var lastReportMs = 0L
        private var lastSpeedNs = startNs
        private var lastSpeedBytes = 0L
        private var smoothedBps = 0L

        fun maybeSample(bytesNow: Long, totalBytes: Long, force: Boolean): DownloadProgress? = synchronized(lock) {
            val nowMs = System.currentTimeMillis()
            if (!force && intervalMs > 0L && (nowMs - lastReportMs) < intervalMs) {
                return@synchronized null
            }
            lastReportMs = nowMs
            val nowNs = System.nanoTime()
            val dtNs = nowNs - lastSpeedNs
            if (dtNs >= 400_000_000L) {
                val deltaBytes = (bytesNow - lastSpeedBytes).coerceAtLeast(0L)
                val instantBps = (deltaBytes * 1_000_000_000L) / dtNs
                smoothedBps = if (smoothedBps == 0L) instantBps else ((instantBps * 35L + smoothedBps * 65L) / 100L)
                lastSpeedNs = nowNs
                lastSpeedBytes = bytesNow
            } else if (smoothedBps == 0L && nowNs > startNs && bytesNow > 0L) {
                smoothedBps = (bytesNow * 1_000_000_000L) / (nowNs - startNs).coerceAtLeast(1L)
            }
            DownloadProgress(
                downloadedBytes = bytesNow,
                totalBytes = totalBytes,
                speedBytesPerSec = smoothedBps,
            )
        }
    }

    private fun writeFully(channel: FileChannel, bytes: ByteArray, length: Int, fileOffset: Long) {
        val buf = ByteBuffer.wrap(bytes, 0, length)
        var pos = fileOffset
        while (buf.hasRemaining()) {
            val written = channel.write(buf, pos)
            if (written <= 0) throw IOException("Не удалось записать данные обновления на диск")
            pos += written
        }
    }

    private fun buildChunks(totalBytes: Long, segmentSize: Long): List<ByteChunk> {
        val chunks = ArrayList<ByteChunk>(((totalBytes + segmentSize - 1L) / segmentSize).toInt().coerceAtLeast(1))
        var start = 0L
        while (start < totalBytes) {
            val end = (start + segmentSize - 1L).coerceAtMost(totalBytes - 1L)
            chunks += ByteChunk(start = start, endInclusive = end)
            start = end + 1L
        }
        return chunks
    }

    private fun parseProbe206Total(headerValue: String?): Long {
        if (headerValue.isNullOrBlank()) return -1L
        val totalPart = headerValue.substringAfter('/', missingDelimiterValue = "").trim()
        return totalPart.toLongOrNull() ?: -1L
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L
        const val DEFAULT_MAX_CONCURRENCY = 6
        const val DEFAULT_MIN_SEGMENTED_BYTES = 512L * 1024L
        const val DEFAULT_MAX_CHUNK_RETRIES = 3
        const val DEFAULT_PROGRESS_INTERVAL_MS = 250L
        private const val IO_BUFFER_SIZE = 65_536
    }
}
