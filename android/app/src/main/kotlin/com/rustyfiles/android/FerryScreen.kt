package com.rustyfiles.android

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rustyfiles.core.FerryOffer
import com.rustyfiles.core.FerryPeer
import com.rustyfiles.core.FerryVisibility

/** The devices nearby: to pair with, and to send [Browser.outgoing] to. */
@Composable
fun FerryScreen(b: Browser) {
    val on by FerryHost.on.collectAsStateWithLifecycle()
    val peers by FerryHost.peers.collectAsStateWithLifecycle()
    val paired by FerryHost.paired.collectAsStateWithLifecycle()
    val problem by FerryHost.problem.collectAsStateWithLifecycle()
    val visibility by FerryHost.visibility.collectAsStateWithLifecycle()
    val takes by FerryHost.takesFromPaired.collectAsStateWithLifecycle()
    val measuring by FerryHost.measuring.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        FerryHost.page(true)
        onDispose { FerryHost.page(false) }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { SwitchRow(R.string.ferry_use, stringResource(R.string.ferry_about), on, FerryHost::turn) }
        if (!on) return@LazyColumn
        if (b.outgoing.isNotEmpty()) item {
            ListItem(
                headlineContent = { Text(pluralStringResource(R.plurals.ferry_choose, b.outgoing.size, b.outgoing.size)) },
                leadingContent = { Lead(R.drawable.ic_send) },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.primaryContainer, headlineColor = MaterialTheme.colorScheme.onPrimaryContainer),
            )
        }
        problem?.let { item { Text(stringResource(R.string.ferry_problem, it), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) } }
        item { Heading(R.string.ferry_nearby) }
        if (peers.isEmpty()) item {
            Text(stringResource(R.string.ferry_looking), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(peers, { it.id }) { peer ->
            val send = b.outgoing.isNotEmpty()
            Device(peer, if (send) b::sendTo else if (peer.trusted) null else FerryHost::pair) {
                when {
                    peer.id in measuring -> CircularProgressIndicator(Modifier.padding(12.dp))
                    send -> TextButton({ b.sendTo(peer) }) { Text(stringResource(R.string.ferry_send)) }
                    !peer.trusted -> TextButton({ FerryHost.pair(peer) }) { Text(stringResource(R.string.ferry_pair)) }
                    else -> Menu { close ->
                        MenuEntry(R.drawable.ic_gauge, R.string.ferry_measure) { close(); FerryHost.measure(peer) }
                        MenuEntry(R.drawable.ic_x, R.string.ferry_forget) { close(); FerryHost.forget(peer) }
                    }
                }
            }
        }
        val away = paired.filter { p -> peers.none { it.id == p.id } }
        if (away.isNotEmpty()) item { Heading(R.string.ferry_away) }
        items(away, { it.id }) { peer ->
            Device(peer, null) { Menu { close -> MenuEntry(R.drawable.ic_x, R.string.ferry_forget) { close(); FerryHost.forget(peer) } } }
        }
        item { Heading(R.string.ferry_who) }
        for ((who, text) in listOf(
            FerryVisibility.TRUSTED to R.string.ferry_who_paired, FerryVisibility.EVERYONE to R.string.ferry_who_everyone, FerryVisibility.OFF to R.string.ferry_who_none,
        )) item {
            ListItem(
                headlineContent = { Text(stringResource(text)) }, leadingContent = { RadioButton(visibility == who, null) },
                modifier = Modifier.selectable(visibility == who, role = Role.RadioButton) { FerryHost.showTo(who) },
            )
        }
        item {
            Text(
                stringResource(R.string.ferry_page_seen, FerryHost.name), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item { SwitchRow(R.string.ferry_takes, stringResource(R.string.ferry_takes_about, FerryHost.inbox.name), takes, FerryHost::takeFromPaired) }
    }
}

@Composable
private fun SwitchRow(title: Int, about: String, on: Boolean, onChange: (Boolean) -> Unit) = ListItem(
    headlineContent = { Text(stringResource(title)) }, supportingContent = { Text(about) }, trailingContent = { Switch(on, null) },
    modifier = Modifier.toggleable(on, role = Role.Switch, onValueChange = onChange),
)

@Composable
private fun Device(peer: FerryPeer, onClick: ((FerryPeer) -> Unit)?, trailing: @Composable () -> Unit) {
    val about = listOfNotNull(
        when (peer.os) {
            "windows" -> "Windows"
            "macos" -> "macOS"
            "linux" -> "Linux"
            "android" -> "Android"
            else -> null
        },
        if (peer.trusted) stringResource(R.string.ferry_is_paired) else null,
        if (peer.estimateBps > 0uL) stringResource(R.string.ferry_about_speed, mbs(peer.estimateBps)) else null,
    ).joinToString("  ·  ")
    ListItem(
        headlineContent = { Text(peer.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, supportingContent = { Text(about) },
        leadingContent = { Lead(if (peer.os == "android") R.drawable.ic_wifi else R.drawable.ic_monitor) }, trailingContent = trailing,
        modifier = if (onClick != null) Modifier.clickable { onClick(peer) } else Modifier,
    )
}

/** What Ferry asks, wherever in the app the user is. */
@Composable
fun FerryDialogs() {
    val offers by FerryHost.offers.collectAsStateWithLifecycle()
    val pairing by FerryHost.pairing.collectAsStateWithLifecycle()
    pairing?.let { PairingDialog(it) } ?: offers.firstOrNull()?.let { OfferDialog(it) }
}

@Composable
private fun PairingDialog(pairing: Pairing) = AlertDialog(
    // (only a clear yes or no: a tap beside it is neither)
    onDismissRequest = {},
    title = { Text(stringResource(R.string.ferry_pair_with, pairing.name)) },
    text = {
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
            Text(stringResource(R.string.ferry_same_code))
            Text(pairing.code.chunked(3).joinToString(" "), style = MaterialTheme.typography.displaySmall)
        }
    },
    confirmButton = { TextButton({ FerryHost.answer(pairing, true) }) { Text(stringResource(R.string.ferry_code_same)) } },
    dismissButton = { TextButton({ FerryHost.answer(pairing, false) }) { Text(stringResource(R.string.ferry_code_differs)) } },
)

@Composable
private fun OfferDialog(offer: FerryOffer) {
    val context = LocalContext.current
    val fits = offer.totalBytes <= Storage.roomIn(FerryHost.inbox.path)
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.ferry_offer, offer.fromName)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (name in offer.names.take(5)) Text(name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                if (offer.names.size > 5) Text("+ ${offer.names.size - 5}")
                val files = offer.fileCount.coerceAtMost(Int.MAX_VALUE.toULong()).toInt()
                Text(
                    pluralStringResource(R.plurals.files, files, files) + "  ·  " + Formatter.formatShortFileSize(context, offer.totalBytes.toLong()),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!offer.trusted) Text(stringResource(R.string.ferry_stranger), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!fits) Text(stringResource(R.string.ferry_no_room), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton({ FerryHost.answer(offer, true) }, enabled = fits) { Text(stringResource(R.string.ferry_accept)) } },
        dismissButton = { TextButton({ FerryHost.answer(offer, false) }) { Text(stringResource(R.string.ferry_decline)) } },
    )
}
