package com.walletwatcher.app.core

import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-(profile, package, notificationKey) serialized notification delivery coordinator.
 *
 * Durability, backpressure & concurrency invariants:
 * - Processes POST / REMOVE / RETRY actions strictly in arrival order per stream key without
 *   holding coordinator locks across engine ingestion or store I/O.
 * - Captures [RestoreGateState.clearEpoch] synchronously at observation time (`submitPosted`) and
 *   passes `expectedClearEpoch` all the way to [LedgerEngine.ingestNotification]'s synchronized
 *   commit boundary so pre-clear observations can NEVER enter a freshly wiped ledger.
 * - Enforces BOTH strict RAM concurrency (`totalActivePending <= maxPendingDeliveries`) AND
 *   strict pure-RAM queue backlog (`totalQueuedBacklog <= maxQueuedBacklog`, default 2048,
 *   including oversized multi-line summaries) with ZERO plaintext notification files on disk:
 *   - Within the bounded RAM backlog, `ResumeSummary` batch cursors, `priorityRetryQueue`, and
 *     FIFO `capacityWaiters` guarantee zero silent drops and zero head-of-line deadlock even when
 *     `maxPendingDeliveries == 1`, without relying on system reposts.
 *   - Under extreme saturation where `totalQueuedBacklog + incomingCost > maxQueuedBacklog`, the
 *     coordinator NEVER drops silently: it records a bounded, persistent, visible gap alert via
 *     [onOverflowGap] (deferred cleanly across active restore barriers, retried on transient
 *     store failure, and coalesced by [gapLogCooldownMs]).
 * - `handleRemove` never cancels already-observed pending deliveries, and consecutive `REMOVE`
 *   events are deduplicated (and no-op on unknown streams) without unbounded queue growth.
 */
