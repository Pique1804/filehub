package com.filehub.backup.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.filehub.backup.R

/** Leave usable results visible while making a failed refresh actionable. */
@Composable
internal fun RetryNotice(
    message: String,
    modifier: Modifier = Modifier,
    label: String = appString(R.string.file_ui_retry),
    onRetry: () -> Unit,
) {
    Surface(modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        shape = Fh.TileShape, color = Fh.AccentSoft) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(message, Modifier.weight(1f), color = Fh.Text, fontSize = 13.sp, lineHeight = 18.sp)
            TextButton(onClick = onRetry) {
                Text(label, color = Fh.AccentDeep, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
