package com.procompress.vault.ui.common

import android.media.MediaPlayer
import android.widget.VideoView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.Player

/** Silences previews only; it never touches compression services. */
class ForegroundPlaybackGuard(
    private val silence: () -> Unit,
    private val unmute: () -> Unit = {}
) : DefaultLifecycleObserver {
    override fun onPause(owner: LifecycleOwner) = silence()
    override fun onStop(owner: LifecycleOwner) = silence()
    override fun onResume(owner: LifecycleOwner) = unmute()

    companion object {
        fun of(p: Player) = ForegroundPlaybackGuard({ p.pause(); p.volume = 0f }, { p.volume = 1f })
        fun of(p: MediaPlayer) = ForegroundPlaybackGuard(
            { runCatching { p.setVolume(0f, 0f); if (p.isPlaying) p.pause() } },
            { runCatching { p.setVolume(1f, 1f) } })
        fun of(v: VideoView) = ForegroundPlaybackGuard({ v.pause() })
    }
}
