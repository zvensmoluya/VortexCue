package io.github.zvensmoluya.vortexcue.playback

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import io.github.zvensmoluya.vortexcue.core.model.displayArtist
import io.github.zvensmoluya.vortexcue.core.model.displayTitle
import io.github.zvensmoluya.vortexcue.data.PlaybackItem
import io.github.zvensmoluya.vortexcue.data.PlaybackRecoveryProjection

internal fun Player.applyPlaybackQueue(
    projection: PlaybackRecoveryProjection,
    keepCurrent: Boolean = false,
    move: Pair<Int, Int>? = null,
) {
    val items = projection.queue.map { it.toMediaItem() }
    val currentId = currentMediaItem?.mediaId
    val retainedIndex = if (keepCurrent) items.indexOfFirst { it.mediaId == currentId } else -1
    // The stored position is only a periodic recovery sample. Keep the live source
    // during edits, or at least its position if changed locators require a reload.
    if (retainedIndex >= 0 && tryEditQueue(items, move)) return

    val shouldPrepare = playbackState != Player.STATE_IDLE
    val shouldPlay = playWhenReady
    playbackParameters = PlaybackParameters(projection.playbackSpeed)
    shuffleModeEnabled = projection.shuffleEnabled
    repeatMode = projection.repeatMode
    if (items.isEmpty()) {
        clearMediaItems()
        return
    }
    if (retainedIndex >= 0) {
        setMediaItems(items, retainedIndex, currentPosition)
    } else {
        setMediaItems(items, projection.currentIndex.coerceIn(items.indices), projection.positionMs)
    }
    if (shouldPrepare) {
        prepare()
        playWhenReady = shouldPlay
    }
}

private fun Player.tryEditQueue(after: List<MediaItem>, move: Pair<Int, Int>?): Boolean {
    val before = MutableList(mediaItemCount) { getMediaItemAt(it) }
    when {
        before == after -> Unit
        move != null -> {
            val (from, to) = move
            if (from !in before.indices || to !in before.indices) return false
            before.add(to, before.removeAt(from))
            if (before != after) return false
            moveMediaItem(from, to)
        }
        after.size > before.size -> {
            if (before != after.subList(0, before.size)) return false
            addMediaItems(after.subList(before.size, after.size))
        }
        else -> {
            val retained = after.mapTo(mutableSetOf()) { it.mediaId }
            if (before.filter { it.mediaId in retained } != after) return false
            // A removed work can span several non-contiguous runs in a reordered queue.
            var end = before.size
            while (end > 0) {
                var start = end
                while (start > 0 && before[start - 1].mediaId !in retained) start--
                if (start < end) removeMediaItems(start, end)
                end = start - 1
            }
        }
    }
    return true
}

internal fun PlaybackItem.toMediaItem(): MediaItem =
    MediaItem.Builder()
        .setMediaId(contentId)
        .setUri(media.uri)
        .setMimeType(media.mimeType)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(media.displayTitle)
                .setArtist(media.displayArtist)
                .setAlbumTitle(media.album)
                .setExtras(
                    Bundle().apply {
                        putString(MediaItemExtras.LocatorId, locatorId)
                        putString(MediaItemExtras.DisplayName, media.displayName)
                        putString(MediaItemExtras.Folder, media.folder)
                        putString(MediaItemExtras.Origin, media.origin.name)
                        putString(MediaItemExtras.SourceId, media.sourceId)
                        putLong(MediaItemExtras.Duration, media.durationMs)
                        putLong(MediaItemExtras.DateAdded, media.dateAddedSeconds)
                        putString(MediaItemExtras.Kind, media.kind.name)
                        putLong(MediaItemExtras.Size, media.sizeBytes)
                        putInt(MediaItemExtras.VideoWidth, media.videoWidth)
                        putInt(MediaItemExtras.VideoHeight, media.videoHeight)
                    },
                ).build(),
        ).build()

internal object MediaItemExtras {
    const val LocatorId = "vortexcue.locator_id"
    const val DisplayName = "vortexcue.display_name"
    const val Folder = "vortexcue.folder"
    const val Origin = "vortexcue.origin"
    const val SourceId = "vortexcue.source_id"
    const val Duration = "vortexcue.duration_ms"
    const val DateAdded = "vortexcue.date_added_seconds"
    const val Kind = "vortexcue.kind"
    const val Size = "vortexcue.size_bytes"
    const val VideoWidth = "vortexcue.video_width"
    const val VideoHeight = "vortexcue.video_height"
}
