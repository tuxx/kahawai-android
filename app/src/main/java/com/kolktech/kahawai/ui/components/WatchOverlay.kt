package com.kolktech.kahawai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kolktech.kahawai.R
import com.kolktech.kahawai.ui.theme.KahawaiLogoGold
import com.kolktech.kahawai.ui.theme.KahawaiSurface

/// Material's check with a line half as thick again: its own is a hairline
/// at this size, and the icon set has no heavier one.
private val BoldCheck: ImageVector = ImageVector.Builder(
    name = "BoldCheck",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).path(
    stroke = SolidColor(Color.Black),
    strokeLineWidth = 3f,
    strokeLineCap = StrokeCap.Round,
    strokeLineJoin = StrokeJoin.Round,
) {
    moveTo(4.5f, 12.8f)
    lineTo(9.2f, 17.5f)
    lineTo(19.7f, 7f)
}.build()

/// Where the viewer is with something, drawn over its artwork: a tick in
/// the bottom right corner once it's watched, the progress line along the
/// bottom while it's under way, nothing before that. The tick is a smaller
/// sibling of the posters' kind badge, in gold so the two don't read as
/// one. Every picture of something watchable takes it as the last child of
/// its Box — a film, a series, a season or an episode. It only draws what
/// it is told, so it needs no knowledge of what the hub can call watched.
@Composable
fun BoxScope.WatchOverlay(positionMs: Long?, durationMs: Long?, played: Boolean) {
    if (played) {
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(6.dp)
                .size(18.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(KahawaiSurface.copy(alpha = 0.85f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                BoldCheck,
                contentDescription = stringResource(R.string.watched),
                tint = KahawaiLogoGold,
                modifier = Modifier.size(12.dp),
            )
        }
    }
    WatchProgressBar(
        positionMs = positionMs,
        durationMs = durationMs,
        played = played,
        modifier = Modifier.align(Alignment.BottomCenter),
    )
}
