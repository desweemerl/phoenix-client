package phoenixclient

import co.touchlab.kermit.Logger
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import kotlinx.atomicfu.updateAndGet
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonElement
import phoenixclient.engine.*


enum class ConnectionState {
    CONNECTED,
    CONNECTING,
    DISCONNECTED,
}

class ClientState(
    val active: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
)

fun Flow<ClientState>.isConnected() = this.filter { it.connectionState == ConnectionState.CONNECTED }.map { true }
suspend fun Flow<ClientState>.waitConnected() = this.isConnected().first()

fun Flow<ClientState>.isConnecting() = this.filter { it.connectionState == ConnectionState.CONNECTING }.map { true }
suspend fun Flow<ClientState>.waitConnecting() = this.isConnecting().first()
fun Flow<ClientState>.isDisconnected() = this.filter { it.connectionState == ConnectionState.DISCONNECTED }.map { true }
suspend fun Flow<ClientState>.waitDisconnected() = this.isDisconnected().first()

fun Flow<ClientState>.isActive() = this.map { it.active }

interface Client {
    val state: Flow<ClientState>
    val messages: Flow<IncomingMessage>
    val active: Boolean

    fun connect(params: Map<String, String> = mapOf(), headers: Map<String, String> = mapOf())

    /**
     * Replaces the [params] and/or the [headers] (null: unchanged) of the next connection attempts, the reconnections
     * included, e.g. once a token is renewed. Both change together: an attempt never gets one without the other.
     */
    fun update(params: Map<String, String>? = null, headers: Map<String, String>? = null)

    suspend fun disconnect()

    suspend fun join(topic: String, payload: JsonElement = emptyPayload): Result<Channel>
    suspend fun join(topic: String, payload: JsonElement, timeout: DynamicTimeout): Result<Channel>
}

// Typed payloads: T must be @Serializable (or a Map, List, primitive...).
suspend inline fun <reified T> Client.join(topic: String, payload: T): Result<Channel> =
    join(topic, payloadOf(payload))

suspend inline fun <reified T> Client.join(topic: String, payload: T, noinline timeout: DynamicTimeout): Result<Channel> =
    join(topic, payloadOf(payload), timeout)

fun refGenerator(): () -> Long {
    // Atomic since messages are sent concurrently from several threads.
    val ref = atomic(0L)

    return {
        ref.updateAndGet { if (it == Long.MAX_VALUE) 0 else it + 1 }
    }
}

private data class ConnectionArgs(
    val params: Map<String, String> = mapOf(),
    val headers: Map<String, String> = mapOf(),
)