class NotificationDeliveryCoordinator(
    private val ingestFn: (RawNotification, Boolean, Long?) -> IngestAck,
    private val gateStateProvider: () -> RestoreGateState,
    private val addGateListener: ((RestoreGateState) -> Unit) -> RestoreGateState,
    private val removeGateListener: ((RestoreGateState) -> Unit) -> Unit,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
    private val summaryTtlMs: Long = DEFAULT_SUMMARY_TTL_MS,
    private val maxSummaryEntries: Int = MAX_SUMMARY_ENTRIES,
    private val maxPendingDeliveries: Int = MAX_PENDING_DELIVERIES,
    private val maxQueuedBacklog: Int = MAX_QUEUED_BACKLOG,
    private val gapLogCooldownMs: Long = GAP_LOG_COOLDOWN_MS,
    private val onOverflowGap: (reason: String, droppedCount: Int, expectedClearEpoch: Long) -> IngestAck = { _, _, _ -> IngestAck.DURABLE },
    private val executor: ScheduledExecutorService = defaultExecutor()
) {
    data class StreamKey(
        val profileKey: String,
        val appPackage: String,
        val notifKey: String
    )

    data class PostedNotificationEvent(
        val profileKey: String,
        val appPackage: String,
        val appName: String,
        val notifKey: String,
        val title: String,
        val content: String,
        val timestampMs: Long,
        val sourceType: String,
        val isGroupSummary: Boolean,
        val textLines: List<String>,
        val notifWhenMs: Long = 0L,
        val notifGroupKeyHash: String = ""
    )

    private sealed class StreamAction {
        data class Post(
            val event: PostedNotificationEvent,
            val bindGen: Long,
            val observedClearEpoch: Long
        ) : StreamAction()

        data class ResumeSummary(
            val event: PostedNotificationEvent,
            val remainingLines: List<String>,
            val nextLineOffset: Int,
            val bindGen: Long,
            val observedClearEpoch: Long
        ) : StreamAction()

        data class Remove(val bindGen: Long) : StreamAction()
    }

    private data class RetryTask(
        val receiptId: String,
        val bindGen: Long
    )

    private class PendingDelivery(
        val receiptId: String,
        val raw: RawNotification,
        val bindGen: Long,
        val clearEpoch: Long,
        val summaryLine: String?,
        var attachedToLiveSummary: Boolean,
        var waitingForGateOpen: Boolean = false,
        var failAttempt: Int = 0
    )

    private data class LiveSummaryState(
        val clearEpoch: Long,
        val liveLines: MutableList<String>,
        val confirmedLines: MutableList<String>,
        var updatedAtMs: Long
    )

    private class StreamQueueState {
        // Priority queue for retries that ALREADY own an activePending slot (drains before queue to avoid HOL deadlock).
        val priorityRetryQueue = ArrayDeque<RetryTask>()
        // Arrival-ordered RAM queue for Post / ResumeSummary / Remove actions.
        val queue = ArrayDeque<StreamAction>()
        var running: Boolean = false
        var waitingForCapacity: Boolean = false
        // All observations currently in-flight, queued for retry, or waiting on timer/gate.
        val activePending = LinkedHashMap<String, PendingDelivery>()
        val waitingRetryIds = LinkedHashSet<String>()
        var retryFuture: ScheduledFuture<*>? = null
    }

    private val lock = Any()
    private val streams = LinkedHashMap<StreamKey, StreamQueueState>()
    private val capacityWaiters = LinkedHashSet<StreamKey>()
    private val liveSummaries = LinkedHashMap<StreamKey, LiveSummaryState>()
    private val seqCounter = AtomicLong(0L)
    private var bindGeneration: Long = 0L
    private var bound: Boolean = false
    private var gateSubscribed: Boolean = false
    // Strictly monotonic high-water clearEpoch protected by [lock]: stale snapshots can NEVER
    // roll back epoch state or purge/overwrite newer-epoch POSTs, retries, summaries, or gaps.
    private var highWaterClearEpoch: Long = 0L

    // Bounded persistent gap-alert state (bound to ledger clearEpoch, survives same-process unbind/rebind
    // until durably persisted or superseded by clearAllData).
    private var pendingGapCount: Int = 0
    private var pendingGapReason: String? = null
    private var pendingGapClearEpoch: Long = -1L
    private var gapFlushScheduled: Boolean = false
    private var gapFlushFuture: ScheduledFuture<*>? = null
    private var lastGapAlertAtNanos: Long = Long.MIN_VALUE

    private val gateListener: (RestoreGateState) -> Unit = { state ->
        onRestoreGateChanged(state)
    }

    fun onListenerConnected(): Long {
        var shouldFlushGap = false
        val gen = synchronized(lock) {
            bindGeneration++
            bound = true
            if (pendingGapCount > 0 && !gapFlushScheduled) {
                gapFlushScheduled = true
                shouldFlushGap = true
            }
            bindGeneration
        }
        if (shouldFlushGap) {
            executor.execute { flushPendingGap() }
        }
        return gen
    }

    fun onListenerDisconnected(): Long {
        val futuresToCancel = mutableListOf<ScheduledFuture<*>>()
        val shouldUnsubscribe: Boolean
        val shouldFlushGapOnDisconnect: Boolean
        val newGen: Long
        synchronized(lock) {
            bindGeneration++
            newGen = bindGeneration
            bound = false
            for (st in streams.values) {
                st.retryFuture?.let { futuresToCancel.add(it) }
                st.retryFuture = null
                st.waitingRetryIds.clear()
                st.activePending.clear()
                st.priorityRetryQueue.clear()
                st.queue.clear()
                st.waitingForCapacity = false
            }
            capacityWaiters.clear()
            liveSummaries.clear()
            gapFlushFuture?.let { futuresToCancel.add(it) }
            gapFlushFuture = null
            if (pendingGapCount > 0) {
                // Keep pendingGapCount & gate subscription alive across same-process unbind so an
                // already-observed saturation gap is never silently dropped on listener disconnect.
                shouldUnsubscribe = false
                if (!gapFlushScheduled) {
                    gapFlushScheduled = true
                    shouldFlushGapOnDisconnect = true
                } else {
                    shouldFlushGapOnDisconnect = false
                }
            } else {
                gapFlushScheduled = false
                shouldFlushGapOnDisconnect = false
                shouldUnsubscribe = gateSubscribed
                gateSubscribed = false
            }
        }
        for (f in futuresToCancel) {
            runCatching { f.cancel(false) }
        }
        if (shouldUnsubscribe) {
            runCatching { removeGateListener(gateListener) }
        }
        if (shouldFlushGapOnDisconnect) {
            executor.execute { flushPendingGap(bypassCooldown = true) }
        }
        return newGen
    }

    fun currentBindGeneration(): Long = synchronized(lock) { bindGeneration }

    fun submitPosted(event: PostedNotificationEvent) {
        // Capture clearEpoch synchronously at observation time BEFORE enqueueing so a
        // queued POST can never adopt a newer clearEpoch after clearAllData().
        val observedClearEpoch = gateStateProvider().clearEpoch
        val key = StreamKey(event.profileKey, event.appPackage, event.notifKey)
        val incomingCost = postCost(event)

        var shouldScheduleStream = false
        var shouldScheduleGapFlush = false
        var needSubscribeGate = false
        val futuresToCancel = mutableListOf<ScheduledFuture<*>>()

        synchronized(lock) {
            if (!bound) return
            val prevHighWater = highWaterClearEpoch
            val effectiveEpoch = advanceClearEpochLocked(observedClearEpoch)
            if (observedClearEpoch < effectiveEpoch) {
                // Pre-clear observation arrived after clearEpoch already advanced -> discard safely.
                return
            }
            if (effectiveEpoch > prevHighWater) {
                purgeStaleEpochsLocked(effectiveEpoch, futuresToCancel)
            }
            val existingStream = streams[key]
            val tail = existingStream?.queue?.peekLast()
            val redundantSummaryTail = event.isGroupSummary &&
                tail is StreamAction.Post &&
                tail.observedClearEpoch == observedClearEpoch &&
                tail.bindGen == bindGeneration &&
                tail.event.isGroupSummary &&
                tail.event.textLines == event.textLines
            if (redundantSummaryTail) return

            if (totalQueuedBacklogLocked() + incomingCost <= maxQueuedBacklog) {
                val st = streams.getOrPut(key) { StreamQueueState() }
                st.queue.addLast(StreamAction.Post(event, bindGeneration, observedClearEpoch))
                if (!st.running && !st.waitingForCapacity) {
                    st.running = true
                    shouldScheduleStream = true
                }
            } else {
                // Hard RAM backlog cap reached: reject without overshooting RAM and record
                // a persistent, visible gap alert (never silent).
                recordOverflowGapLocked(
                    reason = "BACKLOG_SATURATED",
                    droppedCount = incomingCost,
                    clearEpoch = observedClearEpoch
                )
                if (!gateSubscribed) {
                    gateSubscribed = true
                    needSubscribeGate = true
                }
                if (!gapFlushScheduled) {
                    gapFlushScheduled = true
                    shouldScheduleGapFlush = true
                }
            }
        }

        for (f in futuresToCancel) {
            runCatching { f.cancel(false) }
        }
        if (needSubscribeGate) {
            val latestGate = addGateListener(gateListener)
            invalidateForClearEpoch(latestGate.clearEpoch)
        }
        if (shouldScheduleStream) {
            executor.execute { drainStream(key) }
        }
        if (shouldScheduleGapFlush) {
            executor.execute { flushPendingGap() }
        }
    }

    fun submitRemoved(profileKey: String, appPackage: String, notifKey: String) {
        val key = StreamKey(profileKey, appPackage, notifKey)
        var shouldScheduleStream = false

        synchronized(lock) {
            if (!bound) return
            val existing = streams[key]
            val hasLiveSummary = liveSummaries.containsKey(key)
            if (existing == null && !hasLiveSummary) {
                // No pending state or live summary for this stream -> clean no-op without allocating!
                return
            }
            val st = existing ?: streams.getOrPut(key) { StreamQueueState() }
            // Coalesce consecutive REMOVE events at tail so REMOVE queue can never grow unbounded.
            if (st.queue.peekLast() !is StreamAction.Remove) {
                st.queue.addLast(StreamAction.Remove(bindGeneration))
            }
            if (!st.running && !st.waitingForCapacity) {
                st.running = true
                shouldScheduleStream = true
            }
        }

        if (shouldScheduleStream) {
            executor.execute { drainStream(key) }
        }
    }

    internal fun pendingDeferredCount(): Int = synchronized(lock) {
        streams.values.sumOf { it.activePending.size }
    }

    internal fun backpressuredActionCount(): Int = synchronized(lock) {
        streams.values.sumOf { st ->
            st.queue.count { it is StreamAction.Post || it is StreamAction.ResumeSummary }
        }
    }

    internal fun queuedBacklogUnitsForTest(): Int = synchronized(lock) {
        totalQueuedBacklogLocked()
    }

    internal fun pendingGapCountForTest(): Int = synchronized(lock) {
        pendingGapCount
    }

    internal fun committedSummaryLinesForTest(key: StreamKey): List<String> = synchronized(lock) {
        liveSummaries[key]?.confirmedLines?.toList().orEmpty()
    }

    private fun postCost(event: PostedNotificationEvent): Int =
        if (event.isGroupSummary && event.textLines.isNotEmpty()) event.textLines.size else 1

    private fun actionCost(act: StreamAction): Int = when (act) {
        is StreamAction.Post -> postCost(act.event)
        is StreamAction.ResumeSummary -> act.remainingLines.size
        is StreamAction.Remove -> 0
    }

    private fun totalActivePendingLocked(): Int = streams.values.sumOf { it.activePending.size }

    private fun totalQueuedBacklogLocked(): Int = streams.values.sumOf { st ->
        st.queue.sumOf { actionCost(it) }
    }

    private fun advanceClearEpochLocked(observedEpoch: Long): Long {
        if (observedEpoch > highWaterClearEpoch) {
            highWaterClearEpoch = observedEpoch
        }
        return highWaterClearEpoch
    }

    private fun recordOverflowGapLocked(
        reason: String,
        droppedCount: Int,
        clearEpoch: Long
    ) {
        if (droppedCount <= 0) return
        if (clearEpoch < highWaterClearEpoch) return
        if (clearEpoch > highWaterClearEpoch) {
            highWaterClearEpoch = clearEpoch
        }
        if (pendingGapCount > 0 && clearEpoch < pendingGapClearEpoch) {
            return
        }
        if (pendingGapCount == 0 || clearEpoch > pendingGapClearEpoch) {
            pendingGapCount = droppedCount
            pendingGapReason = reason
            pendingGapClearEpoch = clearEpoch
        } else {
            pendingGapCount = (pendingGapCount.toLong() + droppedCount.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            if (pendingGapReason == null) pendingGapReason = reason
        }
    }

    private fun scheduleGapFlushIfNeeded(bypassCooldown: Boolean = false) {
        val shouldRun = synchronized(lock) {
            if (pendingGapCount <= 0 || gapFlushScheduled) {
                false
            } else {
                gapFlushScheduled = true
                true
            }
        }
        if (shouldRun) {
            executor.execute { flushPendingGap(bypassCooldown = bypassCooldown) }
        }
    }

    private fun flushPendingGap(bypassCooldown: Boolean = false) {
        var payload: Triple<String, Int, Long>? = null
        var retryAfterMs: Long? = null
        var needSubscribeGate = false
        var rescheduleWithFreshGate = false

        val gate = gateStateProvider()
        invalidateForClearEpoch(gate.clearEpoch)
        val nowNanos = System.nanoTime()

        synchronized(lock) {
            gapFlushScheduled = false
            val effectiveEpoch = advanceClearEpochLocked(gate.clearEpoch)
            if (pendingGapCount <= 0) {
                return@synchronized
            }
            if (pendingGapClearEpoch < effectiveEpoch) {
                pendingGapCount = 0
                pendingGapReason = null
                pendingGapClearEpoch = -1L
                return@synchronized
            }
            if (pendingGapClearEpoch > gate.clearEpoch) {
                // Stale gate snapshot predates a newer clearEpoch gap; re-run with a fresh snapshot
                // without clearing or touching the newer generation's pending gap.
                gapFlushScheduled = true
                rescheduleWithFreshGate = true
                return@synchronized
            }
            if (!gate.open) {
                // Defer gap persistence until restore barrier closes so restore cannot overwrite it.
                if (!gateSubscribed) {
                    gateSubscribed = true
                    needSubscribeGate = true
                }
                return@synchronized
            }
            if (!bypassCooldown && bound) {
                val cooldownNanos = TimeUnit.MILLISECONDS.toNanos(gapLogCooldownMs.coerceAtLeast(0L))
                val elapsedNanos = if (lastGapAlertAtNanos == Long.MIN_VALUE) cooldownNanos else (nowNanos - lastGapAlertAtNanos)
                if (elapsedNanos in 0L until cooldownNanos) {
                    val remainMs = TimeUnit.NANOSECONDS.toMillis(cooldownNanos - elapsedNanos) + 1L
                    retryAfterMs = remainMs.coerceAtLeast(1L)
                    return@synchronized
                }
            }
            val reason = pendingGapReason ?: "BACKLOG_SATURATED"
            val count = pendingGapCount
            val epoch = pendingGapClearEpoch
            pendingGapCount = 0
            pendingGapReason = null
            pendingGapClearEpoch = -1L
            payload = Triple(reason, count, epoch)
        }

        if (rescheduleWithFreshGate) {
            executor.execute { flushPendingGap(bypassCooldown = bypassCooldown) }
            return
        }

        if (needSubscribeGate) {
            val latestGate = addGateListener(gateListener)
            invalidateForClearEpoch(latestGate.clearEpoch)
            if (latestGate.open) {
                scheduleGapFlushIfNeeded(bypassCooldown = bypassCooldown)
            }
            return
        }

        retryAfterMs?.let { delay ->
            scheduleGapTimerIfNeeded(delay)
            return
        }

        val (reason, count, epoch) = payload ?: return
        val ack = runCatching { onOverflowGap(reason, count, epoch) }.getOrDefault(IngestAck.FAILED)
        when (ack) {
            IngestAck.DURABLE, IngestAck.FILTERED -> {
                val hasMoreAndUnbound = synchronized(lock) {
                    if (ack == IngestAck.DURABLE) {
                        lastGapAlertAtNanos = System.nanoTime()
                    }
                    (pendingGapCount > 0) to !bound
                }
                if (hasMoreAndUnbound.first) {
                    if (hasMoreAndUnbound.second) {
                        scheduleGapFlushIfNeeded(bypassCooldown = true)
                    } else {
                        scheduleGapTimerIfNeeded(gapLogCooldownMs.coerceAtLeast(1L))
                    }
                }
                maybeUnsubscribeGateIfIdle()
            }
            IngestAck.STALE_EPOCH -> {
                invalidateForClearEpoch(gateStateProvider().clearEpoch)
                maybeUnsubscribeGateIfIdle()
            }
            IngestAck.DEFERRED -> {
                val postGate = gateStateProvider()
                var needSubscribeAfterDefer = false
                var requeued = false
                synchronized(lock) {
                    val effectiveEpoch = advanceClearEpochLocked(postGate.clearEpoch)
                    if (epoch == effectiveEpoch) {
                        recordOverflowGapLocked(reason, count, epoch)
                        requeued = true
                        if (!gateSubscribed) {
                            gateSubscribed = true
                            needSubscribeAfterDefer = true
                        }
                    }
                }
                if (!requeued) {
                    invalidateForClearEpoch(postGate.clearEpoch)
                } else if (needSubscribeAfterDefer) {
                    val latestGate = addGateListener(gateListener)
                    invalidateForClearEpoch(latestGate.clearEpoch)
                    if (latestGate.open && latestGate.clearEpoch == epoch) {
                        scheduleGapFlushIfNeeded(bypassCooldown = bypassCooldown)
                    }
                } else if (postGate.open) {
                    scheduleGapFlushIfNeeded(bypassCooldown = bypassCooldown)
                }
            }
            IngestAck.FAILED -> {
                val postGate = gateStateProvider()
                val requeued = synchronized(lock) {
                    val effectiveEpoch = advanceClearEpochLocked(postGate.clearEpoch)
                    if (epoch == effectiveEpoch) {
                        recordOverflowGapLocked(reason, count, epoch)
                        true
                    } else {
                        false
                    }
                }
                if (requeued) {
                    scheduleGapTimerIfNeeded(gapLogCooldownMs.coerceAtLeast(1L))
                } else {
                    invalidateForClearEpoch(postGate.clearEpoch)
                }
            }
        }
    }

    private fun scheduleGapTimerIfNeeded(delayMs: Long) {
        synchronized(lock) {
            if (pendingGapCount <= 0 || gapFlushFuture != null) return
            gapFlushFuture = executor.schedule(
                {
                    val valid = synchronized(lock) {
                        gapFlushFuture = null
                        pendingGapCount > 0
                    }
                    if (valid) {
                        flushPendingGap()
                    }
                },
                delayMs.coerceAtLeast(1L),
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun drainStream(key: StreamKey) {
        while (true) {
            var retryTask: RetryTask? = null
            var action: StreamAction? = null
            var pausedForCapacity = false
            var needSubscribeForCapacity = false

            synchronized(lock) {
                val st = streams[key] ?: return
                if (!bound) {
                    st.running = false
                    return
                }
                if (st.priorityRetryQueue.isNotEmpty()) {
                    retryTask = st.priorityRetryQueue.removeFirst()
                } else if (st.queue.isEmpty()) {
                    st.running = false
                    st.waitingForCapacity = false
                    capacityWaiters.remove(key)
                    if (
                        st.activePending.isEmpty() &&
                        st.waitingRetryIds.isEmpty() &&
                        st.retryFuture == null
                    ) {
                        streams.remove(key)
                    }
                    return
                } else {
                    val head = st.queue.peekFirst()
                    val needsCapacitySlot = head is StreamAction.Post || head is StreamAction.ResumeSummary
                    if (needsCapacitySlot && totalActivePendingLocked() >= maxPendingDeliveries) {
                        st.waitingForCapacity = true
                        st.running = false
                        capacityWaiters.add(key)
                        pausedForCapacity = true
                        if (!gateSubscribed) {
                            gateSubscribed = true
                            needSubscribeForCapacity = true
                        }
                    } else {
                        st.waitingForCapacity = false
                        capacityWaiters.remove(key)
                        action = st.queue.removeFirst()
                    }
                }
            }

            if (pausedForCapacity) {
                if (needSubscribeForCapacity) {
                    val latestGate = addGateListener(gateListener)
                    invalidateForClearEpoch(latestGate.clearEpoch)
                }
                wakeCapacityPausedStreams()
                return
            }

            val rt = retryTask
            if (rt != null) {
                handleRetry(key, rt.receiptId, rt.bindGen)
                continue
            }

            when (val act = action) {
                is StreamAction.Remove -> handleRemove(key, act.bindGen)
                is StreamAction.Post -> handlePost(key, act.event, act.bindGen, act.observedClearEpoch)
                is StreamAction.ResumeSummary -> handleResumeSummary(key, act)
                null -> return
            }
        }
    }

    private fun handleRemove(key: StreamKey, actionBindGen: Long) {
        // Removing a status-bar notification clears only the live summary diff baseline and detaches
        // pending summary lines from live matching; already-observed financial events MUST continue
        // retrying to durability so swiping away a notification during restore/failure never loses data.
        synchronized(lock) {
            if (!bound || actionBindGen != bindGeneration) return
            liveSummaries.remove(key)
            val st = streams[key]
            if (st != null) {
                for (p in st.activePending.values) {
                    p.attachedToLiveSummary = false
                }
            }
        }
    }

    private fun handlePost(
        key: StreamKey,
        event: PostedNotificationEvent,
        actionBindGen: Long,
        observedClearEpoch: Long
    ) {
        val currentGate = gateStateProvider()
        if (currentGate.clearEpoch > observedClearEpoch) {
            invalidateForClearEpoch(currentGate.clearEpoch)
            return
        }
        val nowMs = nowProvider()
        var recordedGap = false
        val deliveries: List<PendingDelivery> = synchronized(lock) {
            if (!bound || actionBindGen != bindGeneration) return
            val effectiveEpoch = advanceClearEpochLocked(observedClearEpoch)
            if (observedClearEpoch < effectiveEpoch) return
            evictExpiredSummariesLocked(nowMs)
            val st = streams.getOrPut(key) { StreamQueueState() }

            val staleIds = st.activePending.values.filter { it.clearEpoch < effectiveEpoch }.map { it.receiptId }
            for (sid in staleIds) {
                st.activePending.remove(sid)
                st.waitingRetryIds.remove(sid)
            }

            val availableSlots = (maxPendingDeliveries - totalActivePendingLocked()).coerceAtLeast(0)
            if (availableSlots == 0) {
                val cost = postCost(event)
                if (totalQueuedBacklogLocked() + cost <= maxQueuedBacklog) {
                    st.queue.addFirst(StreamAction.Post(event, actionBindGen, observedClearEpoch))
                } else {
                    recordOverflowGapLocked("BACKLOG_SATURATED", cost, observedClearEpoch)
                    recordedGap = true
                }
                emptyList()
            } else if (event.isGroupSummary && event.textLines.isNotEmpty()) {
                val existingSummary = liveSummaries[key]
                val live = if (existingSummary != null && existingSummary.clearEpoch == observedClearEpoch) {
                    existingSummary
                } else {
                    LiveSummaryState(
                        clearEpoch = observedClearEpoch,
                        liveLines = mutableListOf(),
                        confirmedLines = mutableListOf(),
                        updatedAtMs = nowMs
                    ).also { liveSummaries[key] = it }
                }

                val remaining = event.textLines.toMutableList()
                val keptConfirmed = mutableListOf<String>()
                for (line in live.confirmedLines) {
                    if (remaining.remove(line)) {
                        keptConfirmed.add(line)
                    }
                }
                live.confirmedLines.clear()
                live.confirmedLines.addAll(keptConfirmed)

                for (p in st.activePending.values) {
                    if (p.attachedToLiveSummary && p.summaryLine != null) {
                        if (!remaining.remove(p.summaryLine)) {
                            p.attachedToLiveSummary = false
                        }
                    }
                }

                live.liveLines.clear()
                live.liveLines.addAll(event.textLines)
                live.updatedAtMs = nowMs
                enforceSummaryCapLocked()

                if (remaining.isEmpty()) {
                    emptyList()
                } else {
                    val (slice, hadGap) = allocateSummarySliceLocked(
                        st = st,
                        event = event,
                        lines = remaining,
                        startOffset = 0,
                        availableSlots = availableSlots,
                        actionBindGen = actionBindGen,
                        observedClearEpoch = observedClearEpoch
                    )
                    recordedGap = hadGap
                    slice
                }
            } else {
                val seq = seqCounter.incrementAndGet()
                val receiptId = "obs_${actionBindGen}_${seq}_${UUID.randomUUID().toString().take(8)}"
                val raw = RawNotification(
                    appPackage = event.appPackage,
                    appName = event.appName,
                    title = event.title.ifEmpty { event.appName },
                    content = event.content.ifEmpty { event.textLines.joinToString("；") },
                    timestampMs = event.timestampMs,
                    sourceType = event.sourceType,
                    isGroupSummary = false,
                    subMessages = emptyList(),
                    notificationId = event.notifKey,
                    fromSummary = false,
                    observationReceiptId = receiptId,
                    notifWhenMs = event.notifWhenMs,
                    notifGroupKeyHash = event.notifGroupKeyHash
                )
                val p = PendingDelivery(
                    receiptId = receiptId,
                    raw = raw,
                    bindGen = actionBindGen,
                    clearEpoch = observedClearEpoch,
                    summaryLine = null,
                    attachedToLiveSummary = false
                )
                st.activePending[receiptId] = p
                listOf(p)
            }
        }

        if (recordedGap) {
            scheduleGapFlushIfNeeded()
        }

        for (pending in deliveries) {
            attemptDelivery(key, pending)
        }
    }

    private fun handleResumeSummary(key: StreamKey, act: StreamAction.ResumeSummary) {
        val currentGate = gateStateProvider()
        if (currentGate.clearEpoch > act.observedClearEpoch) {
            invalidateForClearEpoch(currentGate.clearEpoch)
            return
        }
        var recordedGap = false
        val deliveries: List<PendingDelivery> = synchronized(lock) {
            if (!bound || act.bindGen != bindGeneration) return
            val effectiveEpoch = advanceClearEpochLocked(act.observedClearEpoch)
            if (act.observedClearEpoch < effectiveEpoch) return
            val st = streams.getOrPut(key) { StreamQueueState() }
            val availableSlots = (maxPendingDeliveries - totalActivePendingLocked()).coerceAtLeast(0)
            if (availableSlots == 0) {
                val cost = act.remainingLines.size
                if (totalQueuedBacklogLocked() + cost <= maxQueuedBacklog) {
                    st.queue.addFirst(act)
                } else {
                    recordOverflowGapLocked("BACKLOG_SATURATED", cost, act.observedClearEpoch)
                    recordedGap = true
                }
                emptyList()
            } else {
                val (slice, hadGap) = allocateSummarySliceLocked(
                    st = st,
                    event = act.event,
                    lines = act.remainingLines,
                    startOffset = act.nextLineOffset,
                    availableSlots = availableSlots,
                    actionBindGen = act.bindGen,
                    observedClearEpoch = act.observedClearEpoch
                )
                recordedGap = hadGap
                slice
            }
        }

        if (recordedGap) {
            scheduleGapFlushIfNeeded()
        }

        for (pending in deliveries) {
            attemptDelivery(key, pending)
        }
    }

    /**
     * Allocates up to [availableSlots] summary lines into `st.activePending` and preserves any
     * remaining lines at the front of `st.queue` if within `maxQueuedBacklog`, or records a
     * visible overflow gap if RAM backlog was concurrently saturated.
     */
    private fun allocateSummarySliceLocked(
        st: StreamQueueState,
        event: PostedNotificationEvent,
        lines: List<String>,
        startOffset: Int,
        availableSlots: Int,
        actionBindGen: Long,
        observedClearEpoch: Long
    ): Pair<List<PendingDelivery>, Boolean> {
        val takeCount = minOf(lines.size, availableSlots)
        val created = ArrayList<PendingDelivery>(takeCount)
        for (i in 0 until takeCount) {
            val line = lines[i]
            val offset = startOffset + i
            val seq = seqCounter.incrementAndGet()
            val receiptId = "obs_${actionBindGen}_${seq}_${UUID.randomUUID().toString().take(8)}"
            val raw = RawNotification(
                appPackage = event.appPackage,
                appName = event.appName,
                title = event.title.ifEmpty { event.appName },
                content = line,
                timestampMs = event.timestampMs + offset * 50L,
                sourceType = event.sourceType,
                isGroupSummary = false,
                subMessages = emptyList(),
                notificationId = "${event.notifKey}#s$seq",
                fromSummary = true,
                observationReceiptId = receiptId,
                notifWhenMs = event.notifWhenMs,
                notifGroupKeyHash = event.notifGroupKeyHash
            )
            val p = PendingDelivery(
                receiptId = receiptId,
                raw = raw,
                bindGen = actionBindGen,
                clearEpoch = observedClearEpoch,
                summaryLine = line,
                attachedToLiveSummary = true
            )
            st.activePending[receiptId] = p
            created.add(p)
        }
        var hadGap = false
        if (takeCount < lines.size) {
            val leftover = lines.subList(takeCount, lines.size).toList()
            if (totalQueuedBacklogLocked() + leftover.size <= maxQueuedBacklog) {
                st.queue.addFirst(
                    StreamAction.ResumeSummary(
                        event = event,
                        remainingLines = leftover,
                        nextLineOffset = startOffset + takeCount,
                        bindGen = actionBindGen,
                        observedClearEpoch = observedClearEpoch
                    )
                )
            } else {
                recordOverflowGapLocked("BACKLOG_SATURATED", leftover.size, observedClearEpoch)
                hadGap = true
            }
        }
        return created to hadGap
    }

    private fun handleRetry(key: StreamKey, receiptId: String, actionBindGen: Long) {
        val pending: PendingDelivery = synchronized(lock) {
            if (!bound || actionBindGen != bindGeneration) return
            val st = streams[key] ?: return
            val p = st.activePending[receiptId] ?: return
            if (p.bindGen != bindGeneration) {
                st.activePending.remove(receiptId)
                st.waitingRetryIds.remove(receiptId)
                return
            }
            p
        }
        attemptDelivery(key, pending)
    }

    private fun attemptDelivery(key: StreamKey, pending: PendingDelivery) {
        val preGate = gateStateProvider()
        if (preGate.clearEpoch > pending.clearEpoch) {
            invalidateForClearEpoch(preGate.clearEpoch)
            return
        }
        val stillBound = synchronized(lock) {
            val effectiveEpoch = advanceClearEpochLocked(preGate.clearEpoch)
            bound && pending.bindGen == bindGeneration &&
                pending.clearEpoch == effectiveEpoch &&
                streams[key]?.activePending?.containsKey(pending.receiptId) == true
        }
        if (!stillBound) {
            maybeUnsubscribeGateIfIdle()
            return
        }
        if (preGate.clearEpoch < pending.clearEpoch) {
            // Stale gate snapshot predates pending's epoch; re-check live gate before deciding open/closed.
            val freshGate = gateStateProvider()
            if (freshGate.clearEpoch > pending.clearEpoch) {
                invalidateForClearEpoch(freshGate.clearEpoch)
                return
            }
            if (!freshGate.open) {
                scheduleWaitingRetry(key, pending, waitingForGateOpen = true)
                return
            }
        } else if (!preGate.open) {
            scheduleWaitingRetry(key, pending, waitingForGateOpen = true)
            return
        }

        val ack = runCatching {
            ingestFn(pending.raw, false, pending.clearEpoch)
        }.getOrDefault(IngestAck.FAILED)

        processAck(key, pending, ack)
    }

    private fun processAck(
        key: StreamKey,
        pending: PendingDelivery,
        ack: IngestAck
    ) {
        when (ack) {
            IngestAck.DURABLE, IngestAck.FILTERED -> {
                val postGate = gateStateProvider()
                val nowMs = nowProvider()
                synchronized(lock) {
                    val effectiveEpoch = advanceClearEpochLocked(postGate.clearEpoch)
                    val st = streams[key]
                    st?.activePending?.remove(pending.receiptId)
                    st?.waitingRetryIds?.remove(pending.receiptId)
                    if (
                        bound &&
                        pending.bindGen == bindGeneration &&
                        pending.clearEpoch == effectiveEpoch &&
                        pending.attachedToLiveSummary &&
                        pending.summaryLine != null
                    ) {
                        val live = liveSummaries[key]
                        if (live != null && live.clearEpoch == pending.clearEpoch) {
                            val liveCount = live.liveLines.count { it == pending.summaryLine }
                            val confCount = live.confirmedLines.count { it == pending.summaryLine }
                            if (confCount < liveCount) {
                                live.confirmedLines.add(pending.summaryLine)
                                live.updatedAtMs = nowMs
                            }
                        }
                    }
                }
                // Slot freed -> actively wake capacity-paused streams!
                wakeCapacityPausedStreams()
                maybeUnsubscribeGateIfIdle()
            }
            IngestAck.STALE_EPOCH -> {
                synchronized(lock) {
                    val st = streams[key]
                    st?.activePending?.remove(pending.receiptId)
                    st?.waitingRetryIds?.remove(pending.receiptId)
                }
                invalidateForClearEpoch(gateStateProvider().clearEpoch)
                wakeCapacityPausedStreams()
            }
            IngestAck.DEFERRED -> {
                scheduleWaitingRetry(key, pending, waitingForGateOpen = true)
            }
            IngestAck.FAILED -> {
                scheduleWaitingRetry(key, pending, waitingForGateOpen = false)
            }
        }
    }

    private fun wakeCapacityPausedStreams() {
        val toSchedule = mutableListOf<StreamKey>()
        synchronized(lock) {
            if (!bound) return
            val available = (maxPendingDeliveries - totalActivePendingLocked()).coerceAtLeast(0)
            if (available == 0 || capacityWaiters.isEmpty()) return
            val it = capacityWaiters.iterator()
            var budget = available
            while (it.hasNext() && budget > 0) {
                val waiterKey = it.next()
                val st = streams[waiterKey]
                if (st == null || st.queue.isEmpty()) {
                    it.remove()
                    continue
                }
                it.remove()
                st.waitingForCapacity = false
                if (!st.running) {
                    st.running = true
                    toSchedule.add(waiterKey)
                    budget--
                }
            }
        }
        for (k in toSchedule) {
            executor.execute { drainStream(k) }
        }
    }

    private fun scheduleWaitingRetry(
        key: StreamKey,
        pending: PendingDelivery,
        waitingForGateOpen: Boolean
    ) {
        val delayMs: Long
        val needSubscribe: Boolean
        synchronized(lock) {
            if (!bound || pending.bindGen != bindGeneration) return
            if (pending.clearEpoch < highWaterClearEpoch) return
            val st = streams.getOrPut(key) { StreamQueueState() }
            if (!st.activePending.containsKey(pending.receiptId)) {
                st.activePending[pending.receiptId] = pending
            }
            pending.waitingForGateOpen = waitingForGateOpen
            if (!waitingForGateOpen) {
                pending.failAttempt = (pending.failAttempt + 1).coerceAtMost(retryDelaysMs.size)
                delayMs = retryDelaysMs[(pending.failAttempt - 1).coerceIn(0, retryDelaysMs.lastIndex)]
            } else {
                delayMs = retryDelaysMs.last()
            }
            st.waitingRetryIds.add(pending.receiptId)
            needSubscribe = !gateSubscribed
            if (needSubscribe) gateSubscribed = true
        }

        val latestGate = if (needSubscribe) {
            addGateListener(gateListener)
        } else {
            gateStateProvider()
        }
        if (latestGate.clearEpoch > pending.clearEpoch) {
            invalidateForClearEpoch(latestGate.clearEpoch)
            return
        }
        if (waitingForGateOpen && latestGate.open) {
            triggerRetryPass(key, fromGateOpen = true)
        } else {
            scheduleBackoffTimerIfNeeded(key, delayMs)
        }
    }

    private fun onRestoreGateChanged(state: RestoreGateState) {
        invalidateForClearEpoch(state.clearEpoch)
        if (!state.open) return
        val keysWithWaiting: List<StreamKey> = synchronized(lock) {
            if (!bound) emptyList()
            else streams.entries.filter { it.value.waitingRetryIds.isNotEmpty() }.map { it.key }
        }
        for (k in keysWithWaiting) {
            triggerRetryPass(k, fromGateOpen = true)
        }
        wakeCapacityPausedStreams()
        scheduleGapFlushIfNeeded()
    }

    private fun invalidateForClearEpoch(observedClearEpoch: Long) {
        val futuresToCancel = mutableListOf<ScheduledFuture<*>>()
        synchronized(lock) {
            val effectiveEpoch = advanceClearEpochLocked(observedClearEpoch)
            purgeStaleEpochsLocked(effectiveEpoch, futuresToCancel)
        }
        for (f in futuresToCancel) {
            runCatching { f.cancel(false) }
        }
        maybeUnsubscribeGateIfIdle()
    }

    private fun purgeStaleEpochsLocked(
        effectiveEpoch: Long,
        futuresToCancel: MutableList<ScheduledFuture<*>>
    ) {
        if (pendingGapCount > 0 && pendingGapClearEpoch < effectiveEpoch) {
            pendingGapCount = 0
            pendingGapReason = null
            pendingGapClearEpoch = -1L
            gapFlushFuture?.let { futuresToCancel.add(it) }
            gapFlushFuture = null
        }
        val summaryIt = liveSummaries.entries.iterator()
        while (summaryIt.hasNext()) {
            if (summaryIt.next().value.clearEpoch < effectiveEpoch) {
                summaryIt.remove()
            }
        }
        val streamIt = streams.entries.iterator()
        while (streamIt.hasNext()) {
            val (streamKey, st) = streamIt.next()
            val staleIds = st.activePending.values.filter { it.clearEpoch < effectiveEpoch }.map { it.receiptId }
            for (sid in staleIds) {
                st.activePending.remove(sid)
                st.waitingRetryIds.remove(sid)
            }
            val qIt = st.queue.iterator()
            while (qIt.hasNext()) {
                val act = qIt.next()
                val staleAction = when (act) {
                    is StreamAction.Post -> act.observedClearEpoch < effectiveEpoch
                    is StreamAction.ResumeSummary -> act.observedClearEpoch < effectiveEpoch
                    is StreamAction.Remove -> false
                }
                if (staleAction) {
                    qIt.remove()
                }
            }
            if (st.queue.isEmpty()) {
                st.waitingForCapacity = false
                capacityWaiters.remove(streamKey)
            }
            if (st.waitingRetryIds.isEmpty()) {
                st.retryFuture?.let { futuresToCancel.add(it) }
                st.retryFuture = null
            }
            if (
                !st.running &&
                st.queue.isEmpty() &&
                st.priorityRetryQueue.isEmpty() &&
                st.activePending.isEmpty() &&
                st.waitingRetryIds.isEmpty() &&
                st.retryFuture == null
            ) {
                streamIt.remove()
            }
        }
    }

    private fun triggerRetryPass(key: StreamKey, fromGateOpen: Boolean) {
        val currentGate = gateStateProvider()
        invalidateForClearEpoch(currentGate.clearEpoch)

        var futureToCancel: ScheduledFuture<*>? = null
        var needRearmDelayMs: Long? = null
        val shouldSchedule = synchronized(lock) {
            if (!bound) return
            val effectiveEpoch = advanceClearEpochLocked(currentGate.clearEpoch)
            val st = streams[key] ?: return
            if (st.waitingRetryIds.isEmpty()) return

            val toDispatch = mutableListOf<String>()
            val stillWaitingGate = mutableListOf<String>()
            val it = st.waitingRetryIds.iterator()
            while (it.hasNext()) {
                val id = it.next()
                val p = st.activePending[id]
                if (p == null || p.bindGen != bindGeneration || p.clearEpoch < effectiveEpoch) {
                    it.remove()
                    st.activePending.remove(id)
                } else if (p.waitingForGateOpen && (!currentGate.open || currentGate.clearEpoch < effectiveEpoch)) {
                    stillWaitingGate.add(id)
                } else {
                    it.remove()
                    toDispatch.add(id)
                }
            }

            if (fromGateOpen && st.waitingRetryIds.isEmpty()) {
                futureToCancel = st.retryFuture
                st.retryFuture = null
            } else if (stillWaitingGate.isNotEmpty() && st.retryFuture == null) {
                needRearmDelayMs = retryDelaysMs.last()
            }

            for (id in toDispatch) {
                st.priorityRetryQueue.addLast(RetryTask(id, bindGeneration))
            }
            if (st.priorityRetryQueue.isNotEmpty() && !st.running) {
                st.running = true
                true
            } else {
                false
            }
        }
        futureToCancel?.cancel(false)
        needRearmDelayMs?.let { scheduleBackoffTimerIfNeeded(key, it) }
        if (shouldSchedule) {
            executor.execute { drainStream(key) }
        }
        maybeUnsubscribeGateIfIdle()
    }

    private fun scheduleBackoffTimerIfNeeded(key: StreamKey, delayMs: Long) {
        synchronized(lock) {
            if (!bound) return
            val st = streams[key] ?: return
            if (st.waitingRetryIds.isEmpty() || st.retryFuture != null) return
            val genSnapshot = bindGeneration
            st.retryFuture = executor.schedule(
                {
                    val valid = synchronized(lock) {
                        val s = streams[key]
                        if (s != null) s.retryFuture = null
                        bound && genSnapshot == bindGeneration
                    }
                    if (valid) {
                        triggerRetryPass(key, fromGateOpen = false)
                    }
                },
                delayMs.coerceAtLeast(1L),
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun maybeUnsubscribeGateIfIdle() {
        val shouldUnsubscribe = synchronized(lock) {
            val anyPending = streams.values.any {
                it.activePending.isNotEmpty() ||
                    it.waitingRetryIds.isNotEmpty() ||
                    it.waitingForCapacity
            } || capacityWaiters.isNotEmpty() || pendingGapCount > 0
            if (!anyPending && gateSubscribed) {
                gateSubscribed = false
                true
            } else {
                false
            }
        }
        if (shouldUnsubscribe) {
            runCatching { removeGateListener(gateListener) }
        }
    }

    private fun evictExpiredSummariesLocked(nowMs: Long) {
        val it = liveSummaries.entries.iterator()
        while (it.hasNext()) {
            val age = nowMs - it.next().value.updatedAtMs
            if (age < 0L || age > summaryTtlMs) {
                it.remove()
            }
        }
        enforceSummaryCapLocked()
    }

    private fun enforceSummaryCapLocked() {
        while (liveSummaries.size > maxSummaryEntries) {
            val oldest = liveSummaries.keys.firstOrNull() ?: break
            liveSummaries.remove(oldest)
        }
    }

    companion object {
        private val DEFAULT_RETRY_DELAYS_MS = listOf(150L, 400L, 1_000L, 2_500L, 5_000L)
        private const val DEFAULT_SUMMARY_TTL_MS = 10 * 60 * 1000L
        private const val MAX_SUMMARY_ENTRIES = 128
        private const val MAX_PENDING_DELIVERIES = 256
        private const val MAX_QUEUED_BACKLOG = 2048
        private const val GAP_LOG_COOLDOWN_MS = 5_000L

        private fun defaultExecutor(): ScheduledExecutorService {
            return Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ww-notif-coordinator").apply { isDaemon = true }
            }
        }
    }
}
