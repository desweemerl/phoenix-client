package phoenixclient

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.*

// Engine whose first handshakes never end (as when the app is suspended during one), the next ones succeed.
private class HangingHandshakeEngine(private val hanging: Int) : PhoenixHttpEngine {
    override val server = PhoenixHttpServer("localhost")
    val attempts = MutableStateFlow(0)

    override suspend fun request(request: PhoenixHttpRequest): PhoenixHttpResponse =
        throw HttpRequestException("not supported")

    override suspend fun connectWebSocket(
        path: String,
        params: Map<String, String>,
        headers: Map<String, String>,
        receiver: (event: PhoenixWebSocketEvent) -> Unit,
    ): Result<PhoenixWebSocketConnection> {
        val attempt = attempts.value + 1
        attempts.value = attempt
        if (attempt <= hanging) {
            awaitCancellation()
        }

        return Result.success(object : PhoenixWebSocketConnection {
            override fun send(message: OutgoingMessage): Result<Unit> = Result.success(Unit)

            override fun close() {
                receiver(PhoenixWebSocketEvent(state = ConnectionState.DISCONNECTED))
            }
        })
    }

    override fun close() {}
}

class HandshakeTest {

    @Test
    fun testDisconnectWhileConnecting() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(5000) {
                val client = phoenixClient(HangingHandshakeEngine(hanging = Int.MAX_VALUE)).getOrThrow()

                client.connect()
                client.state.waitConnecting()
                client.disconnect()

                // Not left CONNECTING: the caller waiting for the disconnection would wait forever
                client.state.waitDisconnected()
                assertFalse(client.active)
            }
        }
    }

    @Test
    fun testHandshakeTimeoutRetries() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(5000) {
                val engine = HangingHandshakeEngine(hanging = 1)
                val client = phoenixClient(engine, connectTimeout = 200).getOrThrow()

                client.connect()
                client.state.waitConnected()

                assertEquals(2, engine.attempts.value)
                assertTrue(client.active)
                client.disconnect()
            }
        }
    }
}