internal class ClientImpl(
    val path: String = DEFAULT_SOCKET_PATH,
    val retry: DynamicTimeout = DEFAULT_RETRY,
    val heartbeatInterval: Long = DEFAULT_HEARTBEAT_INTERVAL,
    val heartbeatTimeout: Long = DEFAULT_HEARTBEAT_TIMEOUT,
    private val defaultTimeout: Long = DEFAULT_TIMEOUT,
    private val connectTimeout: Long = DEFAULT_CONNECT_TIMEOUT,
    private val httpEngine: PhoenixHttpEngine,
    private val dispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope,
) : Client {
    private val logger = Logger.withTag("PhoenixClient.Client")

    // Manage message ref
    private val messageRef = refGenerator()

    // Channels storage, accessed from several threads (joins, reconnection, WebSocket callbacks).
    // The lock is held for map operations only, never across a suspension: iterate over a snapshot.
    private val channelsLock = SynchronizedObject()
    private val channels = mutableMapOf<String, ChannelImpl>()

    private fun channel(topic: String): ChannelImpl? = synchronized(channelsLock) { channels[topic] }

    private fun channelsSnapshot(): List<ChannelImpl> = synchronized(channelsLock) { channels.values.toList() }

    // Only removes the given channel: the topic may have been joined again meanwhile.
    private fun removeChannel(topic: String, channel: ChannelImpl) {
        synchronized(channelsLock) {
            if (channels[topic] === channel) {
                channels.remove(topic)
            }
        }
    }

    private val _state = MutableStateFlow(ClientState())
    override val state = _state.asStateFlow()
    override val active: Boolean
        get() = _state.value.active

    // Incoming messages. Buffers are unbounded so that a slow subscriber never causes messages to be dropped:
    // they are emitted from the WebSocket reader thread, which must not block (a subscriber may be waiting
    // for a reply that this thread has yet to read).
    private val _messages = MutableSharedFlow<IncomingMessage>(extraBufferCapacity = UNLIMITED)

    override val messages = _messages.asSharedFlow()

    // Requests waiting for their reply, by ref. send() registers before sending, so that a reply arriving right
    // away is not missed. Looking replies up by ref keeps the cost per reply constant, whatever the number of
    // requests in flight. The lock is not suspending: replies are dispatched from the WebSocket reader callback.
    private val pendingRepliesLock = SynchronizedObject()
    private val pendingReplies = mutableMapOf<String, CompletableDeferred<IncomingMessage>>()

    private fun registerReply(ref: String): CompletableDeferred<IncomingMessage> =
        CompletableDeferred<IncomingMessage>().also { reply ->
            synchronized(pendingRepliesLock) { pendingReplies[ref] = reply }
        }

    private fun unregisterReply(ref: String) {
        synchronized(pendingRepliesLock) { pendingReplies.remove(ref) }
    }

    private fun dispatchReply(message: IncomingMessage) {
        val ref = message.ref ?: return
        val reply = synchronized(pendingRepliesLock) { pendingReplies.remove(ref) }
        reply?.complete(message)
    }

    private var webSocketJob: Job? = null

    // Connection of this client on the engine, which may hold others. Null unless connected.
    private val connection = atomic<PhoenixWebSocketConnection?>(null)

    // Params and headers of the next connection attempt: given to connect(), replaced by update()
    private val connectionArgs = atomic(ConnectionArgs())

    private fun sendToWebSocket(message: OutgoingMessage): Result<Unit> =
        connection.value?.send(message) ?: Result.failure(BadActionException("WebSocket is not connected"))

    // Closes the connection of this client only: the engine reports DISCONNECTED once it is closed.
    private fun closeWebSocket() {
        connection.value?.close()
    }

    private fun setConnectionState(connectionState: ConnectionState) {
        logger.d { "New connection state '$connectionState'" }
        _state.update { ClientState(active = it.active, connectionState = connectionState) }
    }

    init {
        if (heartbeatInterval < defaultTimeout) {
            throw ConfigurationException(
                "heartbeatInterval $heartbeatInterval must be greater or equal to defaultTimeout $defaultTimeout"
            )
        }
    }

    private suspend fun send(
        topic: String,
        event: String,
        payload: JsonElement,
        timeout: DynamicTimeout,
        noReply: Boolean = false,
    ): Result<IncomingMessage?> {
        val channel = channel(topic)
        val isJoinEvent = event == "phx_join"
        val isLeaveEvent = event == "phx_leave"

        // No need to join a channel with the topic "phoenix" (heartbeat).
        if (
            (topic != "phoenix" && channel == null)
            || (channel?.isJoinedOnce == false && !isJoinEvent)
        ) {
            return Result.failure(
                BadActionException(
                    "channel with topic '$topic' was never joined. " +
                            "Join the channel before pushing message"
                )
            )
        }

        var result: Result<IncomingMessage?>? = null
        var attempt = 0

        while (true) {
            val currentTimeout: Long = timeout(attempt)
                ?: return Result.failure(TimeoutException("number of attempt ($attempt) exceeds limit"))

            val ref = messageRef().toString()

            try {
                withTimeout(currentTimeout) {
                    if (channel != null && channel.state.value != ChannelState.JOINED) {
                        if (isJoinEvent) {
                            if (state.value.connectionState != ConnectionState.CONNECTED) {
                                result = Result.failure(
                                    BadActionException("failed to join channel with topic '${channel.topic}' because WebSocket is not connected")
                                )
                                return@withTimeout
                            }
                        } else if (!isLeaveEvent) {
                            logger.d {
                                "Waiting for channel with topic '${channel.topic}' to join before sending " +
                                        "message with event='$event' and payload='$payload'"
                            }

                            channel.state.filter { it == ChannelState.JOINED }.first()
                        }
                    }

                    val joinRef = if (isJoinEvent) ref else channel?.joinRef
                    val outgoingMessage = OutgoingMessage(topic, event, payload, ref, joinRef)

                    if (noReply) {
                        sendToWebSocket(outgoingMessage)
                        result = Result.success(null)
                        return@withTimeout
                    }

                    val reply = registerReply(ref)

                    try {
                        sendToWebSocket(outgoingMessage)

                        val flows = arrayOf(
                            flow<Result<IncomingMessage>> { emit(Result.success(reply.await())) },
                            if (topic != "phoenix" && !isJoinEvent && !isLeaveEvent && channel != null) {
                                // The server drops the request if the channel crashed. Compare the join ref too:
                                // the state is a StateFlow, which may skip CLOSE/JOINING when the channel is
                                // rejoined before this subscription.
                                channel.state.filter {
                                    it != ChannelState.JOINED || channel.joinRef != joinRef
                                }.map {
                                    Result.failure<IncomingMessage>(ChannelException("Channel with topic '$topic' was closed"))
                                }
                            } else {
                                null
                            }
                        )

                        val flow = merge(*flows.filterNotNull().toTypedArray())
                        result = flow.first()
                    } finally {
                        // Also on timeout or failure: a late reply is then ignored.
                        unregisterReply(ref)
                    }

                    result?.getOrNull()?.let {
                        if (it.isError() || it.hasStatus("error")) {
                            result = Result.failure(ResponseException("get an error in request with ref '$ref'", it))
                        }
                    }
                }
            } catch (ex: TimeoutCancellationException) {
                // Only our own timeout is retried: rethrow if the caller's coroutine was cancelled.
                currentCoroutineContext().ensureActive()
                result = Result.failure(TimeoutException("request with ref '$ref' timed out"))
            } catch (ex: Exception) {
                result = Result.failure(ex)
            }

            if (result != null && result?.exceptionOrNull() !is TimeoutException) {
                break
            }

            attempt++
        }

        return result ?: Result.failure(ChannelException("no response found"))
    }

    private fun dirtyCloseChannels() {
        channelsSnapshot().forEach { it.dirtyClose() }
    }

    private suspend fun rejoinChannel(topic: String) = coroutineScope {
        channel(topic)?.let {
            launch {
                it.dirtyClose()
                it.rejoin()
            }
        }
    }

    private suspend fun rejoinChannels() {
        channelsSnapshot().filter { it.isJoinedOnce }.forEach { it.rejoin() }
    }

    override suspend fun join(topic: String, payload: JsonElement): Result<Channel> =
        join(topic, payload, defaultTimeout.toDynamicTimeout(true))

    override suspend fun join(topic: String, payload: JsonElement, timeout: DynamicTimeout): Result<Channel> {
        // Under the lock: concurrent joins of a topic get the same channel.
        val channel = synchronized(channelsLock) {
            channels.getOrPut(topic) {
                val sendToSocket: suspend (String, JsonElement, DynamicTimeout, Boolean)
                -> Result<IncomingMessage?> =
                    { event, payload, channelTimeout, noReply ->
                        send(topic, event, payload, channelTimeout, noReply)
                    }

                val disposeFromSocket: suspend (topic: String) -> Unit = {
                    channel(topic)?.let {
                        // Removed after closing: phx_leave is sent through the channel found by topic.
                        it.close()
                        removeChannel(topic, it)
                    }
                }

                val topicMessages = messages.filter {
                    it.topic == topic
                }

                return@getOrPut ChannelImpl(topic, topicMessages, sendToSocket, disposeFromSocket)
            }
        }

        return if (!state.value.active) {
            Result.failure(BadActionException("Socket is not active"))
        } else if (channel.isJoinedOnce) {
            if (channel.state.value != ChannelState.JOINED) {
                logger.d { "WebSocket is connected and channel with topic '$topic' will be joined automatically" }
            }
            Result.success(channel)
        } else if (
            state.value.connectionState == ConnectionState.CONNECTED
            && channel.state.value == ChannelState.CLOSE
        ) {
            logger.d { "Joining channel with topic '$topic'" }
            channel.join(payload)
        } else {
            logger.d { "Waiting WebSocket to be connected before joining channel with topic '$topic'" }

            try {
                dynamicTimer(timeout) {
                    state.filter { it.active && it.connectionState == ConnectionState.CONNECTED }.first()
                }
                channel.join(payload)
            } catch (ex: Exception) {
                Result.failure(BadActionException("WebSocket is not active"))
            }
        }
    }

    private suspend fun launchWebSocket() = coroutineScope {
        if (state.value.connectionState != ConnectionState.DISCONNECTED) {
            return@coroutineScope
        }

        logger.i { "Launching webSocket" }
        _state.update { ClientState(active = it.active, connectionState = ConnectionState.CONNECTING) }

        fun receive(incomingMessage: IncomingMessage) {
            logger.d { "Receiving message from engine: $incomingMessage" }

            if (!_messages.tryEmit(incomingMessage)) {
                logger.w { "Failed to emit message: $incomingMessage" }
            }

            dispatchReply(incomingMessage)

            // TODO: Check forbidden on both WebSocket and channel
            if (incomingMessage == Forbidden) {
                logger.i { "Received message 'forbidden'" }
                _state.update { ClientState(active = false, connectionState = it.connectionState) }
            } else if (incomingMessage.isError()) {
                launch {
                    rejoinChannel(incomingMessage.topic)
                }
            }
        }

        // The engine may report the end of the connection from its own threads before connectWebSocket()
        // returns: the lock keeps CONNECTED from being set after DISCONNECTED.
        val lock = SynchronizedObject()
        var ended = false
        var opened: PhoenixWebSocketConnection? = null

        // A handshake may never end (e.g. the app suspended while it was in progress): it is then given up, and
        // retried. Cancelled (disconnect() while connecting), the client must not stay CONNECTING: it would neither
        // reconnect nor ever be seen disconnected.
        val result = try {
            withTimeoutOrNull(connectTimeout) {
                // As they are now: they may have been updated since the last attempt
                val args = connectionArgs.value
                httpEngine.connectWebSocket(path = path, params = args.params, headers = args.headers) { event ->
                    event.message?.let { receive(it) }

                    if (event.state == ConnectionState.DISCONNECTED) {
                        synchronized(lock) {
                            ended = true
                            opened?.let { connection.compareAndSet(it, null) }
                            setConnectionState(ConnectionState.DISCONNECTED)
                        }
                    }
                }
            } ?: Result.failure(WebSocketConnectException("WebSocket handshake timed out after $connectTimeout ms"))
        } catch (ex: CancellationException) {
            setConnectionState(ConnectionState.DISCONNECTED)
            throw ex
        }

        result.fold(
            onSuccess = { newConnection ->
                synchronized(lock) {
                    if (!ended) {
                        opened = newConnection
                        connection.value = newConnection
                        setConnectionState(ConnectionState.CONNECTED)
                    }
                }

                // Disconnected by the application while connecting.
                if (!state.value.active) {
                    newConnection.close()
                }
            },
            onFailure = { ex ->
                if (ex is EngineClosedException) {
                    // Nothing to retry with: the client stops
                    logger.i { "Engine closed: stopping the client" }
                    // Both at once: never seen stopped while still connecting
                    _state.update { ClientState(active = false, connectionState = ConnectionState.DISCONNECTED) }
                } else {
                    // A refused handshake (403) stops the client; other failures are retried.
                    receive(if ((ex as? WebSocketConnectException)?.isForbidden == true) Forbidden else Failure)
                }
                setConnectionState(ConnectionState.DISCONNECTED)
            },
        )

        state.waitDisconnected()
    }

    private suspend fun launchHeartbeat() {
        while (state.value.active) {
            delay(heartbeatInterval)

            if (state.value.connectionState == ConnectionState.CONNECTED) {
                val result = send(
                    topic = "phoenix",
                    event = "heartbeat",
                    payload = emptyPayload,
                    timeout = heartbeatTimeout.toDynamicTimeout(),
                )
                if (result.isFailure) {
                    logger.d { "Reconnecting WebSocket because heartbeat gave error: ${result.exceptionOrNull()?.message}" }
                    closeWebSocket()
                }
            }
        }
    }

    private suspend fun monitorConnection() {
        dynamicTimer(retry) {
            if (!state.value.active) {
                throw BadActionException("WebSocket is not active")
            }

            // Let the webSocket set the connection up
            if (state.value.connectionState == ConnectionState.DISCONNECTED) {
                webSocketJob?.cancelAndJoin()
                webSocketJob = scope.launch {
                    withContext(dispatcher) {
                        launchWebSocket()
                    }
                }
            }

            state.waitConnected()
        }
    }

    override fun connect(params: Map<String, String>, headers: Map<String, String>) {
        logger.i { "Connect client" }

        if (state.value.active) {
            throw Exception("WebSocket is already active")
        }

        connectionArgs.value = ConnectionArgs(params, headers)
        _state.update { ClientState(active = true, connectionState = it.connectionState) }

        // Retry after being disconnected
        scope.launch {
            withContext(dispatcher) {
                try {
                    monitorConnection()
                } catch (ex: Exception) {
                    logger.e { "Failed to launch the WebSocket: ${ex.message}" }
                    // Disconnected (or refused) before the first connection: the handshake may still be pending
                    webSocketJob?.cancelAndJoin()
                    return@withContext
                }

                var heartbeatJob: Job? = null
                var joinChannelsJob: Job? = null

                state.collect {
                    logger.d {
                        "Client state updated: active='${it.active}' connectionState='${it.connectionState}'"
                    }
                    try {
                        if (!it.active) {
                            webSocketJob?.cancelAndJoin()
                            cancel()
                        } else if (it.connectionState == ConnectionState.CONNECTED) {
                            if (heartbeatJob?.isActive != true) {
                                heartbeatJob = launch {
                                    launchHeartbeat()
                                }
                            }

                            if (joinChannelsJob?.isActive != true) {
                                joinChannelsJob = launch {
                                    rejoinChannels()
                                }
                            }
                        } else if (it.connectionState == ConnectionState.DISCONNECTED) {
                            heartbeatJob?.cancelAndJoin()
                            dirtyCloseChannels()
                            monitorConnection()
                        }
                    } catch (ex: Exception) {
                        logger.e { "ex: ${ex.message}" }
                    }
                }
            }
        }
    }

    override fun update(params: Map<String, String>?, headers: Map<String, String>?) {
        connectionArgs.update { ConnectionArgs(params ?: it.params, headers ?: it.headers) }
    }

    override suspend fun disconnect() {
        logger.i { "Disconnect client" }

        _state.update { ClientState(active = false, connectionState = it.connectionState) }

        // Iterate over a snapshot: leave() removes the channel from the map.
        coroutineScope {
            channelsSnapshot().forEach { launch { it.leave() } }
        }
        synchronized(channelsLock) { channels.clear() }

        closeWebSocket()
    }
}

/**
 * Client connecting to the server of [httpEngine] (see [KtorHttpEngine]), on the socket [path]. The engine can be
 * shared with other clients and with the HTTP requests of the application, which closes it: the client only closes
 * its own connection.
 */
fun phoenixClient(
    httpEngine: PhoenixHttpEngine,
    path: String = DEFAULT_SOCKET_PATH,
    retryTimeout: DynamicTimeout = DEFAULT_RETRY,
    heartbeatInterval: Long = DEFAULT_HEARTBEAT_INTERVAL,
    heartbeatTimeout: Long = DEFAULT_HEARTBEAT_TIMEOUT,
    defaultTimeout: Long = DEFAULT_TIMEOUT,
    connectTimeout: Long = DEFAULT_CONNECT_TIMEOUT,
    dispatcher: CoroutineDispatcher = ioDispatcher,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
): Result<Client> =
    try {
        Result.success(
            ClientImpl(
                path,
                retryTimeout,
                heartbeatInterval,
                heartbeatTimeout,
                defaultTimeout,
                connectTimeout,
                httpEngine,
                dispatcher,
                scope,
            )
        )
    } catch (ex: Exception) {
        Result.failure(ex)
    }
