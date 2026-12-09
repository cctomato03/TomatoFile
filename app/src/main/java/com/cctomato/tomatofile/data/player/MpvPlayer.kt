package com.cctomato.tomatofile.data.player

import android.content.Context
import android.view.Surface
import dev.jdtech.mpv.MPVLib
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin wrapper around libmpv.
 *
 * mpv replaces ijkplayer because ijk's published builds ship a `module-lite` FFmpeg without
 * AC3 / EAC3 / TrueHD / DTS decoders and without libass. That made Blu-ray remuxes play silently
 * and forced a slow audio workaround. mpv bundles full FFmpeg + libass and can use MediaCodec for
 * hardware decoding, so video, audio and subtitles all come from one engine with realtime seek and
 * rate changes.
 *
 * libmpv keeps a single global handle, so creating and destroying it is serialised.
 */
class MpvPlayer(private val context: Context, private val observer: Callback) :
    MPVLib.EventObserver, MPVLib.LogObserver {

    interface Callback {
        fun onPropertyChanged(name: String)
        fun onEvent(eventId: Int)
        fun onLog(message: String)
    }

    private val initialized = AtomicBoolean(false)
    private val lock = Any()

    fun init() {
        synchronized(lock) {
            if (initialized.get()) return
            MPVLib.create(context)
            MPVLib.setOptionString("config", "no")
            MPVLib.setOptionString("terminal", "no")
            MPVLib.setOptionString("input-default-bindings", "no")
            MPVLib.setOptionString("input-vo-keyboard", "no")
            // Keep pitch natural when the user changes playback speed.
            MPVLib.setOptionString("audio-pitch-correction", "yes")
            // Hardware decoding into a copy-back buffer. Plain `mediacodec` renders straight to a
            // Surface via WinID, which is not set when the surface comes from attachSurface(), and
            // mpv aborts with an assertion in that case.
            // The Android build defaults to vo=mediacodec_embed, which asserts unless WinID is set.
            // Use the GL surface path instead, which works with attachSurface().
            MPVLib.setOptionString("vo", "gpu")
            MPVLib.setOptionString("gpu-context", "android")
            MPVLib.setOptionString("hwdec", "mediacodec-copy")
            MPVLib.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
            MPVLib.setOptionString("video-sync", "audio")
            MPVLib.setOptionString("cache", "yes")
            MPVLib.setOptionString("demuxer-max-bytes", (256 * 1024 * 1024).toString())
            MPVLib.setOptionString("demuxer-readahead-secs", "30")
            // libass renders embedded and sidecar subtitles; auto-pick a sibling subtitle file.
            MPVLib.setOptionString("sub-auto", "fuzzy")
            MPVLib.setOptionString("sub-font-size", "48")
            MPVLib.init()
            MPVLib.addObserver(this)
            MPVLib.addLogObserver(this)
            initialized.set(true)
        }
    }

    fun attachSurface(surface: Surface) {
        if (!initialized.get()) return
        MPVLib.attachSurface(surface)
    }

    fun detachSurface() {
        if (!initialized.get()) return
        MPVLib.detachSurface()
    }

    fun play(url: String) {
        if (!initialized.get()) return
        MPVLib.command(arrayOf("loadfile", url, "replace"))
    }

    fun pause(paused: Boolean) {
        if (!initialized.get()) return
        MPVLib.setPropertyBoolean("pause", paused)
    }

    fun setSpeed(rate: Float) {
        if (!initialized.get()) return
        MPVLib.setPropertyDouble("speed", rate.toDouble())
    }

    fun seekTo(positionMs: Long) {
        if (!initialized.get()) return
        MPVLib.command(arrayOf("seek", (positionMs / 1000.0).toString(), "absolute", "exact"))
    }

    fun seekBy(deltaMs: Long) {
        if (!initialized.get()) return
        MPVLib.command(arrayOf("seek", (deltaMs / 1000.0).toString(), "relative", "exact"))
    }

    /** Selects an audio track by mpv track id; values <= 0 mean "none". */
    fun selectAudio(id: Int) = setTrack("aid", id)

    /** Selects a subtitle track by mpv track id; 0 disables subtitles. */
    fun selectSubtitle(id: Int) = setTrack("sid", id)

    fun addSubtitleFile(path: String) {
        if (!initialized.get()) return
        MPVLib.command(arrayOf("sub-add", path, "select"))
    }

    private fun setTrack(property: String, id: Int) {
        if (!initialized.get()) return
        MPVLib.setPropertyString(property, if (id <= 0) "no" else id.toString())
    }

    fun currentPositionMs(): Long =
        if (!initialized.get()) 0L
        else ((MPVLib.getPropertyDouble("time-pos") ?: 0.0) * 1000).toLong()

    fun durationMs(): Long =
        if (!initialized.get()) 0L
        else ((MPVLib.getPropertyDouble("duration") ?: 0.0) * 1000).toLong()

    fun isPlaying(): Boolean {
        if (!initialized.get()) return false
        val paused = MPVLib.getPropertyBoolean("pause") ?: return false
        val idle = MPVLib.getPropertyBoolean("idle-active") ?: false
        val ended = MPVLib.getPropertyBoolean("eof-reached") ?: false
        return !paused && !idle && !ended
    }

    fun trackList(): String? =
        if (!initialized.get()) null else MPVLib.getPropertyString("track-list")

    /** Reads a string property, returning null instead of throwing when mpv does not have it. */
    fun getPropertyStringSafe(name: String): String? =
        if (!initialized.get()) null
        else runCatching { MPVLib.getPropertyString(name) }.getOrNull()

    fun observe(property: String, format: Int = MPVLib.MPV_FORMAT_NONE) {
        if (!initialized.get()) return
        MPVLib.observeProperty(property, format)
    }

    fun destroy() {
        synchronized(lock) {
            if (!initialized.getAndSet(false)) return
            runCatching { MPVLib.removeObserver(this) }
            runCatching { MPVLib.removeLogObserver(this) }
            runCatching { MPVLib.detachSurface() }
            runCatching { MPVLib.destroy() }
        }
    }

    // ---------------------------------------------------------------- mpv callbacks

    override fun eventProperty(property: String) = observer.onPropertyChanged(property)

    override fun eventProperty(property: String, value: Long) =
        observer.onPropertyChanged(property)

    override fun eventProperty(property: String, value: Double) =
        observer.onPropertyChanged(property)

    override fun eventProperty(property: String, value: Boolean) =
        observer.onPropertyChanged(property)

    override fun eventProperty(property: String, value: String) =
        observer.onPropertyChanged(property)

    override fun event(eventId: Int) = observer.onEvent(eventId)

    override fun logMessage(prefix: String, level: Int, text: String) =
        observer.onLog("$prefix: $text")
}