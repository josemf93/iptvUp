package com.iptvup.app.data.repository

import android.content.Context
import com.iptvup.app.core.settings.SettingsStore
import com.iptvup.app.data.local.ChannelDao
import com.iptvup.app.data.local.ChannelEntity
import com.iptvup.app.data.local.EpgDao
import com.iptvup.app.data.local.EpgProgramEntity
import com.iptvup.app.data.local.ProfileDao
import com.iptvup.app.data.local.toEntity
import com.iptvup.app.data.identity.ChannelQuality
import com.iptvup.app.data.epg.SpanishEpgMatcher
import com.iptvup.app.data.model.IptvProfile
import com.iptvup.app.data.model.ProfileCredentials
import com.iptvup.app.data.model.ProfileKind
import com.iptvup.app.core.diag.DiagLog
import com.iptvup.app.data.parser.M3uParser
import com.iptvup.app.data.parser.W3uParser
import com.iptvup.app.data.parser.XmltvParser
import com.iptvup.app.data.remote.XtreamClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import javax.inject.Inject
import javax.inject.Singleton

private const val FALLBACK_PREFIX = "es:"

@Singleton
class PlaylistRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val channelDao: ChannelDao,
    private val epgDao: EpgDao,
    private val profileDao: ProfileDao,
    private val m3uParser: M3uParser,
    private val w3uParser: W3uParser,
    private val xmltvParser: XmltvParser,
    private val xtreamClient: XtreamClient,
    private val okHttp: OkHttpClient,
    private val settings: SettingsStore
) {

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var activeDownload: okhttp3.Call? = null

    /** Cancela la descarga/lectura en curso. La comprobación es cooperativa entre lotes. */
    fun cancelSyncWork() {
        cancelRequested = true
        activeDownload?.cancel()
    }

    private fun checkCancelled() {
        if (cancelRequested) throw CancellationException("Sincronización cancelada")
    }

    /**
     * Actualiza canales. La EPG solo se descarga si [epgDue] es true
     * (una vez al día o si nunca se ha descargado).
     */
    suspend fun sync(
        profile: IptvProfile,
        credentials: ProfileCredentials,
        epgDue: Boolean,
        onStatus: (String) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        cancelRequested = false
        try {
            checkCancelled()
            DiagLog.log("Sincronizando '${profile.name}' (${profile.kind.wire})")
            onStatus("Actualizando todos los canales...")
            val discoveredEpg = when (profile.kind) {
                ProfileKind.M3U -> syncM3u(profile, credentials, onStatus)
                ProfileKind.XTREAM -> syncXtream(profile, credentials, onStatus)
            }
            if (epgDue) {
                syncEpgFor(profile, credentials, discoveredEpg, onStatus)
            } else {
                onStatus("EPG al día")
            }
            profileDao.updateLastSynced(profile.id, System.currentTimeMillis())
            onStatus("Listo")
            DiagLog.log("Sincronización de '${profile.name}' terminada")
            Result.success(Unit)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            DiagLog.logError("Error al sincronizar '${profile.name}'", exception)
            Result.failure(exception)
        }
    }

    /** Descarga solo la EPG, sin tocar los canales. */
    suspend fun refreshEpg(
        profile: IptvProfile,
        credentials: ProfileCredentials,
        onStatus: (String) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        cancelRequested = false
        try {
            checkCancelled()
            syncEpgFor(profile, credentials, null, onStatus)
            onStatus("EPG actualizada")
            Result.success(Unit)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            DiagLog.logError("Error al actualizar la EPG de '${profile.name}'", exception)
            Result.failure(exception)
        }
    }

    private suspend fun syncEpgFor(
        profile: IptvProfile,
        credentials: ProfileCredentials,
        discoveredEpg: String?,
        onStatus: (String) -> Unit
    ) {
        checkCancelled()
        val epgUrl = profile.epgUrl?.takeIf { it.isNotBlank() }
            ?: credentials.epgUrl?.takeIf { it.isNotBlank() }
            ?: discoveredEpg?.takeIf { it.isNotBlank() }
            ?: if (profile.kind == ProfileKind.XTREAM) {
                xtreamClient.epgUrl(credentials)
            } else {
                null
            }

        if (epgUrl != null) {
            if (!discoveredEpg.isNullOrBlank()) {
                profileDao.updateEpgUrl(profile.id, discoveredEpg)
            }
            epgDao.deleteByProfile(profile.id)
            try {
                syncEpg(profile, epgUrl, onStatus)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                DiagLog.logError("EPG del proveedor no disponible", exception)
                onStatus("EPG no disponible: ${exception.message ?: "error"}")
            }
        } else {
            epgDao.deleteByProfile(profile.id)
            onStatus("Sin URL de EPG del proveedor")
        }

        try {
            syncSpanishFallbackEpg(profile, onStatus)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            DiagLog.logError("EPG española de respaldo no disponible", exception)
            onStatus("EPG española no disponible: ${exception.message ?: "error"}")
        }

        // Se marca aunque falle el proveedor para no reintentar en cada entrada; el refresco manual sigue disponible.
        settings.setLastEpgSync(profile.id, System.currentTimeMillis())
    }

    private suspend fun syncM3u(
        profile: IptvProfile,
        credentials: ProfileCredentials,
        onStatus: (String) -> Unit
    ): String? {
        checkCancelled()
        val url = credentials.m3uUrl?.takeIf { it.isNotBlank() }
            ?: error("Falta la URL de la lista M3U")
        onStatus("Descargando lista M3U...")
        val file = downloadToCache(url, "m3u_${profile.id}_")
        if (looksLikeW3u(file)) {
            return try {
                syncW3u(profile, url, file, onStatus)
            } finally {
                file.delete()
            }
        }
        return try {
            if (file.length() == 0L) error("La lista M3U está vacía")
            val fallback = fallbackMap(profile.id)
            channelDao.deleteByProfile(profile.id)
            var count = 0
            val batch = ArrayList<ChannelEntity>(500)
            var epgUrl: String? = null
            maybeGzip(file.inputStream()).bufferedReader().use { reader ->
                val result = m3uParser.parse(reader) { parsed ->
                    checkCancelled()
                    if (ChannelQuality.isJunkChannel(parsed.name)) return@parse
                    batch += withFallbackEpg(parsed.toEntity(profile.id), fallback)
                    count++
                    if (batch.size >= 500) {
                        channelDao.upsertAll(batch)
                        batch.clear()
                        onStatus("Canales: $count")
                    }
                }
                epgUrl = result.epgUrl
            }
            if (batch.isNotEmpty()) channelDao.upsertAll(batch)
            onStatus("$count canales")
            epgUrl
        } finally {
            file.delete()
        }
    }

    private fun looksLikeW3u(file: File): Boolean =
        maybeGzip(file.inputStream()).bufferedReader().use { reader ->
            val buffer = CharArray(256)
            val read = reader.read(buffer)
            read > 0 && w3uParser.isW3u(String(buffer, 0, read))
        }

    /** Lee un W3U (índice JSON) siguiendo sus sub-listas. Devuelve null: no trae EPG propia. */
    private suspend fun syncW3u(
        profile: IptvProfile,
        url: String,
        file: File,
        onStatus: (String) -> Unit
    ): String? {
        checkCancelled()
        onStatus("Leyendo lista W3U...")
        val text = maybeGzip(file.inputStream()).bufferedReader().use { it.readText() }
        val fallback = fallbackMap(profile.id)
        channelDao.deleteByProfile(profile.id)
        val batch = ArrayList<ChannelEntity>(500)
        var count = 0
        val result = w3uParser.parse(
            rootUrl = url,
            rootText = text,
            fetchText = ::fetchUrlText,
            onStatus = onStatus,
            onChannel = { parsed ->
                checkCancelled()
                batch += withFallbackEpg(parsed.toEntity(profile.id), fallback)
                count++
                if (batch.size >= 500) {
                    channelDao.upsertAll(batch)
                    batch.clear()
                    onStatus("Canales: $count")
                }
            }
        )
        if (batch.isNotEmpty()) channelDao.upsertAll(batch)
        DiagLog.log("W3U: $count canales en ${result.lists} listas (${result.failures} fallos)")
        if (count == 0) error("La lista W3U no contiene canales reproducibles")
        onStatus("$count canales")
        return null
    }

    private fun fetchUrlText(url: String): String? = try {
        okHttp.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (response.isSuccessful) response.body?.bytes()?.toString(Charsets.UTF_8) else null
        }
    } catch (exception: Exception) {
        DiagLog.logError("No se pudo leer la sub-lista W3U $url", exception)
        null
    }

    private suspend fun syncXtream(
        profile: IptvProfile,
        credentials: ProfileCredentials,
        onStatus: (String) -> Unit
    ): String? {
        if (credentials.xtreamHost.isNullOrBlank() ||
            credentials.xtreamUsername.isNullOrBlank() ||
            credentials.xtreamPassword.isNullOrBlank()
        ) {
            error("Faltan las credenciales de Xtream")
        }
        onStatus("Conectando con Xtream...")
        val categories = xtreamClient.liveCategories(credentials)
        onStatus("Descargando canales...")
        val channels = xtreamClient.liveStreams(credentials, categories)

        val fallback = fallbackMap(profile.id)
        channelDao.deleteByProfile(profile.id)
        channels.chunked(500).forEachIndexed { index, chunk ->
            channelDao.upsertAll(
                chunk.map { withFallbackEpg(it.toEntity(profile.id), fallback) }
            )
            onStatus("Canales: ${minOf((index + 1) * 500, channels.size)}")
        }
        onStatus("${channels.size} canales")
        return xtreamClient.epgUrl(credentials)
    }

    /** Guarda los emparejamientos con la EPG española para no perderlos al actualizar canales. */
    private suspend fun fallbackMap(profileId: String): Map<String, String> =
        channelDao.fallbackEpgRows(profileId).associate { it.id to it.epgChannelId }

    private fun withFallbackEpg(entity: ChannelEntity, fallback: Map<String, String>): ChannelEntity =
        if (entity.epgChannelId == null) {
            entity.copy(epgChannelId = fallback[entity.id])
        } else {
            entity
        }

    private suspend fun syncEpg(
        profile: IptvProfile,
        epgUrl: String,
        onStatus: (String) -> Unit
    ) {
        val epgIds = channelDao.visibleEpgChannelIds(profile.id).toSet()
        if (epgIds.isEmpty()) {
            onStatus("Los canales visibles no tienen id de EPG")
            return
        }
        checkCancelled()
        onStatus("Descargando EPG...")
        val now = System.currentTimeMillis()
        val from = now - 6 * 60 * 60 * 1000L
        val to = now + 7 * 24 * 60 * 60 * 1000L
        val file = downloadToCache(epgUrl, "epg_${profile.id}_")
        try {
            if (file.length() == 0L) error("El EPG está vacío")
            var count = 0
            val batch = ArrayList<EpgProgramEntity>(500)
            maybeGzip(file.inputStream()).use { input ->
                xmltvParser.parse(input, from, to, epgIds) { program ->
                    checkCancelled()
                    batch += program.toEntity(profile.id)
                    count++
                    if (batch.size >= 500) {
                        runBlocking { epgDao.upsertAll(batch) }
                        batch.clear()
                        onStatus("EPG: $count programas")
                    }
                }
            }
            if (batch.isNotEmpty()) epgDao.upsertAll(batch)
            epgDao.deleteBefore(profile.id, now - 24 * 60 * 60 * 1000L)
            onStatus("EPG: $count programas")
        } finally {
            file.delete()
        }
    }

    private suspend fun syncSpanishFallbackEpg(
        profile: IptvProfile,
        onStatus: (String) -> Unit
    ) {
        checkCancelled()
        val now = System.currentTimeMillis()
        val from = now - 6 * 60 * 60 * 1000L
        val to = now + 7 * 24 * 60 * 60 * 1000L
        val covered = epgDao.epgIdsWithPrograms(profile.id, from, to).toSet()
        val candidates = channelDao.getVisible(profile.id).filter { channel ->
            channel.epgChannelId.isNullOrBlank() || channel.epgChannelId !in covered
        }
        if (candidates.isEmpty()) return

        onStatus("Buscando EPG española de respaldo...")
        val startedAt = System.currentTimeMillis()
        val file = downloadToCache(SpanishEpgMatcher.URL, "epg_es_${profile.id}_")
        try {
            if (file.length() == 0L) error("La EPG española está vacía")
            val index = maybeGzip(file.inputStream()).use { SpanishEpgMatcher.readIndex(it) }
            val matches = candidates.mapNotNull { channel ->
                SpanishEpgMatcher.match(channel.name, index)?.let { channel to it }
            }
            if (matches.isEmpty()) return

            val wantedIds = matches.map { it.second }.toSet()
            val batch = ArrayList<EpgProgramEntity>(500)
            maybeGzip(file.inputStream()).use { input ->
                xmltvParser.parse(input, from, to, wantedIds) { program ->
                    checkCancelled()
                    val prefixed = program.copy(epgChannelId = FALLBACK_PREFIX + program.epgChannelId)
                    batch += prefixed.toEntity(profile.id)
                    if (batch.size >= 500) {
                        runBlocking { epgDao.upsertAll(batch) }
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) epgDao.upsertAll(batch)
            channelDao.linkEpgChannels(matches.map { (channel, epgId) -> channel.id to FALLBACK_PREFIX + epgId })
            DiagLog.log("EPG de respaldo: ${matches.size} canales emparejados en ${(System.currentTimeMillis() - startedAt) / 1000} s")
            onStatus("EPG española: ${matches.size} canales emparejados")
        } finally {
            file.delete()
        }
    }

    private fun downloadToCache(url: String, prefix: String): File {
        checkCancelled()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "IPTVUp/1.0")
            .build()
        val call = okHttp.newCall(request)
        activeDownload = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    error("HTTP ${response.code} al descargar la lista")
                }
                val body = response.body ?: error("Respuesta vacía")
                val file = File.createTempFile(prefix, ".tmp", context.cacheDir)
                try {
                    body.byteStream().use { input ->
                        FileOutputStream(file).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                checkCancelled()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                } catch (exception: Exception) {
                    file.delete()
                    throw exception
                }
                return file
            }
        } catch (exception: Exception) {
            if (cancelRequested) throw CancellationException("Sincronización cancelada")
            throw exception
        } finally {
            if (activeDownload === call) activeDownload = null
        }
    }

    private fun maybeGzip(raw: InputStream): InputStream {
        val buffered = BufferedInputStream(raw)
        buffered.mark(2)
        val first = buffered.read()
        val second = buffered.read()
        buffered.reset()
        return if (first == 0x1f && second == 0x8b) {
            GZIPInputStream(buffered)
        } else {
            buffered
        }
    }
}
