package io.github.axon07.channelbox.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * A short welcome tour (4 cards) shown once, after the first channels have loaded.
 * Skippable, in the app's language, and it can be opened again from Settings.
 * Plain text and one QR code: nothing is loaded from the internet.
 */
object Tour {
    private const val PREFS = "tour"
    private const val KEY_SEEN = "seen_v1"

    fun seen(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SEEN, false)

    fun markSeen(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SEEN, true).apply()
    }

    internal class Page(val title: String, val lines: List<String>)

    internal val pages = listOf(
        Page(
            "Moving around",
            listOf(
                "Up and down change the channel",
                "Left opens the channel list",
                "Back opens the TV guide, Back again opens the menu",
            ),
        ),
        Page(
            "Favourites",
            listOf(
                "In the channel list, hold OK on a channel to add it to your favourites",
                "Your favourites come first, in your order",
            ),
        ),
        Page(
            "Movies & TV shows",
            listOf(
                "Open them from the menu",
                "Stop any time: next time it starts where you left off",
                "The next episode plays by itself",
            ),
        ),
        Page(
            "Use your phone as a remote",
            listOf(
                "Scan the code with a phone on the same Wi-Fi",
                "Pick a show or a channel and it plays on the TV",
            ),
        ),
    )
}

@Composable
fun TourDialog(remoteAddress: String?, onClose: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    val p = Tour.pages[page]
    val last = page == Tour.pages.lastIndex
    val nextFocus = remember { FocusRequester() }
    LaunchedEffect(page) { runCatching { nextFocus.requestFocus() } }

    DialogCard(width = 520.dp) {
        // Where you are: 1 of 4 dots.
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 12.dp)) {
            Tour.pages.indices.forEach { i ->
                Box(
                    Modifier.size(8.dp).clip(CircleShape)
                        .background(if (i == page) Palette.Accent else DialogStyle.Rest)
                )
            }
        }
        Text(p.title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text)
        Spacer(Modifier.height(10.dp))
        p.lines.forEach { line ->
            Text("•  " + tr(line), fontSize = 16.sp, color = Palette.TextDim, modifier = Modifier.padding(vertical = 3.dp))
        }
        if (last && remoteAddress != null) {
            val qr = remember(remoteAddress) { io.github.axon07.channelbox.system.PhoneLink.qrCode(remoteAddress) }
            Box(
                Modifier.padding(top = 12.dp).clip(RoundedCornerShape(10.dp)).background(Color.White).padding(8.dp)
            ) {
                Image(
                    bitmap = qr.asImageBitmap(),
                    contentDescription = "QR code",
                    filterQuality = FilterQuality.None,
                    modifier = Modifier.size(150.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton(
                if (last) "Start watching" else "Next",
                primary = true,
                modifier = Modifier.focusRequester(nextFocus),
            ) { if (last) onClose() else page++ }
            if (page > 0) PillButton("Back") { page-- }
            if (!last) {
                Spacer(Modifier.width(8.dp))
                PillButton("Skip") { onClose() }
            }
        }
        Text(
            "You can open this again in Settings",
            fontSize = 12.sp, color = Palette.TextDim, modifier = Modifier.padding(top = 10.dp),
        )
    }
}

/** Linking TVs (multi-TV sync): which step is on screen. */
sealed interface SyncStep {
    data object Menu : SyncStep
    data class Code(val code: String) : SyncStep
    data object Enter : SyncStep
    data object Searching : SyncStep
    data class Result(val message: String) : SyncStep
}

@Composable
fun SyncDialogs(vm: TvViewModel, step: SyncStep) {
    val peers = remember(step) { vm.sync.peers() }
    when (step) {
        SyncStep.Menu -> ActionDialog(
            title = tr("Link TVs"),
            subtitle = if (peers.isEmpty()) tr("Profiles and where each person stopped follow them to the other TV. Favourites stay on each TV.")
            else tr("Linked with: {}").replace("{}", peers.joinToString(", ") { it.name }),
            actions = buildList {
                add(DialogAction(tr("Show a code on this TV")) { vm.syncShowCode() })
                add(DialogAction(tr("Type the code from the other TV")) { vm.syncStep.value = SyncStep.Enter })
                if (peers.isNotEmpty()) add(DialogAction(tr("Unlink all TVs")) { vm.syncUnlink() })
                add(DialogAction(tr("Close")) { vm.syncStep.value = null })
            },
        )
        is SyncStep.Code -> ActionDialog(
            title = step.code.chunked(3).joinToString(" "),
            subtitle = tr("On the other TV: Settings → Link TVs → Type the code. It works for 10 minutes."),
            actions = listOf(DialogAction(tr("Done")) { vm.syncStep.value = null }),
        )
        SyncStep.Enter -> TextInputDialog(
            title = tr("Code shown on the other TV"), initial = "", hint = "123456", numeric = true,
            onSave = { vm.syncJoin(it) }, onCancel = { vm.syncStep.value = SyncStep.Menu },
        )
        SyncStep.Searching -> ActionDialog(
            title = tr("Looking for the other TV…"), subtitle = tr("Both TVs must be on the same home network"),
            actions = listOf(DialogAction(tr("Cancel")) { vm.syncStep.value = null }),
        )
        is SyncStep.Result -> ActionDialog(
            title = step.message, subtitle = null,
            actions = listOf(DialogAction(tr("OK")) { vm.syncStep.value = null }),
        )
    }
}
