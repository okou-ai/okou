package ai.okou.android.chat

import ai.okou.android.api.OkouJson
import ai.okou.android.api.generated.SessionOutputDelta
import com.google.gson.JsonObject as GsonJsonObject
import io.ably.pubsub.device.PubSubDevice
import io.ably.pubsub.http.Auth
import io.ably.pubsub.realtime.ChannelBase
import io.ably.pubsub.realtime.ChannelState
import io.ably.pubsub.realtime.ChannelStateListener
import io.ably.pubsub.realtime.CompletionListener
import io.ably.pubsub.realtime.ConnectionState
import io.ably.pubsub.realtime.PubSubRealtimeClient
import io.ably.pubsub.types.AblyException
import io.ably.pubsub.types.ErrorInfo
import io.ably.pubsub.util.Log
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val outputTime =
    Regex("\\d{4}-\\d{2}-\\d{2}T(?:[01]\\d|2[0-3]):[0-5]\\d(?::[0-5]\\d(?:\\.\\d+)?)?Z")

private fun defaultAblyClient(id: String, auth: Auth.TokenCallback): PubSubRealtimeClient =
    PubSubDevice.clientBuilder()
        .clientId(id)
        .autoConnect(false)
        .authCallback(auth)
        .logLevel(Log.NONE)
        .build()

/** Workspace-scoped Ably realtime transport; owns the SDK connection on Dispatchers.IO. */
class CanonicalRealtimeService(
    private val userId: String,
    private val workspaceId: String,
    private val token: suspend () -> String,
) : RealtimeService {
    override suspend fun observeRealtime(
        target: StateFlow<RunOutputTarget?>,
        output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
        observe: suspend (RealtimeSnapshot) -> Unit,
    ): Nothing =
        observeAblyRealtime(
            userId = userId,
            workspaceId = workspaceId,
            target = target,
            output = output,
            observe = observe,
            clientFactory = ::defaultAblyClient,
            token = token,
        )
}

internal suspend fun observeAblyRealtime(
    userId: String,
    workspaceId: String,
    target: StateFlow<RunOutputTarget?>,
    output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
    observe: suspend (RealtimeSnapshot) -> Unit,
    clientFactory: (String, Auth.TokenCallback) -> PubSubRealtimeClient = ::defaultAblyClient,
    token: suspend () -> String,
): Nothing =
    withContext(Dispatchers.IO) {
        AblyRealtimeConnection(
                userId = userId,
                workspaceId = workspaceId,
                context = currentCoroutineContext(),
                clientFactory = clientFactory,
                token = token,
            )
            .use { connection ->
                coroutineScope {
                    launch {
                        target.collectLatest { selected ->
                            if (selected != null)
                                connection.runOutput(selected).collect { signal ->
                                    withContext(Dispatchers.Main.immediate) {
                                        output(selected, signal)
                                    }
                                }
                        }
                    }
                    connection.state.collect {
                        val next = connection.takeObservation()
                        next.failure?.let { throw it }
                        withContext(Dispatchers.Main.immediate) { observe(next) }
                    }
                }
            }
    }

/** Generated wire type; validate refinements that Kotlin serialization cannot represent. */
internal fun decodeRunOutput(data: Any?): SessionOutputDelta {
    val text =
        when (data) {
            is String -> data
            is GsonJsonObject -> data.toString()
            else -> throw IllegalArgumentException("Expected session output JSON")
        }
    val document = OkouJson.parseToJsonElement(text).jsonObject
    require(
        listOf("threadId", "runId", "eventId", "runEventId", "createdAt", "delta").all {
            (document[it] as? JsonPrimitive)?.isString == true
        },
    )
    val index = document.getValue("chunkIndex").jsonPrimitive
    require(!index.isString)
    val number = requireNotNull(index.doubleOrNull)
    require(number in 0.0..9_007_199_254_740_991.0 && number % 1.0 == 0.0)
    // Web parses JSON numbers before validating integers, including 1.0 and 1e0.
    val value =
        OkouJson.decodeFromJsonElement<SessionOutputDelta>(
            JsonObject(document + ("chunkIndex" to JsonPrimitive(number.toLong()))),
        )
    require(listOf(value.threadId, value.runId, value.eventId).all(::isStrictUuid))
    require(value.runEventId.isNotEmpty())
    require(outputTime.matches(value.createdAt))
    val year = value.createdAt.substring(0, 4).toInt()
    val month = value.createdAt.substring(5, 7).toInt()
    val day = value.createdAt.substring(8, 10).toInt()
    val days =
        when (month) {
            1,
            3,
            5,
            7,
            8,
            10,
            12 -> 31
            4,
            6,
            9,
            11 -> 30
            2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
            else -> 0
        }
    require(day in 1..days)
    return value
}

