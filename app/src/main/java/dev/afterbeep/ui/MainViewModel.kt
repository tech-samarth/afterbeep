package dev.afterbeep.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.afterbeep.AfterbeepApp
import dev.afterbeep.audio.AudioTranscoder
import dev.afterbeep.audio.GreetingManager
import dev.afterbeep.audio.Player
import dev.afterbeep.audio.Wav
import dev.afterbeep.data.AppSettings
import dev.afterbeep.data.ContactGreeting
import dev.afterbeep.data.Voicemail
import dev.afterbeep.engine.AutoStartWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AfterbeepApp
    val repo = app.repository
    val engine = app.engine
    val player = Player()
    val greeting = GreetingManager(app) { repo.greetingFile }

    val messages: StateFlow<List<Voicemail>> = repo.messages
    val settings: StateFlow<AppSettings> = repo.settings.state
    val engineStatus = engine.status
    val pairing = engine.pairing
    val busy = engine.busy
    val lastError = engine.lastError

    private val _greetingInfo = MutableStateFlow(GreetingInfo())
    val greetingInfo: StateFlow<GreetingInfo> = _greetingInfo.asStateFlow()

    val contactGreetings: StateFlow<List<ContactGreeting>> = repo.contactGreetings.state
    private val _contactGreetingInfo = MutableStateFlow<Map<String, GreetingInfo>>(emptyMap())
    val contactGreetingInfo: StateFlow<Map<String, GreetingInfo>> = _contactGreetingInfo.asStateFlow()

    private val _waves = MutableStateFlow<Map<String, FloatArray>>(emptyMap())
    val waves: StateFlow<Map<String, FloatArray>> = _waves.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    init {
        viewModelScope.launch { while (isActive) { repo.refresh(); delay(3000) } }
        // A message counts as listened once ~90% of it has played (or it ran to the end).
        viewModelScope.launch {
            player.state.collect { s ->
                val id = s.key ?: return@collect
                if (id == "greeting" || s.durationMs <= 0) return@collect
                if (s.positionMs >= s.durationMs * 0.9 || s.durationMs - s.positionMs < 1500) {
                    if (repo.messages.value.any { it.id == id && it.unread }) {
                        repo.markRead(id)
                        app.getSystemService(android.app.NotificationManager::class.java).cancel(id.hashCode())
                    }
                }
            }
        }
        reloadGreeting()
        repo.contactGreetings.state.value.forEach { reloadContactGreeting(it.digits) }
        AutoStartWorker.schedule(app)
    }

    fun loadWave(vm: Voicemail) {
        if (_waves.value.containsKey(vm.id)) return
        viewModelScope.launch { _waves.value = _waves.value + (vm.id to repo.waveform(vm.file)) }
    }

    fun play(vm: Voicemail) = player.toggle(vm.id, vm.file)

    fun setUnread(vm: Voicemail, unread: Boolean) {
        if (unread) repo.markUnread(vm.id) else repo.markRead(vm.id)
        _toast.value = if (unread) "Marked as unread" else "Marked as listened"
    }

    fun archive(vm: Voicemail, archived: Boolean) {
        if (player.state.value.key == vm.id) player.release()
        repo.setArchived(vm.id, archived)
        _toast.value = if (archived) "Archived" else "Moved to inbox"
    }

    fun delete(vm: Voicemail) {
        if (player.state.value.key == vm.id) player.release()
        repo.delete(vm.id)
        _toast.value = "Deleted"
    }

    fun callBack(vm: Voicemail) {
        if (vm.number.isBlank()) return
        app.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${vm.number}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun consumeToast() { _toast.value = null }

    // ---- settings
    fun updateSettings(block: (AppSettings) -> AppSettings) {
        repo.settings.update(block)
        engine.syncConfig()
    }

    // ---- greeting
    fun reloadGreeting() {
        viewModelScope.launch {
            val f = repo.greetingFile
            _greetingInfo.value = if (f.exists()) GreetingInfo(true, Wav.durationMs(f), repo.waveform(f, 64), f.lastModified())
            else GreetingInfo()
        }
    }

    fun recordGreeting() {
        player.release()
        viewModelScope.launch {
            val ok = greeting.record()
            _toast.value = if (ok) "Greeting saved" else "Too short — try again"
            invalidateGreetingWave(); reloadGreeting()
        }
    }

    fun stopRecording() = greeting.stop()

    fun generateGreeting(text: String) {
        player.release()
        updateSettings { it.copy(greetingText = text) }
        viewModelScope.launch {
            _greetingInfo.value = _greetingInfo.value.copy(generating = true)
            val ok = greeting.synthesize(text)
            _toast.value = if (ok) "Greeting created" else "Text-to-speech failed"
            invalidateGreetingWave(); reloadGreeting()
        }
    }

    private fun invalidateGreetingWave() = repo.forgetWaveform(repo.greetingFile)

    fun playGreeting() = player.toggle("greeting", repo.greetingFile)

    /** Lets the default greeting itself be a chosen audio file, same as a contact's. */
    fun uploadGreeting(uri: Uri) {
        player.release()
        viewModelScope.launch {
            _greetingInfo.value = _greetingInfo.value.copy(generating = true)
            val ok = AudioTranscoder.transcode(app, uri, repo.greetingFile)
            _toast.value = if (ok) "Greeting uploaded" else "Couldn't read that audio file"
            invalidateGreetingWave(); reloadGreeting()
        }
    }

    // ---- per-contact greetings

    fun addContactGreeting(number: String, name: String?) {
        repo.contactGreetings.upsert(number, name)
        engine.syncConfig()
    }

    fun reloadContactGreeting(digits: String) {
        viewModelScope.launch {
            val f = repo.contactGreetings.file(digits)
            _contactGreetingInfo.value = _contactGreetingInfo.value + (digits to
                if (f.exists()) GreetingInfo(true, Wav.durationMs(f), repo.waveform(f, 64), f.lastModified()) else GreetingInfo())
        }
    }

    fun recordContactGreeting(digits: String) {
        player.release()
        viewModelScope.launch {
            val ok = greeting.record(target = repo.contactGreetings.file(digits))
            _toast.value = if (ok) "Greeting saved" else "Too short — try again"
            if (ok) engine.syncConfig()
            repo.forgetWaveform(repo.contactGreetings.file(digits))
            reloadContactGreeting(digits)
        }
    }

    fun uploadContactGreeting(digits: String, uri: Uri) {
        player.release()
        viewModelScope.launch {
            _contactGreetingInfo.value = _contactGreetingInfo.value +
                (digits to (_contactGreetingInfo.value[digits] ?: GreetingInfo()).copy(generating = true))
            val ok = AudioTranscoder.transcode(app, uri, repo.contactGreetings.file(digits))
            _toast.value = if (ok) "Greeting uploaded" else "Couldn't read that audio file"
            if (ok) engine.syncConfig()
            repo.forgetWaveform(repo.contactGreetings.file(digits))
            reloadContactGreeting(digits)
        }
    }

    fun removeContactGreeting(digits: String) {
        if (player.state.value.key == "contact:$digits") player.release()
        repo.contactGreetings.remove(digits)
        engine.syncConfig()
        _contactGreetingInfo.value = _contactGreetingInfo.value - digits
        _toast.value = "Removed"
    }

    fun playContactGreeting(digits: String) = player.toggle("contact:$digits", repo.contactGreetings.file(digits))

    override fun onCleared() { player.release() }
}

data class GreetingInfo(
    val exists: Boolean = false,
    val durationMs: Long = 0,
    val wave: FloatArray = FloatArray(0),
    val modified: Long = 0,
    val generating: Boolean = false,
)
