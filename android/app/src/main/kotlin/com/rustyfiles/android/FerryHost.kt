package com.rustyfiles.android

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.edit
import com.rustyfiles.core.Failure
import com.rustyfiles.core.Ferry
import com.rustyfiles.core.FerryConfig
import com.rustyfiles.core.FerryException
import com.rustyfiles.core.FerryLink
import com.rustyfiles.core.FerryListener
import com.rustyfiles.core.FerryOffer
import com.rustyfiles.core.FerryPeer
import com.rustyfiles.core.FerryResult
import com.rustyfiles.core.FerrySpeed
import com.rustyfiles.core.FerryStatus
import com.rustyfiles.core.FerryVisibility
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A pairing that waits for the user: both devices show [code]. */
data class Pairing(val peer: String, val name: String, val code: String)

/**
 * Ferry on this phone: sends files to rustyfiles on the devices nearby and takes theirs. It runs while the app is on the screen or
 * something is on its way: listening for the network's announcements all day would cost the battery.
 * The core calls the listener's part from its own threads.
 */
@SuppressLint("StaticFieldLeak") // (the application's context)
object FerryHost : FerryListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Starting, stopping and asking the core happen here, one after the other: some of it waits for the network. */
    private val turn = Dispatchers.IO.limitedParallelism(1)
    private lateinit var app: Context
    private val settings by lazy { app.getSharedPreferences("ferry", Context.MODE_PRIVATE) }

    @Volatile private var core: Ferry? = null
    @Volatile private var onScreen = false
    @Volatile private var pageOpen = false

    /** What is on its way: the core's id, and ours in [Jobs]. */
    private val transfers = HashMap<ULong, Pair<Int, String>>()

    val on = MutableStateFlow(false)
    val visibility = MutableStateFlow(FerryVisibility.TRUSTED)
    val takesFromPaired = MutableStateFlow(true)
    val problem = MutableStateFlow<String?>(null)
    val peers = MutableStateFlow<List<FerryPeer>>(emptyList())

    /** The paired devices, here or not. */
    val paired = MutableStateFlow<List<FerryPeer>>(emptyList())
    val offers = MutableStateFlow<List<FerryOffer>>(emptyList())
    val pairing = MutableStateFlow<Pairing?>(null)

    /** Devices whose speed is being measured. */
    val measuring = MutableStateFlow<Set<String>>(emptySet())

    /** Something to tell at the bottom of the screen, until it is shown. */
    val news = MutableStateFlow<String?>(null)

    val inbox: File get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    val name: String get() = Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    fun init(context: Context) {
        app = context.applicationContext
        on.value = settings.getBoolean("on", false)
        takesFromPaired.value = settings.getBoolean("takes", true)
        if (settings.getBoolean("hidden", false)) visibility.value = FerryVisibility.OFF
    }

    // ---- running or not

    fun shown() {
        onScreen = true
        sync()
    }

    fun hidden() {
        onScreen = false
        scope.launch {
            // (a look at another app does not end it)
            delay(60_000)
            sync()
        }
    }

    fun turn(on: Boolean) {
        this.on.value = on
        settings.edit { putBoolean("on", on) }
        sync()
    }

    fun takeFromPaired(yes: Boolean) {
        takesFromPaired.value = yes
        settings.edit { putBoolean("takes", yes) }
        // (the core is told at its start)
        scope.launch(turn) { stop() }
        sync()
    }

    /** "Everyone" ends by itself after ten minutes and is not kept for the next start. */
    fun showTo(who: FerryVisibility) {
        visibility.value = who
        settings.edit { putBoolean("hidden", who == FerryVisibility.OFF) }
        applyVisibility()
    }

    /** While Ferry's page is open every device can see this one, or a new one could not be paired; as on the desktop. */
    fun page(open: Boolean) {
        pageOpen = open
        applyVisibility()
    }

    private fun applyVisibility() = ask {
        val chosen = visibility.value
        it.setVisibility(if (pageOpen && chosen == FerryVisibility.TRUSTED) FerryVisibility.EVERYONE else chosen)
    }

    private fun sync() {
        scope.launch(turn) {
            val wanted = on.value && (onScreen || synchronized(transfers) { transfers.isNotEmpty() })
            if (wanted && core == null && Storage.hasAccess(app)) start() else if (!wanted) stop()
        }
    }

    private fun start() {
        problem.value = null
        hold(true, multicast)
        try {
            core = Ferry.start(
                FerryConfig(
                    name = name, os = "android", stateDir = File(app.filesDir, "ferry").path, inbox = inbox.path,
                    autoAcceptTrusted = takesFromPaired.value, port = 0u, discovery = true, everyoneMinutes = 10u, localOnly = false,
                ),
                this,
            )
        } catch (e: FerryException) {
            hold(false, multicast)
            problem.value = textOf(e)
            return
        }
        applyVisibility()
        ask { it.setLink(FerryLink.WIFI, wifiSpeed()) }
        readPaired()
    }

    private fun stop() {
        val old = core ?: return
        core = null
        old.stop()
        old.close()
        hold(false, multicast)
        // (what was on its way ended with it, and the core tells nothing any more)
        synchronized(transfers) {
            for ((job, _) in transfers.values) Jobs.end(job, emptyList())
            transfers.clear()
            keepAwake(false)
        }
        peers.value = emptyList()
        offers.value = emptyList()
        pairing.value = null
        measuring.value = emptySet()
    }

    /** Off the screen's thread, and only when Ferry runs. */
    private fun ask(what: (Ferry) -> Unit) {
        scope.launch(turn) {
            val core = core ?: return@launch
            try {
                what(core)
            } catch (e: FerryException) {
                news.value = textOf(e)
            }
        }
    }

    private fun textOf(e: FerryException) = when (e) {
        is FerryException.Network -> e.detail
        is FerryException.UnknownPeer -> app.getString(R.string.ferry_gone)
        is FerryException.Io -> e.detail
    }

    private val wifi by lazy { app.getSystemService(WifiManager::class.java) }

    // Android keeps what is announced to the whole network from an app that does not ask for it
    private val multicast by lazy { wifi.createMulticastLock("ferry").apply { setReferenceCounted(false) } }

    // the screen may go off in the middle of a transfer: the network keeps its speed, and the phone stays awake for it
    @Suppress("DEPRECATION")
    private val fullSpeed by lazy { wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "rustyfiles:ferry").apply { setReferenceCounted(false) } }
    private val awake by lazy {
        app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rustyfiles:ferry").apply { setReferenceCounted(false) }
    }

    private fun hold(yes: Boolean, lock: WifiManager.MulticastLock) = runCatching { if (yes) lock.acquire() else lock.release() }

    private fun keepAwake(yes: Boolean) = runCatching {
        if (yes) {
            awake.acquire(6 * 60 * 60 * 1000L)
            fullSpeed.acquire()
        } else {
            awake.release()
            fullSpeed.release()
        }
    }

    /** What the Wi-Fi could do, Mbit/s; the other devices guess the speed from it until something was sent. 0: not known. */
    @Suppress("DEPRECATION")
    private fun wifiSpeed() = runCatching { wifi.connectionInfo.linkSpeed.coerceAtLeast(0).toUInt() }.getOrDefault(0u)

    // ---- what the user does

    fun refresh() = ask { it.refresh() }

    fun pair(peer: FerryPeer) = ask { it.pair(peer.id) }

    fun answer(pairing: Pairing, same: Boolean) {
        this.pairing.value = null
        ask { it.confirmPairing(pairing.peer, same) }
    }

    fun forget(peer: FerryPeer) {
        ask { it.forget(peer.id) }
        readPaired()
    }

    fun measure(peer: FerryPeer) = ask {
        measuring.update { all -> all + peer.id }
        try {
            it.measureSpeed(peer.id)
        } catch (e: FerryException) {
            measuring.update { all -> all - peer.id }
            throw e
        }
    }

    fun send(peer: FerryPeer, paths: List<String>) = ask {
        // (held until it is written down: the end of a short one may come first)
        synchronized(transfers) { begin(it.send(peer.id, paths), R.string.ferry_sending, peer.name, 0uL) }
    }

    fun answer(offer: FerryOffer, take: Boolean) {
        offers.update { all -> all - offer }
        ask {
            if (!take) return@ask it.reject(offer.id)
            synchronized(transfers) { begin(offer.transfer, R.string.ferry_receiving, offer.fromName, offer.totalBytes) }
            it.accept(offer.id, inbox.path)
        }
    }

    private fun begin(id: ULong, title: Int, name: String, total: ULong) {
        if (transfers.isEmpty()) keepAwake(true)
        transfers[id] = Jobs.begin(title, name, total) { ask { it.cancel(id) } } to name
    }

    private fun readPaired() = ask { paired.value = it.trusted() }

    // ---- what the core tells

    override fun peersChanged(peers: List<FerryPeer>) {
        this.peers.value = peers
        readPaired()
    }

    override fun offer(offer: FerryOffer) {
        offers.update { it + offer }
        scope.launch {
            // the sender gives up after three minutes
            delay(180_000)
            offers.update { it - offer }
        }
    }

    override fun receiving(offer: FerryOffer) {
        synchronized(transfers) { begin(offer.transfer, R.string.ferry_receiving, offer.fromName, offer.totalBytes) }
        if (offer.totalBytes > Storage.roomIn(inbox.path)) {
            ask { it.cancel(offer.transfer) }
            fail(offer.fromName, app.getString(R.string.ferry_no_room))
        }
    }

    override fun progress(transfer: ULong, done: ULong, total: ULong) {
        synchronized(transfers) { transfers[transfer] }?.let { (job, _) -> Jobs.progress(job, done, total) }
    }

    override fun finished(transfer: ULong, result: FerryResult) {
        val (job, name) = synchronized(transfers) {
            transfers.remove(transfer).also { if (transfers.isEmpty()) keepAwake(false) }
        } ?: return
        if (!result.ok && !result.cancelled) fail(name, result.error ?: app.getString(R.string.ferry_failed))
        if (result.ok) {
            val got = result.paths.size
            news.value = if (got > 0) app.resources.getQuantityString(R.plurals.ferry_received, got, got, name) else app.getString(R.string.ferry_sent, name)
        }
        Jobs.end(job, made = result.paths)
        if (!onScreen) sync()
    }

    private fun fail(name: String, why: String) = Jobs.failures.update { it + Failure(name, why) }

    override fun pairingCode(peer: String, code: String) {
        pairing.value = Pairing(peer, peers.value.find { it.id == peer }?.name ?: peer.take(8), code)
    }

    override fun paired(peer: String, ok: Boolean) {
        pairing.update { if (it?.peer == peer) null else it }
        news.value = app.getString(if (ok) R.string.ferry_paired else R.string.ferry_not_paired)
        readPaired()
    }

    override fun visibilityChanged(visibility: FerryVisibility) {
        this.visibility.value = visibility
    }

    override fun status(status: FerryStatus) {
        problem.value = (status as? FerryStatus.DiscoveryUnavailable)?.reason
    }

    override fun speedMeasured(peer: String, result: FerrySpeed) {
        measuring.update { it - peer }
        news.value = if (result.ok) app.getString(R.string.ferry_speed, mbs(result.upBps), mbs(result.downBps)) else result.error
    }
}

/** Bytes a second as whole MB/s, or with one digit while it is slow. */
fun mbs(bytes: ULong): String = (bytes.toDouble() / 1e6).let { if (it < 10) "%.1f MB/s".format(it) else "%.0f MB/s".format(it) }
