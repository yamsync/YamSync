package io.github.audiz.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.models.FullTrackInfo

@Composable
internal fun rememberTrackSwipeCover(
    track: FullTrackInfo?,
    findLocalFile: suspend (FullTrackInfo) -> String?,
): State<ImageBitmap?> = key(track?.id, track?.coverUri) {
    produceState<ImageBitmap?>(null) {
        if (track != null) {
            val localCover = findLocalFile(track)?.let { CoverImageLoader.loadTrackThumbnail("local:$it", 400) }
            value = localCover ?: track.coverUri?.let { CoverImageLoader.loadTrackThumbnail(it, 400) }
        }
    }
}

@Composable
internal fun TrackSwipeCard(track: FullTrackInfo?, cover: ImageBitmap?, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .semantics { hideFromAccessibility() }
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.weight(1f, fill = false).padding(vertical = 14.dp).fillMaxWidth(0.80f)
                .aspectRatio(1f).clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            when {
                cover != null -> Image(cover, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                track == null -> CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 2.dp)
                else -> Icon(Icons.Filled.MusicNote, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(
            text = track?.title ?: "Загружаем следующий трек",
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (track != null) {
            Text(
                text = track.artists.joinToString { it.name },
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.heightIn(max = 128.dp).weight(0.27f))
    }
}
