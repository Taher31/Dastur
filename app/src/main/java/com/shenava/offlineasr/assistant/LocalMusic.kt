package com.shenava.offlineasr.assistant

import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.Audio.Media
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Assistant-side music commands on top of [MusicService] (Media3).
 *
 * Playback is owned by the session service, so it continues in the background, shows media
 * controls on the lock screen and is unaffected when this activity stops. Only local audio
 * files from MediaStore or a user-picked document are ever played.
 */
class LocalMusic(
    private val activity: AppCompatActivity,
    private val report: (String) -> Unit,
) : DefaultLifecycleObserver {
    private data class Track(val id: Long, val uri: Uri, val title: String, val artist: String) {
        val label: String get() = if (artist.isBlank()) title else "$title — $artist"
    }

    private val appContext = activity.applicationContext
    private var controller: MediaController? = null
    private var connecting = false
    private var pending: (() -> Unit)? = null
    private var search: Job? = null
    private var picker: AlertDialog? = null

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            report("پخش این فایل ممکن نشد. آهنگ دیگری انتخاب کن.")
        }
    }

    init {
        activity.lifecycle.addObserver(this)
    }

    /** Runs [action] once the media controller is connected; the service starts on demand. */
    private fun withController(action: (MediaController) -> Unit) {
        val existing = controller
        if (existing != null) {
            action(existing)
            return
        }
        pending = { controller?.let(action) }
        if (connecting) return
        connecting = true
        val token = SessionToken(appContext, ComponentName(appContext, MusicService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        future.addListener({
            connecting = false
            val built = runCatching { future.get() }.getOrNull()
            if (built == null) {
                pending = null
                report("سرویس پخش موسیقی در دسترس نیست.")
                return@addListener
            }
            controller = built
            built.addListener(playerListener)
            pending?.invoke()
            pending = null
        }, ContextCompat.getMainExecutor(activity))
    }

    fun play(query: String) {
        cancelSearch()
        search = activity.lifecycleScope.launch {
            val matches = try {
                findMusic(query)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                return@launch report("برای جست‌وجو، دسترسی به آهنگ‌های گوشی را فعال کن.")
            } catch (_: Exception) {
                return@launch report("خواندن فهرست آهنگ‌ها ممکن نشد.")
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            when (matches.size) {
                0 -> report("آهنگی با این مشخصات روی گوشی پیدا نشد.")
                1 -> select(matches, 0)
                else -> picker = AlertDialog.Builder(activity)
                    .setTitle("کدام آهنگ؟")
                    .setItems(matches.map { it.label }.toTypedArray()) { _, i -> select(matches, i) }
                    .setNegativeButton("لغو", null)
                    .setOnDismissListener { if (picker === it) picker = null }
                    .show()
            }
        }
    }

    /** Plays a single user-picked document when library access is not granted. */
    fun playUri(uri: Uri) {
        cancelSearch()
        withController { c ->
            val item = MediaItem.Builder()
                .setUri(uri)
                .setMediaMetadata(MediaMetadata.Builder().setTitle("فایل انتخاب‌شده").build())
                .build()
            c.setMediaItem(item)
            c.prepare()
            c.play()
            report("در حال پخش فایل انتخاب‌شده")
        }
    }

    private suspend fun findMusic(query: String): List<Track> = withContext(Dispatchers.IO) {
        val separators = Regex("[^\\p{L}\\p{N}]+")
        fun key(s: String) = normalize(s).lowercase().replace(separators, " ").trim()
        val term = key(query)
        val words = term.split(' ').filter { it.isNotBlank() && it != "از" }
        val exact = mutableListOf<Track>()
        val partial = mutableListOf<Track>()
        val columns = arrayOf(Media._ID, Media.TITLE, Media.ARTIST, Media.DISPLAY_NAME, Media.ALBUM)
        activity.contentResolver.query(
            Media.EXTERNAL_CONTENT_URI, columns, "${Media.IS_MUSIC} != 0", null, Media.TITLE
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                ensureActive()
                val title = cursor.getString(1)?.takeIf { it.isNotBlank() }
                    ?: cursor.getString(3)?.substringBeforeLast('.') ?: continue
                val artist = cursor.getString(2).orEmpty().takeUnless { it == MediaStore.UNKNOWN_STRING }.orEmpty()
                val album = cursor.getString(4).orEmpty().takeUnless { it == MediaStore.UNKNOWN_STRING }.orEmpty()
                val name = key(title)
                val singer = key(artist)
                val haystack = "$name $singer ${key(album)}"
                val bucket = when {
                    term == name || term == "$name از $singer" || term == "$name $singer" -> exact
                    term.isEmpty() || (words.isNotEmpty() && words.all { it in haystack }) -> partial
                    else -> continue
                }
                val id = cursor.getLong(0)
                bucket += Track(id, ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI, id), title, artist)
            }
        } ?: error("No audio cursor")
        exact.ifEmpty { partial }
    }

    private fun select(tracks: List<Track>, position: Int) {
        val chosen = tracks[position]
        val items = tracks.map { track ->
            MediaItem.Builder()
                .setUri(track.uri)
                .setMediaId(track.id.toString())
                .setMediaMetadata(
                    MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist.ifBlank { null }).build()
                )
                .build()
        }
        withController { c ->
            c.setMediaItems(items, position, 0L)
            c.prepare()
            c.play()
            report("در حال پخش «${chosen.label}»")
        }
    }

    /** Pauses playback before the microphone opens so the music is not transcribed as a command. */
    fun beforeRecording() {
        cancelSearch()
        withController { c ->
            if (c.isPlaying) {
                c.pause()
                report("پخش موسیقی برای شنیدن فرمان متوقف شد.")
            }
        }
    }

    fun pause() {
        cancelSearch()
        withController { c ->
            when {
                c.currentMediaItem == null -> report("آهنگی در حال پخش نیست.")
                c.isPlaying || c.playWhenReady -> {
                    c.pause()
                    report("پخش متوقف شد.")
                }
                else -> report("پخش متوقف شد.")
            }
        }
    }

    fun resume() {
        withController { c ->
            when {
                c.currentMediaItem == null -> report("اول یک آهنگ انتخاب کن.")
                c.isPlaying -> report("آهنگ در حال پخش است.")
                c.playbackState == Player.STATE_ENDED -> {
                    c.seekTo(0, 0L)
                    c.play()
                    report("پخش دوباره شروع شد.")
                }
                else -> {
                    c.play()
                    val title = c.mediaMetadata.title?.toString().orEmpty()
                    report(if (title.isBlank()) "پخش ادامه یافت." else "ادامه پخش «$title»")
                }
            }
        }
    }

    fun next() {
        cancelSearch()
        withController { c ->
            when {
                c.mediaItemCount == 0 -> report("آهنگی در حال پخش نیست.")
                c.mediaItemCount == 1 -> report("آهنگ دیگری در این فهرست نیست.")
                c.hasNextMediaItem() -> {
                    c.seekToNextMediaItem()
                    report("آهنگ بعدی")
                }
                else -> {
                    c.seekTo(0, 0L)
                    report("از اول فهرست پخش می‌شود.")
                }
            }
        }
    }

    private fun cancelSearch() {
        search?.cancel()
        search = null
        picker?.dismiss()
        picker = null
    }

    override fun onStop(owner: LifecycleOwner) {
        // Only dialogs belong to this activity; the session service keeps playing.
        cancelSearch()
    }

    fun close() {
        cancelSearch()
        activity.lifecycle.removeObserver(this)
        pending = null
        val c = controller
        controller = null
        if (c != null) {
            c.removeListener(playerListener)
            c.release()
        }
    }
}