/** Ably's callback is synchronous and runs on its authentication worker, never on Main. */
internal class RealtimeTokenBridge(
    parent: CoroutineContext,
    private val token: suspend () -> String,
    private val failed: (Exception) -> Unit,
) : Auth.TokenCallback, Closeable {
    private val job = SupervisorJob(parent[Job])

    override fun getTokenRequest(params: Auth.TokenParams?): Any =
        try {
            runBlocking(job + Dispatchers.IO) {
                ensureActive()
                token().also { require(it.isNotEmpty()) { "Realtime JWT must not be empty" } }
            }
        } catch (cancelled: CancellationException) {
            throw AblyException.fromThrowable(cancelled)
        } catch (error: Exception) {
            failed(error)
            // The owner can reopen the observation after this token request has ended.
            close()
            throw AblyException.fromThrowable(error)
        }

    override fun close() {
        job.cancel()
    }
}

/** Construct, observe and close on the workspace observation's IO coroutine. */
internal class AblyRealtimeConnection(
    private val userId: String,
    private val workspaceId: String,
    context: CoroutineContext,
    clientFactory: (String, Auth.TokenCallback) -> PubSubRealtimeClient = ::defaultAblyClient,
    token: suspend () -> String,
) : Closeable {
    private val mutable = MutableStateFlow(RealtimeSnapshot())
    val state = mutable.asStateFlow()
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private var pending = ChatChanges()
    private var connection = RealtimePhase.Connecting
    private var initialHandshake = true
    private val memberChannel = "user-org:$userId:$workspaceId:member"
    private val userOrgChannel = "user-org:$userId:$workspaceId"
    private val attachments =
        linkedMapOf(
            memberChannel to RealtimePhase.Connecting,
            "org:$workspaceId" to RealtimePhase.Connecting,
            userOrgChannel to RealtimePhase.Connecting,
        )
    private val tokens =
        RealtimeTokenBridge(context, token) { error ->
            synchronized(lock) {
                mutable.update { it.copy(phase = RealtimePhase.Unavailable, failure = error) }
            }
        }
    private val client =
        try {
            clientFactory(userId, tokens)
        } catch (error: Exception) {
            tokens.close()
            throw error
        }

    init {
        try {
            client.connection.on { change ->
                synchronized(lock) {
                    connection =
                        when (change.current) {
                            ConnectionState.connected -> RealtimePhase.Connected
                            ConnectionState.initialized,
                            ConnectionState.connecting -> RealtimePhase.Connecting
                            else -> RealtimePhase.Unavailable
                        }
                    publish(
                        change.current == ConnectionState.connected &&
                            change.previous != ConnectionState.connected,
                    )
                }
            }
            attachments.keys.forEach { name ->
                val channel = client.channels.get(name)
                channel.on { change ->
                    synchronized(lock) {
                        attachments[name] =
                            when (change.current) {
                                ChannelState.attached -> RealtimePhase.Connected
                                ChannelState.initialized,
                                ChannelState.attaching -> RealtimePhase.Connecting
                                else -> RealtimePhase.Unavailable
                            }
                        publish(change.current == ChannelState.attached && !change.resumed)
                    }
                }
                channel.subscribe { message ->
                    val changes =
                        when (message.name) {
                            "workspaceSkillsChanged" ->
                                if (name == userOrgChannel) ChatChanges(workspaceSkills = true)
                                else null
                            "personalInstructionsChanged" ->
                                if (name == memberChannel) ChatChanges(personalInstructions = true)
                                else null
                            "userPreferenceChanged" ->
                                if (name == memberChannel) preferenceChange(message.data) else null
                            "chatActionResolved" ->
                                if (name == memberChannel) actionResolution(message.data) else null
                            "wallet:changed" ->
                                if (
                                    name == memberChannel &&
                                        payloadString(message.data, "orgId") == workspaceId
                                )
                                    ChatChanges(wallet = true)
                                else null
                            "connector:changed" -> connectorChange(message.data)
                            "browserSessionChanged" -> browserSessionChange(message.data)
                            else -> chatChanges(message.name)
                        }
                    if (changes == null) return@subscribe
                    synchronized(lock) {
                        if (!closed.get()) {
                            pending += changes
                            mutable.update { it.copy(revision = it.revision + 1) }
                        }
                    }
                }
            }
            client.connect()
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    /** The sole observer drains every topic accumulated behind a conflated StateFlow wake-up. */
    fun takeObservation(): RealtimeSnapshot =
        synchronized(lock) {
            mutable.value.copy(changes = pending).also { pending = ChatChanges() }
        }

    private fun publish(invalidate: Boolean) {
        if (closed.get()) return
        val phase =
            when {
                connection == RealtimePhase.Unavailable ||
                    attachments.values.any { it == RealtimePhase.Unavailable } ->
                    RealtimePhase.Unavailable
                connection == RealtimePhase.Connected &&
                    attachments.values.all { it == RealtimePhase.Connected } ->
                    RealtimePhase.Connected
                else -> RealtimePhase.Connecting
            }
        // Foreground already requested startup sync. Do not emit an extra post-subscribe
        // resync on initial attach; only catch up on later discontinuities.
        if (initialHandshake && phase == RealtimePhase.Connecting) return
        val resync = if (initialHandshake) false else invalidate
        initialHandshake = false
        if (resync) pending += ChatChanges(resync = true)
        mutable.update {
            it.copy(
                phase = phase,
                revision = it.revision + if (resync) 1 else 0,
                // StateFlow is conflated. A later SDK callback cannot erase a canonical API
                // failure.
                failure = it.failure,
            )
        }
    }

    /** Lossless callback handoff, separate from conflated connection snapshots. */
    fun runOutput(target: RunOutputTarget): Flow<RunOutputSignal> = callbackFlow {
        check(!closed.get())
        val name = "run-output:$userId:$workspaceId:${target.runId}"
        val channel = client.channels.get(name)
        var attached = false
        fun offer(value: RunOutputSignal) {
            trySend(value)
        }
        val states = ChannelStateListener { change ->
            if (change.current == ChannelState.attached) {
                if (attached && !change.resumed) offer(RunOutputSignal.Discontinuity)
                attached = true
            } else if (change.current !in setOf(ChannelState.initialized, ChannelState.attaching)) {
                offer(RunOutputSignal.Discontinuity)
            }
        }
        val messages = ChannelBase.MessageListener { message ->
            val delta =
                try {
                    decodeRunOutput(message.data)
                } catch (_: Exception) {
                    return@MessageListener
                }
            offer(RunOutputSignal.Delta(delta))
        }
        try {
            channel.on(states)
            channel.subscribe(target.runId, messages)
            awaitClose()
        } finally {
            channel.unsubscribe(target.runId, messages)
            channel.off(states)
            // Wait for DETACHED before release: the SDK rejects release while detaching.
            // Bound offline cleanup so a backgrounded workspace can still close its client.
            withContext(NonCancellable) {
                val detached =
                    withTimeoutOrNull(5_000) {
                        suspendCancellableCoroutine { continuation ->
                            channel.detach(
                                object : CompletionListener {
                                    override fun onSuccess() {
                                        if (continuation.isActive) continuation.resume(true)
                                    }

                                    override fun onError(reason: ErrorInfo?) {
                                        if (continuation.isActive) continuation.resume(false)
                                    }
                                },
                            )
                        }
                    }
                if (
                    detached == true ||
                        channel.state in
                            setOf(
                                ChannelState.initialized,
                                ChannelState.detached,
                                ChannelState.failed,
                            )
                )
                    client.channels.release(name)
                // On timeout the observation's SDK retains the channel until its own close;
                // late completion callbacks cannot release a replacement subscription.
            }
        }
    }
    // Web queues every received payload. Do not discard valid data for a slow collector.
    .buffer(Channel.UNLIMITED)
        .catch { error ->
            if (error is CancellationException) throw error
            emit(RunOutputSignal.Discontinuity)
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        tokens.close()
        try {
            client.connection.off()
            attachments.keys.forEach { name ->
                client.channels.get(name).apply {
                    unsubscribe()
                    off()
                }
            }
        } finally {
            client.close()
        }
    }
}

internal fun connectorChange(data: Any?): ChatChanges? {
    val slug = payloadString(data, "connectorSlug")?.takeIf { it.isNotBlank() }
    if (slug != null) {
        val slugs = setOf(slug)
        return ChatChanges(
            connectorSlugs = slugs,
            mailConnectorSlugs =
                if (slug == "gmail" || slug == "outlook-mail") slugs else emptySet(),
        )
    }
    val customId =
        payloadString(data, "customConnectorId")?.takeIf { it.isNotBlank() } ?: return null
    return ChatChanges(connectorSlugs = setOf("custom:${customId.lowercase(Locale.ROOT)}"))
}

internal fun browserSessionChange(data: Any?): ChatChanges? {
    val threadId = payloadString(data, "threadId")?.takeIf(::isChatId) ?: return null
    return ChatChanges(browserSessionThreads = setOf(threadId.lowercase()))
}

private fun preferenceChange(data: Any?): ChatChanges? {
    val kinds = payloadObject(data)?.get("kinds") as? JsonArray ?: return null
    var model = false
    var image = false
    for (kind in kinds) {
        if (kind !is JsonPrimitive || !kind.isString) return null
        when (kind.content) {
            "defaultModel" -> model = true
            "defaultImageModel" -> image = true
        }
    }
    if (!model && !image) return null
    return ChatChanges(defaultModel = model, defaultImageModel = image)
}

private fun actionResolution(data: Any?): ChatChanges? {
    val payload = payloadObject(data) ?: return null
    val id = payload.string("actionId")?.takeIf(::isStrictUuid) ?: return null
    if (payload.size != 2 || payload.string("status").isNullOrEmpty()) return null
    return ChatChanges(resolvedActionIds = setOf(id.lowercase()))
}

private fun payloadString(data: Any?, field: String): String? = payloadObject(data)?.string(field)

private fun JsonObject.string(field: String): String? =
    (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun payloadObject(data: Any?): JsonObject? {
    val json =
        when (data) {
            is GsonJsonObject -> data.toString()
            is String -> data
            else -> return null
        }
    return runCatching { OkouJson.parseToJsonElement(json).jsonObject }.getOrNull()
}
