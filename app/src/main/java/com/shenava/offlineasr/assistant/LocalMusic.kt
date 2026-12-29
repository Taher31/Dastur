package com.shenava.offlineasr.assistant

import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.provider.MediaStore
import android.provider.MediaStore.Audio.Media
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Activity-only playback. The caller requests shared audio access before play(). */
class LocalMusic(
    private val activity: AppCompatActivity,
    private val report: (String) -> Unit
) : DefaultLifecycleObserver {
    private data class Track(val id: Long, val label: String)

    private val audio by lazy { activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { if (it < 0 && playing) pause() }.build()
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && playing) pause()
        }
    }

    private var search: Job? = null
    private var picker: AlertDialog? = null
    private var queue = emptyList<Track>()
    private var index = 0
    private var player: MediaPlayer? = null
    private var prepared = false
    private var playing = false

    init { activity.lifecycle.addObserver(this) }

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

    private suspend fun findMusic(query: String) = withContext(Dispatchers.IO) {
        val separators = Regex("[^\\p{L}\\p{N}]+")
        fun key(s: String) = normalize(s).lowercase().replace(separators, " ").trim()
        val term = key(query)
        val words = term.split(' ').filter { it.isNotBlank() && it != "از" }
        val exact = mutableListOf<Track>()
        val partial = mutableListOf<Track>()
        val columns = arrayOf(Media._ID, Media.TITLE, Media.ARTIST, Media.DISPLAY_NAME)
        activity.contentResolver.query(
            Media.EXTERNAL_CONTENT_URI, columns, "${Media.IS_MUSIC} != 0", null, Media.TITLE
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                ensureActive()
                val title = cursor.getString(1)?.takeIf { it.isNotBlank() }
                    ?: cursor.getString(3)?.substringBeforeLast('.') ?: continue
                val artist = cursor.getString(2).orEmpty().takeUnless { it == MediaStore.UNKNOWN_STRING }.orEmpty()
                val name = key(title)
                val singer = key(artist)
                val haystack = "$name $singer"
                val bucket = when {
                    term == name || term == "$name از $singer" || term == haystack -> exact
                    term.isEmpty() || (words.isNotEmpty() && words.all { it in haystack }) -> partial
                    else -> continue
                }
                bucket += Track(cursor.getLong(0), if (artist.isBlank()) title else "$title — $artist")
            }
        } ?: error("No audio cursor")
        exact.ifEmpty { partial }
    }

    private fun select(tracks: List<Track>, position: Int) {
        release()
        queue = tracks
        index = position
        val track = tracks[position]
        try {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(attributes)
            mp.setOnPreparedListener {
                if (player === it) {
                    prepared = true
                    resume()
                }
            }
            mp.setOnCompletionListener {
                if (player === it) {
                    release()
                    report("پخش تمام شد.")
                }
            }
            mp.setOnErrorListener { failed, _, _ ->
                if (player === failed) playbackError()
                true
            }
            mp.setDataSource(activity, ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI, track.id))
            mp.prepareAsync()
        } catch (_: Exception) {
            playbackError()
        }
    }

    fun beforeRecording() {
        if (player != null || search?.isActive == true) pause()
    }

    fun pause() {
        cancelSearch()
        val mp = player ?: return report("آهنگی در حال پخش نیست.")
        if (playing) {
            try {
                mp.pause()
            } catch (_: IllegalStateException) {
                return playbackError()
            }
            abandon()
        } else if (!prepared) {
            release()
        }
        report("پخش متوقف شد.")
    }

    fun resume() {
        if (playing) return report("آهنگ در حال پخش است.")
        val mp = player ?: return report("اول یک آهنگ انتخاب کن.")
        if (!prepared) return report("آهنگ در حال آماده‌سازی است.")
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            return report("فعلاً پخش صدا ممکن نیست. کمی بعد دوباره امتحان کن.")
        }
        try {
            ContextCompat.registerReceiver(activity, unplugged,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
            playing = true
            mp.start()
            report("در حال پخش «${queue[index].label}»")
        } catch (_: RuntimeException) {
            playbackError()
        }
    }

    fun next() {
        if (queue.size < 2) return report("آهنگ دیگری در این فهرست نیست.")
        cancelSearch()
        select(queue, (index + 1) % queue.size)
    }

    private fun cancelSearch() {
        search?.cancel()
        search = null
        picker?.dismiss()
        picker = null
    }

    private fun playbackError() {
        release()
        report("پخش این فایل ممکن نشد. آهنگ دیگری انتخاب کن.")
    }

    private fun abandon() {
        if (playing) activity.unregisterReceiver(unplugged)
        playing = false
        audio.abandonAudioFocusRequest(focus)
    }

    private fun release() {
        val mp = player ?: return
        player = null
        prepared = false
        mp.release()
        abandon()
    }

    override fun onStop(owner: LifecycleOwner) {
        cancelSearch()
        release()
        queue = emptyList()
    }

    fun close() {
        activity.lifecycle.removeObserver(this)
        onStop(activity)
    }
}
