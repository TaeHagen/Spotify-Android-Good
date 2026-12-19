package com.taehagen.spotifygood.playback

import android.media.AudioDeviceInfo
import androidx.media3.common.Player
import com.taehagen.spotifygood.model.PlaybackSnapshot
import com.taehagen.spotifygood.model.PlaybackSource
import com.taehagen.spotifygood.model.PlaybackStatus

/**
 * How the media session shows playback on another Connect device (docs/ARCHITECTURE.md §9.4; pure,
 * JVM-testable).
 *
 * Bluetooth reads the platform session: the AVRCP target (`audio_util.MediaPlayerList`) reports
 * the play status of the media-key session's `PlaybackState` to the connected headset or car,
 * whatever its playback type, so a remote device playing while our session reads "playing" tells a
 * headset that the phone started playing. A multipoint headset then switches to the phone and
 * pauses its other source, which may be the very device the phone controls. So while another
 * device plays and a Bluetooth audio output is connected ([readsPaused]), the session reports its
 * playback as suppressed ([suppressionReason]): Media3 keeps `playWhenReady` (the media
 * foreground, the notification and Media3 controllers stay as they are), and the platform
 * `PlaybackState` reads paused, which Bluetooth passes on as paused. So does Media3's placeholder
 * of a pending command, above all a play of the paused device ([placeholderSuppression]), except
 * while a media-session load is in flight: that load plays on this phone, so it reads playing.
 * Without a Bluetooth output no headset or car reads the session, so it reads playing as it should
 * (pause button, moving position). The surfaces that show the paused state (the notification and
 * lock screen, Auto, Wear, a headset's AVRCP play) offer "play" while the device plays: their play
 * is a toggle there and pauses it ([playMeansPause]), except a voice assistant's explicit play and
 * any play while a media-session load is in flight (the play Media3 sends after that load). Volume
 * keys only reach a session in an active playback state, which the paused one is not:
 * [RemoteVolumeKeys] takes them meanwhile ([volumeKeysSession]).
 */
internal object RemotePlayback {
    /** Another device plays (or loads) what the session shows. */
    fun playsElsewhere(s: PlaybackSnapshot): Boolean =
        s.source == PlaybackSource.REMOTE && s.track != null &&
            (s.status == PlaybackStatus.PLAYING || s.status == PlaybackStatus.LOADING)

    /**
     * Whether the session reads paused while another device plays: a Bluetooth audio output is
     * connected ([bluetoothOutput]; null, not watched, counts as connected: the safe side), so a
     * headset or car may read the session's state.
     */
    fun readsPaused(s: PlaybackSnapshot, bluetoothOutput: Boolean?): Boolean =
        playsElsewhere(s) && bluetoothOutput != false

    /**
     * The session's playback suppression for [s]: suppressed while it [readsPaused], so the
     * platform state reads paused. Transient focus loss is the reason Media3 controllers resolve
     * with a plain play (they send it although `playWhenReady` is already set), which this phone
     * then handles as [playMeansPause].
     */
    fun suppressionReason(s: PlaybackSnapshot, bluetoothOutput: Boolean?): Int =
        if (readsPaused(s, bluetoothOutput)) {
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        } else {
            Player.PLAYBACK_SUPPRESSION_REASON_NONE
        }

    /**
     * The suppression of a placeholder state ([suggested]: Media3's, published while a command is
     * pending): one that reads playing ([playWhenReady], not suppressed) while the session shows
     * another device and a Bluetooth audio output is connected reads paused, as the state that
     * follows does ([suppressionReason]). A play sent through the session to a paused device stays
     * pending until that device reports playing (the Connect round trip, then the next snapshot);
     * reading playing meanwhile would tell a headset that the phone started playing. Seeks, skips
     * and queue changes keep the state they start from, so they read paused too.
     *
     * Except while a media-session load is in flight ([localLoadPending]: Auto, a car's browse
     * list, a watch, resumption): it plays on this phone (`local`, taking the session over from the
     * other device), as does the play that follows it, so a placeholder with [playWhenReady] reads
     * playing as local playback does. That also lifts the suppression it starts from while the
     * other device plays: the phone is about to play, which is what Bluetooth should hear.
     */
    fun placeholderSuppression(
        s: PlaybackSnapshot,
        playWhenReady: Boolean,
        suggested: Int,
        bluetoothOutput: Boolean?,
        localLoadPending: Boolean,
    ): Int = when {
        !playWhenReady -> suggested
        localLoadPending -> Player.PLAYBACK_SUPPRESSION_REASON_NONE
        suggested == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            s.source == PlaybackSource.REMOTE && s.track != null && bluetoothOutput != false ->
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        else -> suggested
    }

    /**
     * Whether a play request from [requesterPackage] pauses instead: another device plays, the
     * session reads paused ([suppressed]: the state the requester saw, any button), it is not a
     * voice assistant asking to play, and no media-session load is in flight ([localLoadPending]).
     * While the session reads playing a play stays a play. So does every play while such a load is
     * pending: Media3 runs a controller's pick (a car's browse list, Auto's list or search, a
     * watch) as setMediaItems, then play, and that play belongs to the load, which plays here; a
     * play from another controller meanwhile asks for the same.
     */
    fun playMeansPause(
        s: PlaybackSnapshot,
        suppressed: Boolean,
        requesterPackage: String?,
        localLoadPending: Boolean,
    ): Boolean =
        suppressed && !localLoadPending && playsElsewhere(s) && requesterPackage !in VOICE_ASSISTANTS

    /**
     * Whether a pause or stop key from [callerPackage] does nothing: another device plays, the
     * session reads paused ([suppressed]), and the key comes from the Bluetooth stack. A headset
     * that sees this phone paused sends play for a tap (a pause by [playMeansPause]), so a pause
     * from it is the headset's own: a multipoint headset playing another source (Pixel Buds with a
     * laptop) sends one when this phone's system sounds (screen lock, touch) start a stream to it,
     * and Connect would pass it on to the device that plays.
     */
    fun ignoresBluetoothPause(s: PlaybackSnapshot, suppressed: Boolean, callerPackage: String?): Boolean =
        suppressed && playsElsewhere(s) && callerPackage in BLUETOOTH_PACKAGES

    /**
     * Whether the volume keys need [RemoteVolumeKeys]: the session reads paused ([suppressed]) while
     * another device plays and takes a volume. While the session reads playing it takes them itself.
     */
    fun volumeKeysSession(s: PlaybackSnapshot, suppressed: Boolean, volumeSupported: Boolean): Boolean =
        suppressed && playsElsewhere(s) && volumeSupported

    /**
     * A Bluetooth audio output whose remote may read the media session: A2DP (AVRCP), LE Audio
     * (headset or speaker: the media control service) and a broadcast sink.
     */
    fun isBluetoothMediaOutput(type: Int): Boolean = type in BLUETOOTH_MEDIA_OUTPUTS

    /** Voice assistants: their play is an explicit "play" (or "resume"), not a button showing paused. */
    val VOICE_ASSISTANTS: Set<String> = setOf(
        "com.google.android.googlequicksearchbox",
        "com.google.android.apps.googleassistant",
        "com.google.android.carassistant",
        "com.google.android.apps.bard",
    )

    /** The Bluetooth stack (AOSP and Google builds), which sends AVRCP and LE Audio media keys. */
    val BLUETOOTH_PACKAGES: Set<String> = setOf("com.android.bluetooth", "com.google.android.bluetooth")

    // API 31 / 33 types are compile-time constants, reported only by devices that know them.
    private val BLUETOOTH_MEDIA_OUTPUTS: Set<Int> = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
    )
}
