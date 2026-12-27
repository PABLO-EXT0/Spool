package dev.pabloext0.spool.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.pabloext0.spool.link.DEFAULT_HTTPS_PORT
import dev.pabloext0.spool.link.MediaRoot
import dev.pabloext0.spool.link.PairedHost
import dev.pabloext0.spool.link.RelayConfig
import dev.pabloext0.spool.link.VideoAvailability
import dev.pabloext0.spool.link.VideoRecord
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "hosts")
data class HostEntity(
    @PrimaryKey val hostId: String,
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
    val relayHost: String? = null,
    val relayPort: Int? = null,
    val relayPhoneKey: String? = null,
    val lastSyncedAt: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun toModel(): PairedHost = PairedHost(
        hostId = hostId,
        hostName = hostName,
        address = address,
        port = port,
        certFingerprintSha256 = certFingerprintSha256,
        bearerToken = bearerToken,
        deviceId = deviceId,
        directWifiAddress = directWifiAddress,
        manualAddress = manualAddress,
        awayAddress = awayAddress,
        awayPort = awayPort,
        relay = if (relayHost != null && relayPort != null && relayPhoneKey != null) {
            RelayConfig.of(relayHost, relayPort, relayPhoneKey)
        } else {
            null
        },
    )

    companion object {
        fun fromModel(host: PairedHost, lastSyncedAt: Long = 0L): HostEntity = HostEntity(
            hostId = host.hostId,
            hostName = host.hostName,
            address = host.address,
            port = host.port,
            certFingerprintSha256 = host.certFingerprintSha256,
            bearerToken = host.bearerToken,
            deviceId = host.deviceId,
            directWifiAddress = host.directWifiAddress,
            manualAddress = host.manualAddress,
            awayAddress = host.awayAddress,
            awayPort = host.awayPort,
            relayHost = host.relay?.host,
            relayPort = host.relay?.port,
            relayPhoneKey = host.relay?.phoneKey,
            lastSyncedAt = lastSyncedAt,
            updatedAt = System.currentTimeMillis(),
        )
    }
}

@Entity(
    tableName = "media_roots",
    indices = [Index("hostId")],
)
data class MediaRootEntity(
    @PrimaryKey val rowKey: String,
    val hostId: String,
    val rootId: String,
    val path: String,
    val label: String,
    val volumeId: String?,
    val online: Boolean,
    val videoCount: Long,
    val totalBytes: Long,
    val lastScanAt: Long?,
    val createdAt: Long,
) {
    fun toModel(): MediaRoot = MediaRoot(
        id = rootId,
        path = path,
        label = label,
        volumeId = volumeId,
        online = online,
        videoCount = videoCount,
        totalBytes = totalBytes,
        lastScanAt = lastScanAt,
        createdAt = createdAt,
    )

    companion object {
        fun keyFor(hostId: String, rootId: String): String = "$hostId::$rootId"

        fun fromModel(hostId: String, root: MediaRoot): MediaRootEntity = MediaRootEntity(
            rowKey = keyFor(hostId, root.id),
            hostId = hostId,
            rootId = root.id,
            path = root.path,
            label = root.label,
            volumeId = root.volumeId,
            online = root.online,
            videoCount = root.videoCount,
            totalBytes = root.totalBytes,
            lastScanAt = root.lastScanAt,
            createdAt = root.createdAt,
        )
    }
}

@Entity(
    tableName = "videos",
    indices = [
        Index("hostId"),
        Index(value = ["hostId", "videoId"], unique = true),
        Index(value = ["hostId", "folder"]),
        Index(value = ["hostId", "addedAt"]),
    ],
)
data class VideoEntity(
    @PrimaryKey val rowKey: String,
    val hostId: String,
    val videoId: String,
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
    val availability: String,
    val addedAt: Long,
    val updatedAt: Long,
) {
    fun availabilityEnum(): VideoAvailability = VideoAvailability.fromWire(availability)

    companion object {
        fun keyFor(hostId: String, videoId: String): String = "$hostId::$videoId"

        fun fromModel(hostId: String, record: VideoRecord): VideoEntity = VideoEntity(
            rowKey = keyFor(hostId, record.id),
            hostId = hostId,
            videoId = record.id,
            rootId = record.rootId,
            relPath = record.relPath,
            folder = record.folder,
            title = record.title,
            fileName = record.fileName,
            fileSize = record.fileSize,
            mtimeSecs = record.mtimeSecs,
            durationMs = record.durationMs,
            width = record.width,
            height = record.height,
            container = record.container,
            videoCodec = record.videoCodec,
            audioCodec = record.audioCodec,
            needsRemux = record.needsRemux,
            thumbReady = record.thumbReady,
            favorite = record.favorite,
            resumeMs = record.resumeMs,
            lastPlayedAt = record.lastPlayedAt,
            availability = record.availability.wireValue,
            addedAt = record.addedAt,
            updatedAt = record.updatedAt,
        )
    }
}

