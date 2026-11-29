package net.tfour.jukebox.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.darkColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liskovsoft.smartyoutubetv2.common.R

/**
 * TV home screen (home-menu PR 1 of 3, stjukebox flavor only): the front door
 * shown on launch when no room is joined. Join room (code entry + QR hint),
 * Create room, Recent rooms (last 5, stored locally), Settings.
 *
 * D-pad navigation is plain Compose focus: every row is clickable (and so
 * focusable), arrow keys move focus between rows, OK activates. The first row
 * takes initial focus. No tv-foundation dependency: the tv-material alpha
 * needs Compose 1.5+, and this flavor stays on Compose 1.4.3 (Kotlin 1.8.10).
 * The column scrolls, so every row stays reachable on a small screen
 * (the 640x320 emulator shot shows only the first row without it).
 *
 * Stateless: the activity owns the room list and the status line and passes
 * them in; joining/creating/navigating all happen through the callbacks.
 */
@Composable
fun JukeboxHomeScreen(
    rooms: List<RecentRoomsStore.Room>,
    status: String?,
    onJoin: () -> Unit,
    onCreateRoom: () -> Unit,
    onRecent: (RecentRoomsStore.Room) -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val firstFocus = remember { FocusRequester() }
    MaterialTheme(colors = darkColors()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(Color(0xFF121212))
                .padding(horizontal = 64.dp, vertical = 48.dp)
        ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(R.string.jukebox_home_title),
                    fontSize = 48.sp,
                    color = Color.White
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.jukebox_home_subtitle),
                    fontSize = 20.sp,
                    color = Color(0xFFB0B0B0)
                )
                Spacer(modifier = Modifier.height(32.dp))
                MenuRow(
                    label = stringResource(R.string.jukebox_home_join),
                    subtitle = stringResource(R.string.jukebox_home_join_sub),
                    onClick = onJoin,
                    modifier = Modifier.focusRequester(firstFocus)
                )
                Spacer(modifier = Modifier.height(16.dp))
                MenuRow(
                    label = stringResource(R.string.jukebox_home_create),
                    subtitle = stringResource(R.string.jukebox_home_create_sub),
                    onClick = onCreateRoom
                )
                Spacer(modifier = Modifier.height(32.dp))
                Text(
                    text = stringResource(R.string.jukebox_home_recent),
                    fontSize = 20.sp,
                    color = Color(0xFFB0B0B0)
                )
                Spacer(modifier = Modifier.height(12.dp))
                if (rooms.isEmpty()) {
                    Text(
                        text = stringResource(R.string.jukebox_home_recent_empty),
                        fontSize = 18.sp,
                        color = Color(0xFF808080)
                    )
                } else {
                    for (room in rooms) {
                        MenuRow(
                            label = room.code,
                            subtitle = room.roomId,
                            onClick = { onRecent(room) }
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                    }
                }
                Spacer(modifier = Modifier.height(32.dp))
                MenuRow(
                    label = stringResource(R.string.jukebox_home_settings),
                    subtitle = stringResource(R.string.jukebox_home_settings_sub),
                    onClick = onSettings
                )
                if (status != null) {
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = status,
                        fontSize = 18.sp,
                        color = Color(0xFFFFB74D)
                    )
                }
            }
        }
    }
    // First row takes focus on launch so the D-pad works without a first tap.
    LaunchedEffect(Unit) {
        firstFocus.requestFocus()
    }
}

/** One full-width menu row: label + subtitle, highlighted while focused. */
@Composable
private fun MenuRow(
    label: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                color = if (focused) Color(0xFF1565C0) else Color(0xFF1E1E1E),
                shape = RoundedCornerShape(8.dp)
            )
            .focusable(interactionSource = interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 16.dp)
    ) {
        Column {
            Text(
                text = label,
                fontSize = 28.sp,
                color = Color.White
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                fontSize = 18.sp,
                color = if (focused) Color(0xFFE3F2FD) else Color(0xFFB0B0B0),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
