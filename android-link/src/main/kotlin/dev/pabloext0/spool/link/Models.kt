package dev.pabloext0.spool.link

import org.json.JSONArray
import org.json.JSONObject

const val PROTOCOL_VERSION: Int = 1
const val DEFAULT_HTTPS_PORT: Int = 7433
const val MDNS_SERVICE_TYPE: String = "_spool._tcp.local."

enum class ConnectionKind(val wireValue: String) {
    HOME_LAN("home_lan"),
    DIRECT_WIFI("direct_wifi"),
    REMOTE("remote"),
    OFFLINE("offline");

    companion object {
        fun fromWire(value: String): ConnectionKind =
            entries.firstOrNull { it.wireValue == value } ?: OFFLINE
    }
}

data class RelayConfig(
    val host: String,
    val port: Int,
    val phoneKey: String,
) {
    override fun toString(): String = "RelayConfig($host:$port)"

    fun endpoint(): String {
        val unwrapped = host.removePrefix("[").removeSuffix("]")
        return if (unwrapped.contains(':')) "[$unwrapped]:$port" else "$unwrapped:$port"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("host", host)
        .put("port", port)
        .put("phone_key", phoneKey)

    companion object {
        const val DEFAULT_PORT: Int = 47_821
        private val HEX_KEY_REGEX = Regex("^[0-9a-f]{64}$")

        fun of(host: String, port: Int, phoneKey: String): RelayConfig? {
            val trimmedHost = host.trim()
            if (trimmedHost.isEmpty() || trimmedHost.length > 253) return null
            if (trimmedHost.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
            if (port !in 1..65535) return null
            val normalizedKey = phoneKey.trim().lowercase()
            if (!HEX_KEY_REGEX.matches(normalizedKey)) return null
            return RelayConfig(host = trimmedHost, port = port, phoneKey = normalizedKey)
        }

        fun fromJson(json: JSONObject): RelayConfig {
            val host = json.getString("host")
            val port = json.optNullableInt("port") ?: DEFAULT_PORT
            val key = when {
                json.has("phone_key") && !json.isNull("phone_key") -> json.getString("phone_key")
                json.has("phoneKey") && !json.isNull("phoneKey") -> json.getString("phoneKey")
                else -> throw IllegalArgumentException("RelayConfig missing phone_key")
            }
            return of(host, port, key)
                ?: throw IllegalArgumentException("Invalid RelayConfig: host=$host port=$port")
        }
    }
}

enum class VideoAvailability(val wireValue: String) {
    AVAILABLE("available"),
    ROOT_OFFLINE("root_offline"),
    MISSING("missing");

    companion object {
        fun fromWire(value: String): VideoAvailability =
            entries.firstOrNull { it.wireValue == value } ?: MISSING
    }
}

data class MediaRoot(
    val id: String,
    val path: String,
    val label: String,
    val volumeId: String?,
    val online: Boolean,
    val videoCount: Long,
    val totalBytes: Long,
    val lastScanAt: Long?,
    val createdAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("path", path)
        .put("label", label)
        .putNullable("volume_id", volumeId)
        .put("online", online)
        .put("video_count", videoCount)
        .put("total_bytes", totalBytes)
        .putNullable("last_scan_at", lastScanAt)
        .put("created_at", createdAt)

    companion object {
        fun fromJson(json: JSONObject): MediaRoot = MediaRoot(
            id = json.getString("id"),
            path = json.getString("path"),
            label = json.getString("label"),
            volumeId = json.optNullableString("volume_id"),
            online = json.getBoolean("online"),
            videoCount = json.getLong("video_count"),
            totalBytes = json.getLong("total_bytes"),
            lastScanAt = json.optNullableLong("last_scan_at"),
            createdAt = json.getLong("created_at"),
        )
    }
}

data class VideoRecord(
    val id: String,
    val rootId: String,
    val relPath: String,
    val folder: String,
    val title: String,
    val fileName: String,
    val fileSize: Long,
    val mtimeSecs: Long,
    val durationMs: Long?,
    val width: Int?,
    val height: Int?,
    val container: String,
    val videoCodec: String?,
    val audioCodec: String?,
    val needsRemux: Boolean,
    val thumbReady: Boolean,
    val favorite: Boolean,
    val resumeMs: Long,
    val lastPlayedAt: Long?,
    val availability: VideoAvailability,
    val addedAt: Long,
    val updatedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("root_id", rootId)
        .put("rel_path", relPath)
        .put("folder", folder)
        .put("title", title)
        .put("file_name", fileName)
        .put("file_size", fileSize)
        .put("mtime_secs", mtimeSecs)
        .putNullable("duration_ms", durationMs)
        .putNullable("width", width)
        .putNullable("height", height)
        .put("container", container)
        .putNullable("video_codec", videoCodec)
        .putNullable("audio_codec", audioCodec)
        .put("needs_remux", needsRemux)
        .put("thumb_ready", thumbReady)
        .put("favorite", favorite)
        .put("resume_ms", resumeMs)
        .putNullable("last_played_at", lastPlayedAt)
        .put("availability", availability.wireValue)
        .put("added_at", addedAt)
        .put("updated_at", updatedAt)

    companion object {
        fun fromJson(json: JSONObject): VideoRecord = VideoRecord(
            id = json.getString("id"),
            rootId = json.getString("root_id"),
            relPath = json.getString("rel_path"),
            folder = json.getString("folder"),
            title = json.getString("title"),
            fileName = json.getString("file_name"),
            fileSize = json.getLong("file_size"),
            mtimeSecs = json.getLong("mtime_secs"),
            durationMs = json.optNullableLong("duration_ms"),
            width = json.optNullableInt("width"),
            height = json.optNullableInt("height"),
            container = json.getString("container"),
            videoCodec = json.optNullableString("video_codec"),
            audioCodec = json.optNullableString("audio_codec"),
            needsRemux = json.getBoolean("needs_remux"),
            thumbReady = json.getBoolean("thumb_ready"),
            favorite = json.getBoolean("favorite"),
            resumeMs = json.getLong("resume_ms"),
            lastPlayedAt = json.optNullableLong("last_played_at"),
            availability = VideoAvailability.fromWire(json.getString("availability")),
            addedAt = json.getLong("added_at"),
            updatedAt = json.getLong("updated_at"),
        )
    }
}

data class ServerInfo(
    val hostId: String,
    val hostName: String,
    val version: String,
    val protocolVersion: Int,
    val certFingerprintSha256: String,
    val totalVideos: Long,
    val rootsOnline: Long,
    val rootsTotal: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("host_id", hostId)
        .put("host_name", hostName)
        .put("version", version)
        .put("protocol_version", protocolVersion)
        .put("cert_fingerprint_sha256", certFingerprintSha256)
        .put("total_videos", totalVideos)
        .put("roots_online", rootsOnline)
        .put("roots_total", rootsTotal)

    companion object {
        fun fromJson(json: JSONObject): ServerInfo = ServerInfo(
            hostId = json.getString("host_id"),
            hostName = json.getString("host_name"),
            version = json.getString("version"),
            protocolVersion = json.getInt("protocol_version"),
            certFingerprintSha256 = json.getString("cert_fingerprint_sha256"),
            totalVideos = json.getLong("total_videos"),
            rootsOnline = json.getLong("roots_online"),
            rootsTotal = json.getLong("roots_total"),
        )
    }
}

data class PairClaimRequest(
    val oneTimeToken: String,
    val sasCode: String,
    val deviceName: String,
    val devicePublicKeyB64: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("one_time_token", oneTimeToken)
        .put("sas_code", sasCode)
        .put("device_name", deviceName)
        .put("device_public_key_b64", devicePublicKeyB64)

    companion object {
        fun fromJson(json: JSONObject): PairClaimRequest = PairClaimRequest(
            oneTimeToken = json.getString("one_time_token"),
            sasCode = json.getString("sas_code"),
            deviceName = json.getString("device_name"),
            devicePublicKeyB64 = json.getString("device_public_key_b64"),
        )
    }
}

data class PairClaimResponse(
    val deviceId: String,
    val hostId: String,
    val hostName: String,
    val bearerToken: String,
    val certFingerprintSha256: String,
    val protocolVersion: Int,
    val relay: RelayConfig? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("device_id", deviceId)
        .put("host_id", hostId)
        .put("host_name", hostName)
        .put("bearer_token", bearerToken)
        .put("cert_fingerprint_sha256", certFingerprintSha256)
        .put("protocol_version", protocolVersion)
        .putNullable("relay", relay?.toJson())

    companion object {
        fun fromJson(json: JSONObject): PairClaimResponse = PairClaimResponse(
            deviceId = json.getString("device_id"),
            hostId = json.getString("host_id"),
            hostName = json.getString("host_name"),
            bearerToken = json.getString("bearer_token"),
            certFingerprintSha256 = json.getString("cert_fingerprint_sha256"),
            protocolVersion = json.getInt("protocol_version"),
            relay = json.optNullableRelay("relay"),
        )
    }
}

data class LibraryQuery(
    val since: Long? = null,
    val rootId: String? = null,
    val folder: String? = null,
    val q: String? = null,
    val favorite: Boolean? = null,
    val sort: String? = null,
    val limit: Int? = null,
    val offset: Int? = null,
)

data class LibrarySyncResponse(
    val serverTime: Long,
    val roots: List<MediaRoot>,
    val videos: List<VideoRecord>,
    val totalMatching: Long,
    val relay: RelayConfig? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("server_time", serverTime)
        .put("roots", JSONArray(roots.map { it.toJson() }))
        .put("videos", JSONArray(videos.map { it.toJson() }))
        .put("total_matching", totalMatching)
        .putNullable("relay", relay?.toJson())

    companion object {
        fun fromJson(json: JSONObject): LibrarySyncResponse {
            val rootsArr = json.getJSONArray("roots")
            val videosArr = json.getJSONArray("videos")
            return LibrarySyncResponse(
                serverTime = json.getLong("server_time"),
                roots = List(rootsArr.length()) { i -> MediaRoot.fromJson(rootsArr.getJSONObject(i)) },
                videos = List(videosArr.length()) { i -> VideoRecord.fromJson(videosArr.getJSONObject(i)) },
                totalMatching = json.getLong("total_matching"),
                relay = json.optNullableRelay("relay"),
            )
        }
    }
}

data class FolderSummary(
    val rootId: String,
    val folder: String,
    val videoCount: Long,
    val totalBytes: Long,
    val online: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("root_id", rootId)
        .put("folder", folder)
        .put("video_count", videoCount)
        .put("total_bytes", totalBytes)
        .put("online", online)

    companion object {
        fun fromJson(json: JSONObject): FolderSummary = FolderSummary(
            rootId = json.getString("root_id"),
            folder = json.getString("folder"),
            videoCount = json.getLong("video_count"),
            totalBytes = json.getLong("total_bytes"),
            online = json.getBoolean("online"),
        )
    }
}

data class UpdateVideoStateRequest(
    val favorite: Boolean? = null,
    val resumeMs: Long? = null,
    val lastPlayedAt: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .putNullable("favorite", favorite)
        .putNullable("resume_ms", resumeMs)
        .putNullable("last_played_at", lastPlayedAt)

    companion object {
        fun fromJson(json: JSONObject): UpdateVideoStateRequest = UpdateVideoStateRequest(
            favorite = json.optNullableBoolean("favorite"),
            resumeMs = json.optNullableLong("resume_ms"),
            lastPlayedAt = json.optNullableLong("last_played_at"),
        )
    }
}

data class ArchiveFileFingerprint(
    val fileName: String,
    val fileSize: Long,
    val sha256Hex: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("file_name", fileName)
        .put("file_size", fileSize)
        .put("sha256_hex", sha256Hex)

    companion object {
        fun fromJson(json: JSONObject): ArchiveFileFingerprint = ArchiveFileFingerprint(
            fileName = json.getString("file_name"),
            fileSize = json.getLong("file_size"),
            sha256Hex = json.getString("sha256_hex"),
        )
    }
}

data class ArchiveCheckRequest(
    val rootId: String,
    val files: List<ArchiveFileFingerprint>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("root_id", rootId)
        .put("files", JSONArray(files.map { it.toJson() }))

    companion object {
        fun fromJson(json: JSONObject): ArchiveCheckRequest {
            val filesArr = json.getJSONArray("files")
            return ArchiveCheckRequest(
                rootId = json.getString("root_id"),
                files = List(filesArr.length()) { i -> ArchiveFileFingerprint.fromJson(filesArr.getJSONObject(i)) },
            )
        }
    }
}

data class ArchiveCheckResult(
    val fileName: String,
    val sha256Hex: String,
    val alreadyArchived: Boolean,
    val existingVideoId: String?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("file_name", fileName)
        .put("sha256_hex", sha256Hex)
        .put("already_archived", alreadyArchived)
        .putNullable("existing_video_id", existingVideoId)

    companion object {
        fun fromJson(json: JSONObject): ArchiveCheckResult = ArchiveCheckResult(
            fileName = json.getString("file_name"),
            sha256Hex = json.getString("sha256_hex"),
            alreadyArchived = json.getBoolean("already_archived"),
            existingVideoId = json.optNullableString("existing_video_id"),
        )
    }
}

data class ArchiveCheckResponse(
    val results: List<ArchiveCheckResult>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("results", JSONArray(results.map { it.toJson() }))

    companion object {
        fun fromJson(json: JSONObject): ArchiveCheckResponse {
            val arr = json.getJSONArray("results")
            return ArchiveCheckResponse(
                results = List(arr.length()) { i -> ArchiveCheckResult.fromJson(arr.getJSONObject(i)) },
            )
        }
    }
}

data class ArchiveUploadResponse(
    val verified: Boolean,
    val bytesWritten: Long,
    val sha256Hex: String,
    val rootId: String,
    val destRelPath: String,
    val videoId: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("verified", verified)
        .put("bytes_written", bytesWritten)
        .put("sha256_hex", sha256Hex)
        .put("root_id", rootId)
        .put("dest_rel_path", destRelPath)
        .put("video_id", videoId)

    companion object {
        fun fromJson(json: JSONObject): ArchiveUploadResponse = ArchiveUploadResponse(
            verified = json.getBoolean("verified"),
            bytesWritten = json.getLong("bytes_written"),
            sha256Hex = json.getString("sha256_hex"),
            rootId = json.getString("root_id"),
            destRelPath = json.getString("dest_rel_path"),
            videoId = json.getString("video_id"),
        )
    }
}

data class ApiErrorBody(
    val error: String,
    val code: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("error", error)
        .put("code", code)

    companion object {
        fun fromJson(json: JSONObject): ApiErrorBody = ApiErrorBody(
            error = json.optString("error", "unknown error"),
            code = json.optString("code", "unknown"),
        )
    }
}

data class StreamTicketResponse(
    val ticket: String,
    val expiresAt: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ticket", ticket)
        .put("expires_at", expiresAt)

    companion object {
        fun fromJson(json: JSONObject): StreamTicketResponse = StreamTicketResponse(
            ticket = json.getString("ticket"),
            expiresAt = json.optNullableLong("expires_at") ?: 0L,
        )
    }
}

data class PairedHost(
    val hostId: String,
    val hostName: String,
    val address: String,
    val port: Int = DEFAULT_HTTPS_PORT,
    val certFingerprintSha256: String,
    val bearerToken: String,
    val deviceId: String,
    val directWifiAddress: String? = null,
    val manualAddress: String? = null,
    val awayAddress: String? = null,
    val awayPort: Int = DEFAULT_HTTPS_PORT,
    val relay: RelayConfig? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("host_id", hostId)
        .put("host_name", hostName)
        .put("address", address)
        .put("port", port)
        .put("cert_fingerprint_sha256", certFingerprintSha256)
        .put("bearer_token", bearerToken)
        .put("device_id", deviceId)
        .putNullable("direct_wifi_address", directWifiAddress)
        .putNullable("manual_address", manualAddress)
        .putNullable("away_address", awayAddress)
        .put("away_port", awayPort)
        .putNullable("relay", relay?.toJson())

    companion object {
        fun fromJson(json: JSONObject): PairedHost = PairedHost(
            hostId = json.getString("host_id"),
            hostName = json.getString("host_name"),
            address = json.getString("address"),
            port = json.getInt("port"),
            certFingerprintSha256 = json.getString("cert_fingerprint_sha256"),
            bearerToken = json.getString("bearer_token"),
            deviceId = json.getString("device_id"),
            directWifiAddress = json.optNullableString("direct_wifi_address"),
            manualAddress = json.optNullableString("manual_address"),
            awayAddress = json.optNullableString("away_address"),
            awayPort = json.optNullableInt("away_port") ?: DEFAULT_HTTPS_PORT,
            relay = json.optNullableRelay("relay"),
        )
    }
}

private fun JSONObject.putNullable(key: String, value: Any?): JSONObject =
    put(key, value ?: JSONObject.NULL)

private fun JSONObject.optNullableString(key: String): String? =
    if (!has(key) || isNull(key)) null else getString(key)

private fun JSONObject.optNullableLong(key: String): Long? =
    if (!has(key) || isNull(key)) null else getLong(key)

private fun JSONObject.optNullableInt(key: String): Int? =
    if (!has(key) || isNull(key)) null else getInt(key)

private fun JSONObject.optNullableBoolean(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else getBoolean(key)

private fun JSONObject.optNullableRelay(key: String): RelayConfig? =
    if (!has(key) || isNull(key)) null else RelayConfig.fromJson(getJSONObject(key))