@Fts4(contentEntity = VideoEntity::class)
@Entity(tableName = "videos_fts")
data class VideoFtsEntity(
    val title: String,
    val folder: String,
    val fileName: String,
)

@Entity(
    tableName = "cache_entries",
    indices = [Index("hostId")],
)
data class CacheEntryEntity(
    @PrimaryKey val rowKey: String,
    val hostId: String,
    val videoId: String,
    val filePath: String,
    val sizeBytes: Long,
    val lastAccessedMs: Long,
    val pinned: Boolean,
    val exportedMediaUri: String? = null,
)

@Entity(tableName = "app_prefs")
data class AppPrefEntity(
    @PrimaryKey val key: String,
    val value: String,
)

@Dao
interface HostDao {
    @Query("SELECT * FROM hosts ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<HostEntity>>

    @Query("SELECT * FROM hosts ORDER BY updatedAt DESC")
    suspend fun getAll(): List<HostEntity>

    @Query("SELECT * FROM hosts WHERE hostId = :hostId LIMIT 1")
    suspend fun getById(hostId: String): HostEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(host: HostEntity)

    @Query("UPDATE hosts SET lastSyncedAt = :timestamp, updatedAt = :updatedAt WHERE hostId = :hostId")
    suspend fun updateLastSynced(hostId: String, timestamp: Long, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE hosts SET address = :address, port = :port, updatedAt = :updatedAt WHERE hostId = :hostId")
    suspend fun updateEndpoint(hostId: String, address: String, port: Int, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE hosts SET awayAddress = :awayAddress, awayPort = :awayPort, updatedAt = :now WHERE hostId = :hostId")
    suspend fun updateAwayEndpoint(
        hostId: String,
        awayAddress: String?,
        awayPort: Int,
        now: Long = System.currentTimeMillis(),
    )

    @Query("UPDATE hosts SET relayHost = :relayHost, relayPort = :relayPort, relayPhoneKey = :relayPhoneKey, updatedAt = :now WHERE hostId = :hostId")
    suspend fun updateRelayConfig(
        hostId: String,
        relayHost: String?,
        relayPort: Int?,
        relayPhoneKey: String?,
        now: Long = System.currentTimeMillis(),
    )

    @Query("DELETE FROM hosts WHERE hostId = :hostId")
    suspend fun deleteById(hostId: String)
}

@Dao
interface MediaRootDao {
    @Query("SELECT * FROM media_roots WHERE hostId = :hostId ORDER BY label ASC")
    fun observeForHost(hostId: String): Flow<List<MediaRootEntity>>

    @Query("SELECT * FROM media_roots WHERE hostId = :hostId ORDER BY label ASC")
    suspend fun getForHost(hostId: String): List<MediaRootEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(roots: List<MediaRootEntity>)

    @Query("DELETE FROM media_roots WHERE hostId = :hostId")
    suspend fun deleteForHost(hostId: String)

    @Transaction
    suspend fun replaceForHost(hostId: String, roots: List<MediaRootEntity>) {
        deleteForHost(hostId)
        if (roots.isNotEmpty()) upsertAll(roots)
    }
}

@Dao
interface VideoDao {
    @Query("SELECT * FROM videos WHERE hostId = :hostId ORDER BY addedAt DESC")
    fun observeForHost(hostId: String): Flow<List<VideoEntity>>

    @Query("SELECT * FROM videos WHERE hostId = :hostId ORDER BY addedAt DESC")
    suspend fun getForHost(hostId: String): List<VideoEntity>

    @Query("SELECT * FROM videos WHERE hostId = :hostId AND videoId = :videoId LIMIT 1")
    suspend fun getById(hostId: String, videoId: String): VideoEntity?

    @Query(
        """
        SELECT v.* FROM videos v
        JOIN videos_fts f ON v.rowid = f.rowid
        WHERE v.hostId = :hostId AND videos_fts MATCH :ftsQuery
        ORDER BY v.addedAt DESC
        """
    )
    suspend fun searchFts(hostId: String, ftsQuery: String): List<VideoEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(videos: List<VideoEntity>)

    @Query("UPDATE videos SET favorite = :favorite WHERE hostId = :hostId AND videoId = :videoId")
    suspend fun updateFavorite(hostId: String, videoId: String, favorite: Boolean)

    @Query("UPDATE videos SET resumeMs = :resumeMs, lastPlayedAt = :lastPlayedAt WHERE hostId = :hostId AND videoId = :videoId")
    suspend fun updateResume(hostId: String, videoId: String, resumeMs: Long, lastPlayedAt: Long)

    @Query("DELETE FROM videos WHERE hostId = :hostId")
    suspend fun deleteForHost(hostId: String)

    @Query("DELETE FROM videos WHERE rowKey IN (:rowKeys)")
    suspend fun deleteByRowKeys(rowKeys: List<String>)

    @Query("DELETE FROM videos WHERE hostId = :hostId AND availability = 'missing'")
    suspend fun deleteMissingForHost(hostId: String)

    @Query("DELETE FROM videos WHERE availability = 'missing'")
    suspend fun deleteAllMissing()
}

@Dao
interface CacheDao {
    @Query("SELECT * FROM cache_entries WHERE hostId = :hostId")
    fun observeForHost(hostId: String): Flow<List<CacheEntryEntity>>

    @Query("SELECT * FROM cache_entries")
    suspend fun getAll(): List<CacheEntryEntity>

    @Query("SELECT * FROM cache_entries WHERE hostId = :hostId AND videoId = :videoId LIMIT 1")
    suspend fun get(hostId: String, videoId: String): CacheEntryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: CacheEntryEntity)

    @Query("UPDATE cache_entries SET lastAccessedMs = :lastAccessedMs WHERE rowKey = :rowKey")
    suspend fun touch(rowKey: String, lastAccessedMs: Long)

    @Query("UPDATE cache_entries SET pinned = :pinned WHERE rowKey = :rowKey")
    suspend fun setPinned(rowKey: String, pinned: Boolean)

    @Query("UPDATE cache_entries SET exportedMediaUri = :uri WHERE rowKey = :rowKey")
    suspend fun updateExportedMediaUri(rowKey: String, uri: String?)

    @Query("DELETE FROM cache_entries WHERE rowKey = :rowKey")
    suspend fun deleteByKey(rowKey: String)

    @Query("DELETE FROM cache_entries WHERE hostId = :hostId")
    suspend fun deleteForHost(hostId: String)
}

@Dao
interface AppPrefDao {
    @Query("SELECT value FROM app_prefs WHERE `key` = :key LIMIT 1")
    suspend fun get(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(pref: AppPrefEntity)
}

@Database(
    entities = [
        HostEntity::class,
        MediaRootEntity::class,
        VideoEntity::class,
        VideoFtsEntity::class,
        CacheEntryEntity::class,
        AppPrefEntity::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class SpoolDatabase : RoomDatabase() {
    abstract fun hostDao(): HostDao
    abstract fun mediaRootDao(): MediaRootDao
    abstract fun videoDao(): VideoDao
    abstract fun cacheDao(): CacheDao
    abstract fun appPrefDao(): AppPrefDao

    @Transaction
    suspend fun applySyncDelta(
        hostId: String,
        roots: List<MediaRootEntity>,
        videos: List<VideoEntity>,
        serverTime: Long,
    ) {
        mediaRootDao().replaceForHost(hostId, roots)
        if (videos.isNotEmpty()) {
            val (missing, present) = videos.partition { it.availabilityEnum() == VideoAvailability.MISSING }
            if (present.isNotEmpty()) {
                videoDao().upsertAll(present)
            }
            if (missing.isNotEmpty()) {
                missing.map { it.rowKey }.chunked(500).forEach { chunk ->
                    videoDao().deleteByRowKeys(chunk)
                }
            }
        }
        videoDao().deleteMissingForHost(hostId)
        hostDao().updateLastSynced(hostId, serverTime)
    }

    @Transaction
    suspend fun deleteHostCascade(hostId: String) {
        hostDao().deleteById(hostId)
        mediaRootDao().deleteForHost(hostId)
        videoDao().deleteForHost(hostId)
        cacheDao().deleteForHost(hostId)
    }

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE hosts ADD COLUMN awayAddress TEXT")
                db.execSQL("ALTER TABLE hosts ADD COLUMN awayPort INTEGER NOT NULL DEFAULT $DEFAULT_HTTPS_PORT")
                db.execSQL("ALTER TABLE cache_entries ADD COLUMN exportedMediaUri TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE hosts ADD COLUMN relayHost TEXT")
                db.execSQL("ALTER TABLE hosts ADD COLUMN relayPort INTEGER")
                db.execSQL("ALTER TABLE hosts ADD COLUMN relayPhoneKey TEXT")
            }
        }

        @Volatile
        private var instance: SpoolDatabase? = null

        fun getInstance(context: Context): SpoolDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    SpoolDatabase::class.java,
                    "spool.db",
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
