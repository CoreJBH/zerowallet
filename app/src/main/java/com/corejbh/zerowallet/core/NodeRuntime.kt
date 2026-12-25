package com.corejbh.zerowallet.core

import com.corejbh.zerowallet.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.BackgroundSyncConfig
import org.lightningdevkit.ldknode.Builder
import org.lightningdevkit.ldknode.EsploraSyncConfig
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.LogLevel
import org.lightningdevkit.ldknode.Node
import java.io.File

/**
 * The wallet layer's node half: one ldk-node on this phone, built, started, watched and
 * stopped - and the sync that turns it into [WalletState].
 *
 * There is no backend, no LSP and no custodial service in this path: the node talks to the
 * Bitcoin network through Esplora and to Lightning peers directly over TCP. There is no
 * foreground service either, so the node lives exactly as long as this process does, and
 * coming back to the screen is what brings it back.
 *
 * Every start and stop takes [WalletCore.nodeMutex]; nothing here reads the node outside it.
 */
internal class NodeRuntime(
    private val core: WalletCore,
    private val market: MarketLayer
) {

    // ---------------------------------------------------------------- lifecycle

    /**
     * Called when the wallet comes back to the screen.
     *
     * Android freezes or kills the process while the app is in the background, and a start
     * that failed leaves nothing running. There is no foreground service (the wallet shows
     * nothing in the notification bar), so coming back either brings a dead node back — as
     * long as the user did not stop it themselves — or, when it survived, quietly syncs it
     * instead of leaving the numbers from before the screen changed.
     */
    fun onAppForeground() {
        // The market loop stopped when the app left the screen; starting it again is what
        // makes the balance card's fiat figure current rather than an hour old.
        core.onScreen = true
        market.startLoop()
        val snapshot = core.snapshot
        when (core.lifecycle.foregroundAction(snapshot.seedPresent, snapshot.running, snapshot.starting)) {
            ForegroundAction.REFRESH -> core.scope.launch { refreshInternal(userInitiated = false) }
            ForegroundAction.START -> core.scope.launch {
                // The phrase is read from the Keystore again here - this function runs on the
                // lifecycle callback's thread, which is the main one, and a Keystore read
                // there is a main-thread stall right when the user is waiting for their
                // wallet, so it is done on the IO dispatcher like the rest of the node work.
                val seed = withContext(Dispatchers.IO) { core.seedOrNull() } ?: return@launch
                requestStart(seed)
            }
            ForegroundAction.NONE -> Unit
        }
    }

    /**
     * Called when the app leaves the screen (ON_STOP).
     *
     * No copy of the phrase is kept anywhere, so there is nothing to drop: every later read
     * goes back to the Keystore, and a key bound to the device lock asks for a fresh
     * authentication there, so backgrounding the app is never a free pass to the words. The
     * node keeps running: hiding the screen is not stopping the Lightning node.
     */
    /** Starts the price loop if the wallet is on screen; the wallet layer calls it at start. */
    fun startMarketLoop() = market.startLoop()

    fun onAppBackground() {
        // Nothing about the price changes while the screen is away, and a request every 60
        // seconds from a wallet that is not on screen costs battery and tells the price
        // endpoints the user's address for no reason at all. The loop starts again with the
        // first frame after the app comes back (onAppForeground).
        core.onScreen = false
        market.stopLoop()
    }

    // ------------------------------------------------------------------ start

    fun startNode(mnemonic: String, requestedAt: Long = core.walletEpoch.get()) {
        requestStart(mnemonic, requestedAt)
    }

    /**
     * Queues one start. A second request while a start is running or waiting is dropped: the
     * node coming up once is what the caller wants, not a restart loop.
     *
     * [requestedAt] is the wallet epoch this start was asked under. A start that waited for
     * the lock while the phrase was replaced (a wipe, or a restore) is dropped instead of
     * building a node on a phrase that is no longer the wallet's.
     */
    fun requestStart(mnemonic: String, requestedAt: Long = core.walletEpoch.get()) {
        core.lifecycle.onUserStart()
        core.prefs.nodeStoppedByUser = false
        if (core.queuedStarts.incrementAndGet() > 1) {
            core.queuedStarts.decrementAndGet()
            return
        }
        // Show "Starting" before the coroutine gets the lock, so a second tap or a second
        // resume sees a node on its way instead of a stopped one.
        core.update { it.copy(starting = true, busy = "Starting node", error = null) }
        core.scope.launch {
            var counted = true
            try {
                core.nodeMutex.withLock {
                    if (requestedAt != core.walletEpoch.get()) {
                        // The wallet was replaced while this start waited. The node that is
                        // here now is the new wallet's business, so this start ends quietly
                        // instead of building a node the wallet would have to throw away.
                        core.update { it.copy(starting = false, busy = null) }
                        return@withLock
                    }
                    startNodeLocked(mnemonic)
                    // Counted out while the lock is still held: whoever stops the node next
                    // and starts it again is not mistaken for a duplicate of this start.
                    core.queuedStarts.decrementAndGet()
                    counted = false
                }
            } finally {
                if (counted) core.queuedStarts.decrementAndGet()
            }
        }
    }

    fun stopNode() {
        core.lifecycle.onUserStop()
        core.prefs.nodeStoppedByUser = true
        core.scope.launch { stopNodeInternal(keepState = true) }
    }

    fun restartNode() {
        core.scope.launch {
            // The phrase may have to come back out of the Keystore, which is a blocking call:
            // this is reached from a button on the main thread.
            val seed = withContext(Dispatchers.IO) { core.seedOrNull() } ?: return@launch
            requestStart(seed)
        }
    }

    /**
     * Builds and starts the node; returns once it is running or has failed.
     *
     * Always a full replace: an existing node is stopped first, so a restart and a first
     * start take the same path. Callers already holding [WalletCore.nodeMutex] call this
     * directly.
     *
     * @return null when the node runs, otherwise the failure it ended with. The caller that
     * restores a channel backup needs it: whether the data it just put in place is kept or
     * rolled back depends on whether the start failed because the chain source is unreachable
     * or because the store itself could not be read.
     */
    suspend fun startNodeLocked(mnemonic: String): Throwable? {
        // Whether the store was opened by this start. Only then may a failed start seal it
        // again: a container that would not open must be left exactly as it is, or a failed
        // open would overwrite the one copy of the store with the leftovers it could not read.
        var storeOpened = false
        try {
            stopNodeLocked(keepState = true, nextStarting = true)
            core.update { it.copy(starting = true, busy = "Starting node", error = null) }

            val network = core.prefs.network
            // Before anything is built: a store left one rename away by an interrupted import
            // is put back, and the fragments of an import that never reached the swap are
            // cleared. Creating an empty directory here would hide the real store from the
            // node, which would then start as a wallet with no channels.
            recoverNodeDirs(network)
            // The store on disk is sealed whenever no node was running, so it is opened back
            // into the chain's directory before ldk-node is handed the path. A container that
            // will not open deletes nothing and stops the start with a sentence: an empty
            // node built over it would look like a wallet whose channels vanished.
            when (val opened = core.storeVault.open(network.id)) {
                is StoreOpenResult.Failed -> throw NodeStartFailure(
                    "The node store on this phone could not be opened: ${opened.detail}. " +
                        "Nothing was deleted. If you have a channel backup, restore it in Settings, under " +
                        "Lightning channel backup. Without one, wiping the wallet and restoring its " +
                        "phrase brings back the on-chain coins and gives up the channels."
                )
                else -> storeOpened = true
            }
            val dir = core.networkDir(network).apply { mkdirs() }
            val logFile = NodeLog.file(core.appContext).apply { parentFile?.mkdirs() }
            // Keep the on-device log bounded. The node is stopped here, so the file is
            // not being written while it is renamed. A release build writes no log at all,
            // so a file left by an earlier debug build is removed instead of kept.
            if (BuildConfig.DEBUG) {
                runCatching { NodeLog.rotateIfNeeded(logFile) }
            } else {
                runCatching { NodeLog.deleteAll(logFile) }
            }

            val started = startWithFallback(mnemonic, network, dir, logFile)
            adoptStartedNodeLocked(started, network)
            // The node's own background sync (`BackgroundSyncConfig`, every 30 seconds) starts
            // with its first pass the moment the node comes up. A sync from here at the same
            // instant lands on the wallet's lock while that pass holds it and comes back as a
            // wallet-operation failure, so this one waits for the background pass to land
            // first - the wallet's numbers are a moment later, not wrong.
            delay(SYNC_SETTLE_AFTER_START_MILLIS)
            // Already under the node lock here: the refreshing variant that takes it would
            // deadlock against this very start. And the start above already walked every
            // endpoint, so a sync failure here is not allowed to restart the node again.
            refreshLocked(userInitiated = false, allowChainSourceRecovery = false)
            return null
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            // The exception text can name the endpoint and the peers it was talking to, so it
            // is only written where a developer is watching. A release build keeps the user's
            // message and nothing else.
            WalletCore.warn(TAG, "Node start failed", t)
            runCatching { core.node?.stop() }
            runCatching { core.node?.destroy() }
            core.node = null
            core.activeEsploraUrl = null
            // No node is running any more, so the store this start had opened goes back to
            // being a sealed container.
            if (storeOpened) withContext(Dispatchers.IO) { sealStoresQuietly() }
            core.update {
                it.copy(
                    running = false,
                    starting = false,
                    busy = null,
                    activeEsploraUrl = null,
                    error = core.describe(t)
                )
            }
            return t
        } finally {
            // The node either runs or carries an error by now; never leave the UI stuck on
            // "Starting".
            if (core.snapshot.starting) core.update { it.copy(starting = false) }
        }
    }

    /**
     * Makes [started] the wallet's node: what runs, what it reads the chain from, what the
     * screen shows, and its event loop.
     *
     * Used by every path that brings a node up - a start, a network switch, a sync that moved
     * to another endpoint - so the snapshot is filled the same way whichever one it was.
     *
     * @param announceSwitch whether a move to a public fallback is said out loud. A node put
     * back on the endpoint it already had is not a move.
     */
    private fun adoptStartedNodeLocked(
        started: StartedNode,
        network: ChainNetwork,
        announceSwitch: Boolean = true
    ) {
        val built = started.node
        val savedEsplora = core.prefs.esploraUrl(network)
        core.node = built
        core.activeEsploraUrl = started.esploraUrl
        core.prefs.setLastWorkingEsplora(network, started.esploraUrl)

        val status = runCatching { built.status() }.getOrNull()
        val listening = runCatching { built.listeningAddresses() }.getOrNull()
        // Kept for a channel backup exported while this node is stopped (see
        // [BackupLayer.backupIdentity]).
        core.prefs.recordNodeIdentity(
            network,
            runCatching { built.nodeId() }.getOrDefault(""),
            -1
        )
        core.update {
            it.copy(
                network = network,
                esploraUrl = savedEsplora,
                activeEsploraUrl = started.esploraUrl,
                running = true,
                starting = false,
                busy = null,
                error = null,
                nodeId = runCatching { built.nodeId() }.getOrDefault(""),
                alias = runCatching { built.nodeAlias() }.getOrNull() ?: NODE_ALIAS,
                listeningAddresses = listening ?: emptyList(),
                bestHeight = status?.currentBestBlock?.height?.toInt()
                    ?.takeIf { height -> height > 0 } ?: it.bestHeight
            )
        }
        if (announceSwitch && started.esploraUrl != savedEsplora) {
            core.say(EsploraFallback.switchedMessage(savedEsplora, started.esploraUrl))
        }
        startEventLoop(built)
        market.startLoop()
    }

    /**
     * Starts the node on the first endpoint and listening setup that works.
     *
     * Two things can refuse a start and both are retried rather than reported as a dead
     * wallet:
     *
     * - **The chain source.** A feerate update that times out (`FeerateEstimationUpdateTimeout`)
     *   fails the whole start even though another public Esplora is a second away, so the
     *   saved endpoint is followed by the one that last worked here and the chain's other
     *   public endpoints. Endpoints the user entered themselves are never swapped for public
     *   ones; that start fails with a message instead of moving their addresses elsewhere.
     * - **The Lightning port.** Port 9735 is what makes inbound Lightning reachable, but it is
     *   also the one thing a phone can refuse: another node may hold it, or the OS may not
     *   allow the bind. The same endpoint is then tried once more without a listening address,
     *   so on-chain sync, sending and already-open channels keep working.
     *
     * A chain-source failure is not cured by dropping the port, so when another endpoint is
     * left to try it is tried next with the port rather than twice without it.
     */
    private fun startWithFallback(
        mnemonic: String,
        network: ChainNetwork,
        dir: File,
        logFile: File
    ): StartedNode {
        val saved = core.prefs.esploraUrl(network)
        val candidates = EsploraFallback.candidates(
            configured = saved,
            lastWorking = core.prefs.lastWorkingEsplora(network),
            fallbacks = network.publicEsploraUrls,
            allowFallbacks = EsploraFallback.isPublicEndpoint(saved, network.publicEsploraUrls)
        )
        var lastFailure: Throwable? = null
        for ((candidateIndex, esploraUrl) in candidates.withIndex()) {
            for ((index, address) in core.lifecycle.startAttempts().withIndex()) {
                try {
                    val built = buildAndStart(mnemonic, network, dir, logFile, address, esploraUrl)
                    if (index > 0) {
                        WalletCore.warn(TAG, "Node started without a listening address")
                        sayStartedWithoutPort()
                    }
                    return StartedNode(built, esploraUrl)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    lastFailure = t
                    WalletCore.warn(
                        TAG,
                        "Node start on $esploraUrl (${address ?: "no listening address"}) failed",
                        t
                    )
                    val moreEndpoints = candidateIndex < candidates.lastIndex
                    // A chain source that will not answer is not fixed by dropping the port.
                    if (moreEndpoints && EsploraFallback.isChainSourceFailure(t)) break
                    if (!core.lifecycle.shouldRetryWithoutListening(address)) break
                }
            }
        }
        val failure = lastFailure ?: IllegalStateException("The node could not be started")
        throw if (EsploraFallback.isChainSourceFailure(failure)) {
            NodeStartFailure(EsploraFallback.exhaustedMessage(candidates, failure))
        } else {
            failure
        }
    }

    /** Builds one node and starts it, or leaves nothing behind when it cannot start. */
    private fun buildAndStart(
        mnemonic: String,
        network: ChainNetwork,
        dir: File,
        logFile: File,
        listeningAddress: String?,
        esploraUrl: String
    ): Node {
        val builder = Builder()
        builder.setStorageDirPath(dir.absolutePath)
        builder.setNetwork(network.ldk)
        builder.setChainSourceEsplora(
            esploraUrl,
            EsploraSyncConfig(BackgroundSyncConfig(30uL, 20uL, 300uL))
        )
        builder.setEntropyBip39Mnemonic(Bip39.normalize(mnemonic), null)
        // The snapshot server belongs to the chain: the mainnet URL on signet or testnet
        // would hand this node a graph of another network. [GossipSource] picks the chain's
        // own server or none at all, and the option cannot override that.
        val rgsUrl = GossipSource.rgsUrlFor(network, core.prefs.rapidGossipSync)
        if (rgsUrl != null) {
            builder.setGossipSourceRgs(rgsUrl)
        } else {
            builder.setGossipSourceP2p()
        }
        if (listeningAddress != null) {
            // The alias goes in only on the attempt that binds the Lightning port, and it goes
            // in with it. ldk-node's `Builder::build()` runs `may_announce_channel`, which fails
            // with `MissingListeningAddresses` as soon as `node_alias` is set but
            // `listening_addresses` is not; the builder then returns
            // `BuildError::InvalidListeningAddresses` ("Given listening addresses are
            // invalid.") for a config that only wanted a name. Setting the alias on the
            // no-listening fallback therefore failed every fallback outright.
            //
            // A node that announces nothing needs no alias, so the fallback start sets
            // neither: it runs silently, and that is what lets it come up at all.
            runCatching { builder.setListeningAddresses(listOf(listeningAddress)) }
                .onSuccess { builder.setNodeAlias(NODE_ALIAS) }
        }
        // The node's own log file records addresses, peers and channel ids in plain text, and
        // nothing on a phone is needed to read it back. It is therefore written only in a
        // debug build; a release build starts the node with no filesystem logger at all, so
        // no such file is created or appended to.
        if (BuildConfig.DEBUG) {
            runCatching { builder.setFilesystemLogger(logFile.absolutePath, LogLevel.INFO) }
        }

        val built = builder.build()
        try {
            built.start()
        } catch (t: Throwable) {
            // A node that failed to come up still holds its storage files and its sockets.
            runCatching { built.stop() }
            runCatching { built.destroy() }
            throw t
        }
        return built
    }

    /** What the user is told when the node came up without the Lightning listening port. */
    private fun sayStartedWithoutPort() = core.say(
        "Port 9735 is not available, so the node is running without a public listening " +
            "address. Sending and receiving over open channels still work."
    )

    /**
     * Builds and starts one node on [esploraUrl], with the same listening-port fallback a
     * start has: the port first, then without it.
     *
     * A restart for a sync that moved to another endpoint (see [recoverSyncLocked]) uses this
     * instead of [startWithFallback]: the endpoints to try are already decided there, and the
     * one that just failed must not be the first thing tried again.
     */
    private fun startOnEndpointLocked(
        mnemonic: String,
        network: ChainNetwork,
        dir: File,
        logFile: File,
        esploraUrl: String
    ): Result<StartedNode> {
        var lastFailure: Throwable? = null
        for ((index, address) in core.lifecycle.startAttempts().withIndex()) {
            try {
                val built = buildAndStart(mnemonic, network, dir, logFile, address, esploraUrl)
                if (index > 0) {
                    WalletCore.warn(TAG, "Node restarted without a listening address")
                    sayStartedWithoutPort()
                }
                return Result.success(StartedNode(built, esploraUrl))
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                lastFailure = t
                WalletCore.warn(
                    TAG,
                    "Node restart on $esploraUrl (${address ?: "no listening address"}) failed",
                    t
                )
                if (!core.lifecycle.shouldRetryWithoutListening(address)) break
            }
        }
        return Result.failure(lastFailure ?: IllegalStateException("The node could not be started"))
    }

    // ------------------------------------------------------------------- stop

    private suspend fun stopNodeInternal(keepState: Boolean) {
        core.nodeMutex.withLock { stopNodeLocked(keepState) }
    }

    /**
     * Stops the node; callers already holding [WalletCore.nodeMutex] use this.
     *
     * [seal] puts the store back into its Keystore-sealed container once the node is down. It
     * is on for a stop that leaves the wallet down and off for a stop that is about to start
     * the node again, where the plaintext directory is what the next start and any backup
     * still being written need. A caller that reads the store itself (a backup export) turns
     * it off explicitly.
     */
    suspend fun stopNodeLocked(
        keepState: Boolean,
        nextStarting: Boolean = false,
        seal: Boolean = !nextStarting
    ) {
        val loop = core.eventJob
        core.eventJob = null
        loop?.cancel()
        // The event loop holds the node across a blocking `nextEventAsync()`. Destroying the
        // node while that call is still in flight is exactly the native use-after-free this
        // guard exists for, so the loop is given a moment to leave before the node goes.
        // The wait is bounded: a loop that will not stop is still cancelled below, and
        // stopping the node is the only way left to get it back.
        withTimeoutOrNull(EVENT_LOOP_STOP_MILLIS) { loop?.join() }
        val current = core.node
        core.node = null
        if (current != null) {
            withContext(Dispatchers.IO) {
                runCatching { current.stop() }
                runCatching { current.destroy() }
            }
            runCatching { NodeLog.rotateIfNeeded(NodeLog.file(core.appContext)) }
        }
        // The node has closed every file it had open; the store is now a thing to seal. A
        // seal that fails leaves the plaintext where it was, which is the state this wallet
        // had before the container existed.
        if (seal) withContext(Dispatchers.IO) { sealStoresQuietly() }
        core.update {
            it.copy(
                running = false,
                starting = nextStarting,
                syncing = false,
                busy = null,
                activeEsploraUrl = if (nextStarting) it.activeEsploraUrl else null,
                onchainTotalSats = if (keepState) it.onchainTotalSats else 0L,
                lightningBalanceSats = if (keepState) it.lightningBalanceSats else 0L
            )
        }
        if (!nextStarting) core.activeEsploraUrl = null
    }

    // ----------------------------------------------------------------- events

    private fun startEventLoop(n: Node) {
        core.eventJob?.cancel()
        core.eventJob = core.scope.launch {
            while (isActive) {
                val event = try {
                    n.nextEventAsync()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    if (!isActive) break
                    delay(1_000)
                    continue
                }
                handleEvent(event)
                runCatching { n.eventHandled() }
            }
        }
    }

    private fun handleEvent(event: Event) {
        when (event) {
            is Event.PaymentReceived -> {
                core.say("Payment received")
                scheduleRefresh()
            }
            is Event.PaymentClaimable -> scheduleRefresh()
            is Event.PaymentSuccessful -> {
                // A Lightning payment is only now settled; the send screen called it
                // "sending" until this event arrived.
                core.pendingLightning.remove(event.paymentId)
                core.say("Payment sent")
                scheduleRefresh()
            }
            is Event.PaymentFailed -> {
                core.pendingLightning.remove(event.paymentId)
                core.say("Payment failed")
                scheduleRefresh()
            }
            is Event.ChannelReady -> {
                core.say("Channel ready")
                core.channelStoreChanged()
                scheduleRefresh()
            }
            is Event.ChannelPending -> {
                core.channelStoreChanged()
                scheduleRefresh()
            }
            is Event.ChannelClosed -> {
                core.say("Channel closed")
                core.channelStoreChanged()
                scheduleRefresh()
            }
            else -> Unit
        }
    }

    /**
     * A refresh owed to a node event, coalesced.
     *
     * One payment raises several events in a row (`PaymentClaimable`, then
     * `PaymentSuccessful`, then the channel update), and each one used to queue its own
     * delayed refresh: several full syncs of which the last made the rest pointless. Each new
     * event replaces the refresh that is still waiting, so a burst settles into one sync.
     */
    private var pendingRefresh: Job? = null

    /** When this process last finished a `syncWallets()` that worked. */
    private var lastSyncSuccessMillis = 0L

    /**
     * When a moving-to-another-endpoint recovery may be tried again.
     *
     * A recovery that failed leaves the node on the endpoint it had, still failing to sync;
     * without this the next refresh would try the same two restarts, and every one after that.
     */
    private var syncRecoveryNotBeforeMillis = 0L

    private fun scheduleRefresh() {
        pendingRefresh?.cancel()
        pendingRefresh = core.scope.launch {
            delay(REFRESH_SETTLE_MILLIS)
            // The wait is over: from here this job is the sync itself, so it stops being the
            // pending one. A later event must not cancel a sync that is already talking to
            // the node; it schedules the next one instead.
            if (pendingRefresh === coroutineContext[Job]) pendingRefresh = null
            refreshInternal(userInitiated = false)
        }
    }

    // ------------------------------------------------------------------- sync

    fun refresh() {
        core.scope.launch { refreshInternal(userInitiated = true) }
    }

    /**
     * Reads the wallet from the node under [WalletCore.nodeMutex], so a stop, wipe or restart
     * cannot pull the node out from under the sync (a native use-after-free that crashes the
     * app).
     */
    private suspend fun refreshInternal(userInitiated: Boolean) = withContext(Dispatchers.IO) {
        core.nodeMutex.withLock { refreshLocked(userInitiated) }
    }

    /**
     * The body of a refresh; callers already hold [WalletCore.nodeMutex].
     *
     * @param allowChainSourceRecovery whether a failed `syncWallets()` may move the node to
     * another public endpoint. False for the refresh at the end of [startNodeLocked], whose
     * start already walked every endpoint that could be tried.
     */
    suspend fun refreshLocked(userInitiated: Boolean, allowChainSourceRecovery: Boolean = true) {
        var n = core.node ?: return
        if (core.snapshot.syncing) return
        core.update { it.copy(syncing = true) }
        val network = core.prefs.network
        try {
            var syncError = syncLocked(n)
            if (syncError != null && recentSyncSuccess()) {
                // A sync that worked a moment ago says the endpoint is answering, so this
                // failure is the two syncs meeting: the node's own background pass
                // (`BackgroundSyncConfig`: the on-chain wallet every 30 s, fee rates every
                // 300 s) and this call wait on the same wallet lock, and an endpoint that
                // rate-limits two scans at once answers 429. One more try after the pause
                // settles it without moving the wallet to another server at all.
                WalletCore.warn(TAG, "Sync failed right after a good one; retrying", syncError)
                delay(SYNC_CONTENTION_RETRY_MILLIS)
                syncError = syncLocked(n)
            }
            // A chain source that will not serve the sync is left for another public one by
            // rebuilding the node there; when that works the wallet is read from the new
            // node and there is no "Sync problem" left to show.
            if (syncError != null && allowChainSourceRecovery) {
                val recovered = recoverSyncLocked(network, syncError, userInitiated)
                when {
                    recovered == null -> Unit
                    recovered.node == null -> {
                        // Every endpoint refused and the node it had could not be brought
                        // back: nothing is running to read the wallet from.
                        core.update {
                            it.copy(
                                syncing = false,
                                running = false,
                                starting = false,
                                busy = null,
                                activeEsploraUrl = null,
                                error = core.describe(recovered.error ?: syncError)
                            )
                        }
                        if (userInitiated) {
                            core.say(
                                "Sync problem: " +
                                    core.describe(recovered.error ?: syncError)
                            )
                        }
                        return
                    }
                    else -> {
                        n = recovered.node
                        syncError = recovered.error
                        // A restart left "syncing" off; this refresh is still one.
                        core.update { it.copy(syncing = true) }
                    }
                }
            }
            if (syncError != null && userInitiated) {
                core.say("Sync problem: ${core.describe(syncError)}")
            }

            val channelsBefore = core.snapshot.channels
            val balances = runCatching { n.listBalances() }.getOrNull()
            // A read that failed is not an empty history: keep the rows the wallet already
            // shows instead of blanking them until the next successful read.
            val paymentsRead = runCatching { n.listPayments() }
            val channels = runCatching { n.listChannels() }.getOrDefault(emptyList())
            val peers = runCatching { n.listPeers() }.getOrDefault(emptyList())
            val status = runCatching { n.status() }.getOrNull()

            val pendingOnchain = balances?.pendingBalancesFromChannelClosures
                ?.sumOf { PaymentLayer.pendingSweepSats(it) } ?: 0L
            val rows = paymentsRead.getOrNull()?.map { PaymentLayer.toRow(it, core.notes) }
                ?.sortedByDescending { it.timestampSecs }

            core.update { previous ->
                previous.copy(
                    onchainTotalSats = balances?.totalOnchainBalanceSats?.toLong() ?: previous.onchainTotalSats,
                    onchainSpendableSats = balances?.spendableOnchainBalanceSats?.toLong() ?: previous.onchainSpendableSats,
                    onchainPendingSats = pendingOnchain,
                    lightningBalanceSats = balances?.totalLightningBalanceSats?.toLong() ?: previous.lightningBalanceSats,
                    payments = rows ?: previous.payments,
                    channels = channels.map { PaymentLayer.toChannelRow(it) },
                    peers = peers.map { PeerRow(it.nodeId, it.address, it.isConnected, it.isPersisted) },
                    bestHeight = status?.currentBestBlock?.height?.toInt()
                        ?.takeIf { height -> height > 0 } ?: previous.bestHeight,
                    lastSyncEpochSecs = if (syncError == null) {
                        System.currentTimeMillis() / 1000L
                    } else {
                        // A sync that failed learned nothing new: the timestamp keeps saying
                        // when the wallet was last actually synced instead of claiming now.
                        previous.lastSyncEpochSecs
                    },
                    running = true,
                    error = null
                )
            }
            // A channel that opened, closed or changed state is a store that moved; this is
            // what schedules an automatic backup. Compared on the rows the list already
            // builds, so nothing extra is read from the node.
            if (core.snapshot.channels != channelsBefore) core.channelStoreChanged()
            core.recordIdentityIfChanged(network)
            if (balances != null) {
                // Real numbers from a sync: they are what the next open shows while it waits.
                // A snapshot the Keystore could not seal is not written at all (see
                // Prefs.saveCachedWallet); the previous sealed one stays and keeps its date.
                core.prefs.saveCachedWallet(network, WalletCache.snapshotOf(core.snapshot))
            }
        } finally {
            core.update { it.copy(syncing = false) }
        }
    }

    /**
     * One `syncWallets()`; null when it worked.
     *
     * The moment of a good sync is kept because it is what tells a dead endpoint from two
     * syncs colliding on the wallet's lock (see [recentSyncSuccess]).
     */
    private fun syncLocked(node: Node): Throwable? {
        val failure = runCatching { node.syncWallets() }.exceptionOrNull()
        if (failure == null) lastSyncSuccessMillis = System.currentTimeMillis()
        return failure
    }

    /**
     * True when a sync worked within the last [SYNC_CONTENTION_WINDOW_MILLIS].
     *
     * An endpoint that answered that recently is not one that has gone away: a failure right
     * after it is far more likely the node's own background sync holding the wallet lock, or
     * the server limiting two scans in a row. Those are settled by trying once more on the
     * same node; only what survives that is treated as the endpoint's fault.
     */
    private fun recentSyncSuccess(): Boolean =
        lastSyncSuccessMillis > 0L &&
            System.currentTimeMillis() - lastSyncSuccessMillis < SYNC_CONTENTION_WINDOW_MILLIS

    /**
     * Moves a running node to another public endpoint after `syncWallets()` failed there, or
     * puts it back where it was when nothing answered.
     *
     * A node's chain source is fixed when it is built, so the only way off an endpoint that
     * will not serve a sync is to start the node again on another one. Returns null when the
     * node was left exactly as it was, and otherwise the node the wallet should now be read
     * from - which is null when every endpoint refused and the node it had could not be
     * brought back either.
     *
     * Nothing is attempted when:
     * - the endpoint in use, or the one the user saved, is not a built-in public one. Their
     *   own server is their choice, and a wallet's addresses do not go to a public server
     *   because that one was slow;
     * - the failure does not name the chain source at all ([EsploraFallback.isSyncRecoverable]);
     * - there is no other endpoint to try, or the Keystore will not open the phrase without
     *   the user, so no node can be rebuilt;
     * - a recovery ran less than [SYNC_RECOVERY_COOLDOWN_MILLIS] ago: a failed recovery would
     *   otherwise be repeated by every refresh that follows it, two node starts each time.
     */
    private suspend fun recoverSyncLocked(
        network: ChainNetwork,
        failure: Throwable,
        userInitiated: Boolean
    ): SyncOutcome? {
        if (System.currentTimeMillis() < syncRecoveryNotBeforeMillis) return null
        val saved = core.prefs.esploraUrl(network)
        val running = core.activeEsploraUrl ?: saved
        if (!EsploraFallback.isPublicEndpoint(saved, network.publicEsploraUrls)) return null
        if (!EsploraFallback.isPublicEndpoint(running, network.publicEsploraUrls)) return null
        if (!EsploraFallback.isSyncRecoverable(failure)) return null
        val candidates = EsploraFallback.recoveryCandidates(
            failed = running,
            fallbacks = network.publicEsploraUrls,
            allowFallbacks = true
        )
        if (candidates.isEmpty()) return null
        // A refresh the user asked for may open the phrase like any other of their actions; a
        // background one may not turn a Keystore that wants the device lock into the wallet's
        // lock screen over a sync nobody asked for.
        val mnemonic = (
            if (userInitiated) core.seedOrNull() else core.seedIfAvailable()
        ) ?: return null

        val dir = core.networkDir(network)
        val logFile = NodeLog.file(core.appContext)
        WalletCore.warn(TAG, "Sync failed on $running; trying ${candidates.size} other public endpoints", failure)
        // One storage directory holds one node: the old one goes before another is built.
        stopNodeLocked(keepState = true, nextStarting = true)
        var lastFailure: Throwable = failure
        for (url in candidates) {
            val started = startOnEndpointLocked(mnemonic, network, dir, logFile, url)
                .getOrElse { startFailure ->
                    lastFailure = startFailure
                    null
                } ?: continue
            adoptStartedNodeLocked(started, network)
            val retry = syncLocked(started.node)
            if (retry == null) {
                WalletCore.warn(TAG, "Sync recovered on $url")
                return SyncOutcome(started.node, null)
            }
            WalletCore.warn(TAG, "Sync on $url did not work either", retry)
            lastFailure = retry
            stopNodeLocked(keepState = true, nextStarting = true)
        }

        // Nothing answered. Put the node back on the endpoint it had, so a sync that failed
        // does not cost the user their running node as well - unless that will not start
        // either, which is a stopped node and has to be said.
        syncRecoveryNotBeforeMillis = System.currentTimeMillis() + SYNC_RECOVERY_COOLDOWN_MILLIS
        val restored = startOnEndpointLocked(mnemonic, network, dir, logFile, running)
        if (restored.isSuccess) {
            WalletCore.warn(TAG, "No endpoint served the sync; node back on $running", lastFailure)
            adoptStartedNodeLocked(restored.getOrThrow(), network, announceSwitch = false)
            return SyncOutcome(restored.getOrThrow().node, failure)
        }
        WalletCore.warn(TAG, "Sync recovery failed and the node did not come back", lastFailure)
        core.activeEsploraUrl = null
        core.update {
            it.copy(running = false, starting = false, busy = null, activeEsploraUrl = null)
        }
        return SyncOutcome(null, lastFailure)
    }

    /** The endpoint fee estimates are read from: the one the node runs on, or the saved one. */
    fun currentEsploraUrl(network: ChainNetwork): String =
        core.currentEsploraUrl(network)

    // --------------------------------------------------------------- settings

    fun switchNetwork(network: ChainNetwork) {
        if (network == core.prefs.network) return
        core.scope.launch {
            val seed = core.nodeMutex.withLock {
                stopNodeLocked(keepState = false)
                core.prefs.network = network
                core.update {
                    it.copy(
                        network = network,
                        esploraUrl = core.prefs.esploraUrl(network),
                        activeEsploraUrl = null,
                        // The saved option is read as "on" only for a chain that has a
                        // snapshot server, so the settings sheet never shows a switch that
                        // claims a source this chain cannot use.
                        rgsEnabled = core.prefs.rapidGossipSync && network.rgsSupported,
                        payments = emptyList(),
                        channels = emptyList(),
                        peers = emptyList(),
                        onchainTotalSats = 0L,
                        onchainSpendableSats = 0L,
                        onchainPendingSats = 0L,
                        lightningBalanceSats = 0L,
                        nodeId = "",
                        bestHeight = null,
                        lastSyncEpochSecs = null
                    )
                }
                // Show what this chain last looked like, if it was used before.
                core.update { WalletCache.applyTo(it, core.prefs.cachedWallet(network)) }
                // Read under the lock, and so off the caller's (main) thread: this was a
                // synchronous Keystore call on the settings sheet's thread.
                core.seedOrNull()
            }
            core.say("Switched to ${network.title}")
            if (seed != null) requestStart(seed)
        }
    }

    /**
     * Saves a new Esplora endpoint and, when the node is already running, restarts it right
     * away. The chain source is fixed when the node is built, so a saved URL only takes
     * effect on the next start: waiting for the user to find "Restart node" left people on
     * the slow endpoint they had just replaced.
     */
    fun setEsploraUrl(url: String?): Result<Unit> {
        val network = core.prefs.network
        val before = core.prefs.esploraUrl(network)
        // Which wallet this change belongs to. The restart is queued behind the node lock, and
        // a phrase that is replaced while it waits (a restore, a wipe) must not be started
        // again from here: the new wallet has its own start.
        val requestedAt = core.walletEpoch.get()
        val result = core.prefs.setEsploraUrl(network, url)
        result.onSuccess {
            val after = core.prefs.esploraUrl(network)
            core.update { it.copy(esploraUrl = after) }
            // This used to read the Keystore on the caller's thread - the settings sheet's,
            // which is the main one - and then take the node lock to do it. Both belong on
            // the IO dispatcher, under the same lock, so a stop, a wipe or a restore cannot
            // pull the node out from under the restart.
            core.scope.launch {
                val message = core.nodeMutex.withLock {
                    val seed = core.seedOrNull()
                    val replacing = requestedAt != core.walletEpoch.get()
                    val running = core.node != null && !core.snapshot.starting
                    when {
                        replacing -> {
                            // The wallet was replaced while this waited. Its store and its
                            // phrase are the new wallet's, which is started elsewhere.
                            "Esplora endpoint saved. It is used the next time the node starts."
                        }
                        esploraChangeNeedsRestart(before, after, running, seed != null) -> {
                            core.say("Esplora endpoint saved. Restarting the node to use it…")
                            startNodeLocked(seed!!)
                            if (core.snapshot.running) {
                                "Esplora endpoint saved and in use"
                            } else {
                                "Esplora endpoint saved. The node could not restart on it yet; " +
                                    "it is used when the node starts."
                            }
                        }
                        before != after ->
                            "Esplora endpoint saved. It is used the next time the node starts."
                        else -> "Esplora endpoint saved."
                    }
                }
                core.say(message)
            }
        }.onFailure { failure ->
            core.say(failure.message ?: "That endpoint could not be saved.")
        }
        return result
    }

    fun setRapidGossipSync(enabled: Boolean) {
        val network = core.snapshot.network
        // A chain with no snapshot server of its own is never pointed at another chain's.
        // The option stays a saved preference for the chains that have one.
        if (enabled && !network.rgsSupported) {
            core.update { it.copy(rgsEnabled = false) }
            core.say(
                "${network.title} has no Rapid Gossip Sync server, so the node keeps " +
                    "learning the network from peers."
            )
            return
        }
        core.prefs.rapidGossipSync = enabled
        core.update { it.copy(rgsEnabled = enabled) }
        core.say("Gossip source changed. Restart the node to apply it.")
    }

    fun setLockOnOpen(enabled: Boolean) {
        core.prefs.lockOnOpen = enabled
        core.update { it.copy(lockOnOpen = enabled) }
    }

    fun setScreenProtection(enabled: Boolean) {
        core.prefs.screenProtection = enabled
        core.update { it.copy(screenProtection = enabled) }
    }

    // ------------------------------------------------------------ node folders

    /**
     * Seals every chain's store on disk; a failure is logged and leaves the plaintext.
     *
     * A seal that failed is not hidden: the store is still readable in the clear, and a user
     * who believes it is sealed should hear otherwise. The message goes to the screen only
     * while one is there, so a stop in the background does not queue a toast nobody sees.
     */
    private fun sealStoresQuietly() {
        val failed = core.storeVault.sealAll()
        failed.forEach { networkId ->
            WalletCore.warn(TAG, "The node store of $networkId could not be sealed")
        }
        if (failed.isNotEmpty() && core.onScreen) {
            core.say("The node store could not be sealed on this phone. It stays readable to this app only.")
        }
    }

    /**
     * Puts a store back when a channel-backup import was interrupted, and clears what an
     * import that never reached the swap left behind.
     *
     * The import's own rollback covers a failure it lives through; a process killed between
     * the two renames does not. In that state this chain's directory is missing while its
     * whole store sits in `previous-<chain>-<stamp>`, and starting the node would quietly
     * make an empty one instead - a wallet that looks wiped with its funds still on disk. The
     * newest displaced store is renamed back, and every `incoming-` fragment (a backup that
     * was being written when the process died) is deleted: it was never the wallet.
     */
    fun recoverNodeDirs(network: ChainNetwork) {
        val root = core.ldkRoot()
        val dir = core.networkDir(network)
        val folders = root.list()?.filter { File(root, it).isDirectory }.orEmpty()
        // A sealed store means this chain's directory is expected to be missing; putting a
        // displaced folder back would race the container that holds the newer state.
        if (!dir.exists() && !core.storeVault.isSealed(network.id)) {
            val previous = NodeDirs.newestPrevious(folders, network.id)?.let { File(root, it) }
            if (previous != null && previous.renameTo(dir)) {
                WalletCore.warn(TAG, "Put ${previous.name} back as ${dir.name} after an interrupted import")
            }
        }
        NodeDirs.incomingDirs(folders).forEach { name ->
            runCatching { File(root, name).deleteRecursively() }
        }
    }

    companion object {
        private const val TAG = "PureWalletNode"

        /**
         * The name this node announces on the Lightning network.
         *
         * It is a label in the gossip graph, not a key: changing it costs nothing that can be
         * lost and is picked up on the next start. It was "purewallet" until the app was
         * renamed, and the old name made the wallet's own node unfindable by the name the
         * app uses everywhere else.
         */
        const val NODE_ALIAS = "zerowallet"

        /** How long a stopping node waits for its event loop to leave the native call. */
        private const val EVENT_LOOP_STOP_MILLIS = 2_000L

        /** How long a burst of node events is given to settle before one refresh runs. */
        private const val REFRESH_SETTLE_MILLIS = 1_500L

        /**
         * How long after a start the first sync waits: the node's background sync runs its own
         * first pass as it comes up, and two syncs on one wallet lock are what comes back as a
         * wallet-operation failure.
         */
        private const val SYNC_SETTLE_AFTER_START_MILLIS = 2_000L

        /** How long to wait before trying the same node's sync once more after it failed. */
        private const val SYNC_CONTENTION_RETRY_MILLIS = 1_500L

        /** How recent a good sync has to be for a failure to look like contention, not a dead endpoint. */
        private const val SYNC_CONTENTION_WINDOW_MILLIS = 120_000L

        /** How long after a recovery that found nothing another one is not attempted. */
        private const val SYNC_RECOVERY_COOLDOWN_MILLIS = 60_000L
    }
}

/** A node that came up, and the chain source it came up on. */
internal class StartedNode(val node: Node, val esploraUrl: String)

/**
 * What a sync-time fallback left for the refresh that asked for it: the node to read the
 * wallet from, and the sync error still standing.
 *
 * [node] is null when nothing is running any more, which the refresh reports instead of
 * reading a node that is gone.
 */
internal class SyncOutcome(val node: Node?, val error: Throwable?)
