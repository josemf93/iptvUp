package com.iptvup.app.data.sync

import com.iptvup.app.core.diag.DiagLog
import com.iptvup.app.core.settings.SettingsStore
import com.iptvup.app.data.local.ChannelDao
import com.iptvup.app.data.repository.HiddenRepository
import com.iptvup.app.data.repository.PlaylistRepository
import com.iptvup.app.data.repository.ProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val REFRESH_TICK_MS = 60_000L
private const val EPG_MAX_AGE_MS = 24 * 60 * 60 * 1000L

sealed interface SyncState {
    data object Idle : SyncState
    data class Running(
        val profileId: String,
        val status: String,
        val epgOnly: Boolean = false
    ) : SyncState
    data class Success(val profileId: String, val syncedAt: Long) : SyncState
    data class Error(val profileId: String, val message: String) : SyncState
}

@Singleton
class SyncManager @Inject constructor(
    private val profileRepository: ProfileRepository,
    private val playlistRepository: PlaylistRepository,
    private val hiddenRepository: HiddenRepository,
    private val channelDao: ChannelDao,
    private val settings: SettingsStore
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private var job: Job? = null
    private var activeProfileId: String? = null

    /** Actualiza canales; la EPG solo si toca (una vez al día). */
    fun sync(profileId: String) = startSync(profileId, onlyIfEmpty = false, epgOnly = false)

    fun syncIfEmpty(profileId: String) = startSync(profileId, onlyIfEmpty = true, epgOnly = false)

    /** Descarga la EPG ahora, sin tocar los canales. */
    fun refreshEpg(profileId: String) = startSync(profileId, onlyIfEmpty = false, epgOnly = true)

    /**
     * Al abrir la app o volver a ella (y cada hora mientras está abierta): si no hay canales los
     * descarga, y si hay canales refresca la EPG solo cuando tenga más de 24 h. Si no toca, no hace nada.
     */
    fun checkOnOpen(profileId: String) = startSync(profileId, onlyIfEmpty = false, epgOnly = false, openCheck = true)

    private fun startSync(
        profileId: String,
        onlyIfEmpty: Boolean,
        epgOnly: Boolean,
        openCheck: Boolean = false
    ) {
        if (job?.isActive == true && activeProfileId == profileId) return

        job?.cancel()
        activeProfileId = profileId
        job = scope.launch {
            val hasChannels = channelDao.count(profileId) > 0
            if (onlyIfEmpty && hasChannels) return@launch

            val epgDue = System.currentTimeMillis() -
                settings.lastEpgSyncMs(profileId) >= EPG_MAX_AGE_MS
            val epgOnlyNow = epgOnly || (openCheck && hasChannels)
            if (openCheck && hasChannels && !epgDue) return@launch

            val profile = profileRepository.getById(profileId)
            if (profile == null) {
                _state.value = SyncState.Error(profileId, "Perfil no encontrado")
                return@launch
            }

            _state.value = SyncState.Running(profileId, "Preparando...", epgOnlyNow)
            try {
                hiddenRepository.listen(profileId)
                val credentials = profileRepository.getCredentials(profile)
                val onStatus: (String) -> Unit = { status ->
                    _state.value = SyncState.Running(profileId, status, epgOnlyNow)
                }
                val result = if (epgOnlyNow) {
                    playlistRepository.refreshEpg(profile, credentials, onStatus)
                } else {
                    playlistRepository.sync(profile, credentials, epgDue, onStatus)
                }
                result.onSuccess {
                    _state.value = SyncState.Success(profileId, System.currentTimeMillis())
                }.onFailure {
                    _state.value = SyncState.Error(
                        profileId,
                        it.message ?: "No se pudo actualizar el perfil"
                    )
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                DiagLog.logError("Error inesperado al sincronizar el perfil $profileId", exception)
                _state.value = SyncState.Error(
                    profileId,
                    exception.message ?: "No se pudo actualizar el perfil"
                )
            }
        }
    }

    /** Cancela una descarga de EPG en curso desde el icono de la interfaz. */
    fun cancel(profileId: String) {
        val running = _state.value as? SyncState.Running ?: return
        if (!running.epgOnly || running.profileId != profileId) return
        if (activeProfileId != null && activeProfileId != profileId) return
        playlistRepository.cancelSyncWork()
        job?.cancel()
        job = null
        activeProfileId = null
        _state.value = SyncState.Idle
        DiagLog.log("Sincronización cancelada por el usuario")
    }

    fun refreshTicks(profileId: String): Flow<Long> = merge(
        flow {
            while (true) {
                emit(System.currentTimeMillis())
                delay(REFRESH_TICK_MS)
            }
        },
        state
            .filter { it is SyncState.Success && it.profileId == profileId }
            .map { System.currentTimeMillis() }
    )

    fun clearError(profileId: String) {
        val current = _state.value
        if (current is SyncState.Error && current.profileId == profileId) {
            _state.value = SyncState.Idle
        }
    }
}
