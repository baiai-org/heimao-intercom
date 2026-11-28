package net.openradiolink.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun RelayStatusBanner(status: NetworkModes.RelayStatus) {
    val dark = LocalRadioDark.current
    val (fill, ink) = when(status.tone) {
        NetworkModes.RelayTone.CONNECTED -> if(dark)Color(0xFF0C2617) to Color(0xFF30D158)
            else Color(0xFFE7F6EC) to Color(0xFF15803D)
        NetworkModes.RelayTone.WAITING -> if(dark)Color(0xFF2B2009) to Color(0xFFFFB340)
            else Color(0xFFFFF5E0) to Color(0xFFB36200)
        NetworkModes.RelayTone.DOWN -> if(dark)Color(0xFF2E1113) to Color(0xFFFF453A)
            else Color(0xFFFDEAEA) to Color(0xFFD92620)
        NetworkModes.RelayTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceVariant to
            MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = fill,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, ink.copy(alpha = .36f)),
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(status.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = ink)
            if(status.reason.isNotEmpty()) {
                Text(status.reason, style = MaterialTheme.typography.bodySmall, color = ink)
            }
        }
    }
}
