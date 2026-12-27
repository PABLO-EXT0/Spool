package dev.pabloext0.spool.link

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder

class SpoolApiException(
    val statusCode: Int,
    val code: String,
    override val message: String,
) : IOException("HTTP $statusCode [$code]: $message")

class SpoolVerificationException(message: String) : IOException(message)

/**
 * Typed HTTPS v1 client for a paired Spool desktop host.
 * Requires a private LAN host enforced by [PrivateLanGuard].
 */
class SpoolApiClient(
    host: String,
    val port: Int = DEFAULT_HTTPS_PORT,
    private val client: OkHttpClient,
    private val bearerToken: String? = null,
    allowEmulatorHost: Boolean = false,
    allowAwayHost: Boolean = false,
) {
    val host: String = PrivateLanGuard.requireAllowedHost(host, allowAwayHost, allowEmulatorHost)

    init {
        require(port in 1..65535) { "Port must be in 1..65535, got: $port" }
    }

    private val baseHttpUrl: HttpUrl = run {
        val unwrapped = this.host.removePrefix("[").removeSuffix("]")
        val urlHost = if (unwrapped.contains(':')) "[$unwrapped]" else unwrapped
        "https://$urlHost:$port".toHttpUrl()
    }

    fun authHeaders(): Map<String, String> =
        if (!bearerToken.isNullOrBlank()) mapOf("Authorization" to "Bearer $bearerToken") else emptyMap()

    fun thumbnailUrl(videoId: String): String =
        endpointUrl("v1", "videos", videoId, "thumb").toString()

    fun thumbnailRequest(videoId: String): Request =
        authorizedRequestBuilder(endpointUrl("v1", "videos", videoId, "thumb")).get().build()

    fun streamUrl(videoId: String): String =
        endpointUrl("v1", "videos", videoId, "stream").toString()

    fun streamUrlWithTicket(videoId: String, ticket: String): String =
        "${streamUrl(videoId)}?ticket=${URLEncoder.encode(ticket, "UTF-8")}"

    fun createStreamTicket(videoId: String): String {
        val body = "{}".toRequestBody(JSON_MEDIA_TYPE)
        val request = authorizedRequestBuilder(endpointUrl("v1", "videos", videoId, "ticket"))
            .post(body)
            .build()
        return executeJsonObject(request) { StreamTicketResponse.fromJson(it).ticket }
    }

    fun remuxUrl(videoId: String, startMs: Long = 0L): String {
        val builder = endpointUrl("v1", "videos", videoId, "remux").newBuilder()
        if (startMs > 0L) {
            builder.addQueryParameter("start_ms", startMs.toString())
        }
        return builder.build().toString()
    }

    fun getInfo(): ServerInfo {
        val request = Request.Builder()
            .url(endpointUrl("v1", "info"))
            .get()
            .build()
        return executeJsonObject(request) { ServerInfo.fromJson(it) }
    }

    fun claimPairing(payload: PairClaimRequest): PairClaimResponse {
        val body = payload.toJson().toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(endpointUrl("v1", "pair", "claim"))
            .post(body)
            .build()
        return executeJsonObject(request) { PairClaimResponse.fromJson(it) }
    }

    fun sync(query: LibraryQuery = LibraryQuery()): LibrarySyncResponse {
        val urlBuilder = endpointUrl("v1", "sync").newBuilder()
        query.since?.let { urlBuilder.addQueryParameter("since", it.toString()) }
        query.rootId?.let { urlBuilder.addQueryParameter("root_id", it) }
        query.folder?.let { urlBuilder.addQueryParameter("folder", it) }
        query.q?.let { urlBuilder.addQueryParameter("q", it) }
        query.favorite?.let { urlBuilder.addQueryParameter("favorite", it.toString()) }
        query.sort?.let { urlBuilder.addQueryParameter("sort", it) }
        query.limit?.let { urlBuilder.addQueryParameter("limit", it.toString()) }
        query.offset?.let { urlBuilder.addQueryParameter("offset", it.toString()) }

        val request = authorizedRequestBuilder(urlBuilder.build()).get().build()
        return executeJsonObject(request) { LibrarySyncResponse.fromJson(it) }
    }

    fun getFolders(): List<FolderSummary> {
        val request = authorizedRequestBuilder(endpointUrl("v1", "folders")).get().build()
        return execute(request) { text ->
            val arr = JSONArray(text)
            List(arr.length()) { i -> FolderSummary.fromJson(arr.getJSONObject(i)) }
        }
    }

    fun getVideo(videoId: String): VideoRecord {
        val request = authorizedRequestBuilder(endpointUrl("v1", "videos", videoId)).get().build()
        return executeJsonObject(request) { VideoRecord.fromJson(it) }
    }

    fun updateVideoState(videoId: String, update: UpdateVideoStateRequest): VideoRecord {
        val body = update.toJson().toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = authorizedRequestBuilder(endpointUrl("v1", "videos", videoId, "state"))
            .patch(body)
            .build()
        return executeJsonObject(request) { VideoRecord.fromJson(it) }
    }

    fun checkArchive(checkRequest: ArchiveCheckRequest): ArchiveCheckResponse {
        val body = checkRequest.toJson().toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = authorizedRequestBuilder(endpointUrl("v1", "archive", "check"))
            .post(body)
            .build()
        return executeJsonObject(request) { ArchiveCheckResponse.fromJson(it) }
    }

    /**
     * Streams an archive file directly from [inputStreamProvider] without buffering
     * the full payload in RAM, reports chunked byte progress, and verifies the server's
     * returned byte count and SHA-256 digest match the expected values.
     */
    fun uploadArchive(
        rootId: String,
        relPath: String,
        expectedBytes: Long,
        expectedSha256: String,
        inputStreamProvider: () -> InputStream,
        contentType: String = "application/octet-stream",
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null,
    ): ArchiveUploadResponse {
        require(expectedBytes >= 0L) { "expectedBytes must be >= 0" }
        val normalizedExpectedHash = PinnedTlsClient.normalizeFingerprint(expectedSha256)
        require(SHA256_HEX_REGEX.matches(normalizedExpectedHash)) {
            "expectedSha256 must be a 64-character hex string"
        }

        val mediaType = contentType.toMediaType()
        val streamingBody = StreamingInputRequestBody(
            mediaType = mediaType,
            expectedBytes = expectedBytes,
            inputStreamProvider = inputStreamProvider,
            onProgress = onProgress,
        )

        val request = authorizedRequestBuilder(endpointUrl("v1", "archive", "upload"))
            .header("X-Spool-Root-Id", rootId)
            .header("X-Spool-Rel-Path", relPath)
            .header("X-Spool-Expected-Bytes", expectedBytes.toString())
            .header("X-Spool-Expected-Sha256", normalizedExpectedHash)
            .post(streamingBody)
            .build()

        val result = executeJsonObject(request) { ArchiveUploadResponse.fromJson(it) }

        if (result.bytesWritten != expectedBytes) {
            throw SpoolVerificationException(
                "Archive upload byte mismatch: expected=$expectedBytes actual=${result.bytesWritten}"
            )
        }
        val actualHash = PinnedTlsClient.normalizeFingerprint(result.sha256Hex)
        if (actualHash != normalizedExpectedHash) {
            throw SpoolVerificationException(
                "Archive upload SHA-256 mismatch: expected=$normalizedExpectedHash actual=$actualHash"
            )
        }
        return result
    }

    private fun endpointUrl(vararg segments: String): HttpUrl =
        baseHttpUrl.newBuilder().apply {
            for (segment in segments) {
                addPathSegment(segment)
            }
        }.build()

    private fun authorizedRequestBuilder(url: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(url)
        if (!bearerToken.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $bearerToken")
        }
        return builder
    }

    private fun <T> executeJsonObject(request: Request, parse: (JSONObject) -> T): T =
        execute(request) { text -> parse(JSONObject(text)) }

    private fun <T> execute(request: Request, parse: (String) -> T): T {
        client.newCall(request).execute().use { response ->
            val bodyText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw toApiException(response, bodyText)
            }
            return parse(bodyText)
        }
    }

    private fun toApiException(response: Response, bodyText: String): SpoolApiException {
        val parsed = runCatching { ApiErrorBody.fromJson(JSONObject(bodyText)) }.getOrNull()
        return if (parsed != null) {
            SpoolApiException(response.code, parsed.code, parsed.error)
        } else {
            SpoolApiException(
                statusCode = response.code,
                code = "http_${response.code}",
                message = bodyText.ifBlank { response.message },
            )
        }
    }

    private class StreamingInputRequestBody(
        private val mediaType: MediaType,
        private val expectedBytes: Long,
        private val inputStreamProvider: () -> InputStream,
        private val onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)?,
    ) : RequestBody() {
        override fun contentType(): MediaType = mediaType
        override fun contentLength(): Long = expectedBytes

        override fun writeTo(sink: BufferedSink) {
            val buffer = ByteArray(STREAM_CHUNK_BYTES)
            var sent = 0L
            inputStreamProvider().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    sent += read
                    onProgress?.invoke(sent, expectedBytes)
                }
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private const val STREAM_CHUNK_BYTES = 64 * 1024
    }
}
