@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.soundlayer.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UriUtil
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.dash.DashUtil
import androidx.media3.exoplayer.dash.DashWrappingSegmentIndex
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.File
import java.io.IOException

/** Reconstruct a standalone container from the selected cached track without decoding any samples. */
internal fun assembleAdaptive(stream: NetworkStream, output: File) {
    val factory = AdaptiveAudioPlayback.factory(checkNotNull(stream.adaptiveFile))
    val uri = stream.source.uri
    val manifest = DataSpec.Builder().setUri(uri).setFlags(DataSpec.FLAG_ALLOW_GZIP).build()
    val parts = when (Util.inferContentType(uri)) {
        C.CONTENT_TYPE_HLS -> hlsParts(factory, manifest, stream)
        C.CONTENT_TYPE_DASH -> dashParts(factory, manifest, stream)
        else -> throw DownloadTransferException(DownloadProblem.Segmented)
    }
    output.outputStream().buffered().use { target ->
        for (part in parts) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val copied = DataSourceInputStream(factory.createDataSource(), part).use { it.copyTo(target) }
            if (copied == 0L || part.length != C.LENGTH_UNSET.toLong() && copied != part.length) throw IOException()
        }
    }
}

private fun hlsParts(factory: DataSource.Factory, manifest: DataSpec, stream: NetworkStream): Sequence<DataSpec> {
    val playlist = ParsingLoadable.load(factory.createDataSource(), HlsPlaylistParser(), manifest, C.DATA_TYPE_MANIFEST)
    val media = when (playlist) {
        is HlsMediaPlaylist -> playlist
        is HlsMultivariantPlaylist -> {
            val track = stream.streamKeys.singleOrNull() ?: throw IOException()
            val child = when (track.groupIndex) {
                HlsMultivariantPlaylist.GROUP_INDEX_AUDIO -> playlist.audios.getOrNull(track.streamIndex)?.url
                HlsMultivariantPlaylist.GROUP_INDEX_VARIANT -> playlist.variants.getOrNull(track.streamIndex)?.url
                else -> null
            } ?: throw IOException()
            ParsingLoadable.load(factory.createDataSource(), HlsPlaylistParser(playlist, null),
                manifest.buildUpon().setUri(child).build(), C.DATA_TYPE_MANIFEST) as? HlsMediaPlaylist ?: throw IOException()
        }
        else -> throw IOException()
    }
    val first = media.segments.firstOrNull() ?: throw IOException()
    fun part(segment: HlsMediaPlaylist.Segment) = DataSpec.Builder()
        .setUri(UriUtil.resolveToUri(media.baseUri, segment.url)).setPosition(segment.byteRangeOffset)
        .setLength(segment.byteRangeLength).build()
    val initialization = first.initializationSegment?.let(::part)
    return sequence {
        initialization?.let { yield(it) }
        for (segment in media.segments) {
            val init = segment.initializationSegment?.let(::part)
            if (segment.relativeDiscontinuitySequence != first.relativeDiscontinuitySequence ||
                init?.uri != initialization?.uri || init?.position != initialization?.position ||
                init?.length != initialization?.length
            ) throw DownloadTransferException(DownloadProblem.Segmented)
            yield(part(segment))
        }
    }
}

private fun dashParts(factory: DataSource.Factory, manifest: DataSpec, stream: NetworkStream): Sequence<DataSpec> {
    val parsed = ParsingLoadable.load(factory.createDataSource(), DashManifestParser(), manifest, C.DATA_TYPE_MANIFEST)
    val key = stream.streamKeys.singleOrNull() ?: throw DownloadTransferException(DownloadProblem.Segmented)
    val group = parsed.getPeriod(key.periodIndex).adaptationSets[key.groupIndex]
    val track = group.representations[key.streamIndex]
    val base = track.baseUrls.firstOrNull()?.url ?: throw IOException()
    val index = track.index ?: DashUtil.loadChunkIndex(factory.createDataSource(), group.type, track)?.let {
        DashWrappingSegmentIndex(it, track.presentationTimeOffsetUs)
    } ?: throw IOException()
    val count = index.getSegmentCount(parsed.getPeriodDurationUs(key.periodIndex))
    if (count <= 0) throw IOException()
    return sequence {
        track.initializationUri?.let { yield(DashUtil.buildDataSpec(track, base, it, 0, emptyMap())) }
        // Keep an in-band index with the media when it describes ranges within the same resource.
        track.indexUri?.let { yield(DashUtil.buildDataSpec(track, base, it, 0, emptyMap())) }
        for (i in 0 until count) {
            yield(DashUtil.buildDataSpec(track, base, index.getSegmentUrl(index.firstSegmentNum + i), 0, emptyMap()))
        }
    }
}
