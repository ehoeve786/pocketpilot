package app.pocketpilot.server.http

import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.server.mcp.McpServerFactory
import app.pocketpilot.server.oauth.AuthorizationServer
import app.pocketpilot.server.oauth.Lockout
import app.pocketpilot.server.oauth.oauthRoutes
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the MCP endpoint is listening. */
sealed interface ServerState {
    data object Stopped : ServerState

    data class Running(
        val port: Int,
        /** The loopback port network providers forward remote clients to. */
        val remotePort: Int,
    ) : ServerState {
        val url: String get() = "http://$LOOPBACK:$port$MCP_PATH"
    }

    data class Failed(
        val reason: String,
    ) : ServerState
}

/**
 * The Streamable HTTP MCP endpoint at `/mcp` and the OAuth endpoints, bound to 127.0.0.1 only (spec
 * section 5) on two ports: one for apps on the phone, and one that only network providers forward
 * remote clients to. [McpAuth] decides what each port accepts.
 *
 * Every app on the phone can reach the first port, so any of them can call the registration and sign-in endpoints there.
 * Those are rate-limited, and MCP calls still need the token. Opening them to the phone's apps is intended.
 */
class McpHttpServer(
    private val factory: McpServerFactory,
    private val sessions: SessionFactory,
    private val localToken: () -> String,
    /** Relay bearer to `claude-dispatcher` or `grok-entry`, or null. Accepted on both ports. */
    private val relayToken: (String) -> String? = { null },
    private val oauth: AuthorizationServer? = null,
    private val lockout: Lockout = Lockout(),
    /** Host names remote clients use, such as the Tailscale node's `*.ts.net` name. */
    private val remoteHosts: () -> Set<String> = { emptySet() },
    /** Which credential opened each MCP session; tests pass their own to look inside. */
    private val bindings: McpSessionBindings = McpSessionBindings(),
    /** Monotonic milliseconds, for [millisSinceLastRequest]. */
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    @Volatile private var lastRequestAt = clock()

    /** How long ago an authenticated client last sent a request to `/mcp`, or since the server was made. */
    fun millisSinceLastRequest(): Long = clock() - lastRequestAt

    private val state = MutableStateFlow<ServerState>(ServerState.Stopped)
    val serverState: StateFlow<ServerState> = state.asStateFlow()

    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    /** Starts listening; a no-op when already running. Pass port 0 to pick free ports (tests). */
    @Synchronized
    fun start(
        port: Int = DEFAULT_PORT,
        remotePort: Int = DEFAULT_REMOTE_PORT,
    ) {
        if (engine != null) return
        try {
            val chosenRemote = if (remotePort == 0) freePort() else remotePort
            // A port another app or a second install holds would make the engine fail on a background thread, where the
            // error cannot be caught here. Checking first reports the problem as the server's state instead.
            if (!portsFree(port, chosenRemote)) {
                state.value = ServerState.Failed("Port $port or $chosenRemote is in use. Close the other PocketPilot or app and try again.")
                return
            }
            val server =
                embeddedServer(
                    CIO,
                    configure = {
                        connector {
                            host = LOOPBACK
                            this.port = port
                        }
                        connector {
                            host = LOOPBACK
                            this.port = chosenRemote
                        }
                    },
                ) {
                    install(McpAuth) {
                        localToken = this@McpHttpServer.localToken
                        relayToken = this@McpHttpServer.relayToken
                        oauth = this@McpHttpServer.oauth
                        sessions = this@McpHttpServer.sessions
                        remoteHosts = this@McpHttpServer.remoteHosts
                        bindings = this@McpHttpServer.bindings
                        onRequest = { lastRequestAt = clock() }
                        this.remotePort = chosenRemote
                    }
                    oauth?.let { authorizationServer ->
                        routing {
                            oauthRoutes(
                                server = authorizationServer,
                                lockout = lockout,
                                issuer = { call -> call.issuer(chosenRemote) },
                                clientAddress = { call -> call.clientAddress(chosenRemote) },
                            )
                        }
                    }
                    // McpAuth checks Host and Origin for both ports, so the SDK's localhost-only check is off.
                    mcpStreamableHttp(path = MCP_PATH, enableDnsRebindingProtection = false) {
                        factory.create(call.attributes[SessionStarter]())
                    }
                }
            server.start(wait = false)
            engine = server
            val ports = server.resolvedPorts()
            state.value = ServerState.Running(ports.first { it != chosenRemote }, chosenRemote)
        } catch (e: Exception) {
            state.value = ServerState.Failed(e.message ?: e::class.simpleName.orEmpty())
        }
    }

    /**
     * Stops the engine and starts it again on the same ports. Open MCP sessions end; clients start new ones. Automation
     * runs and Agent mode call tools through the dispatcher, not over HTTP, so they are not touched.
     */
    @Synchronized
    fun restart() {
        val running = state.value as? ServerState.Running ?: return
        stop()
        start(port = running.port, remotePort = running.remotePort)
    }

    @Synchronized
    fun stop() {
        engine?.stop(gracePeriodMillis = STOP_GRACE_MS, timeoutMillis = STOP_TIMEOUT_MS)
        engine = null
        state.value = ServerState.Stopped
    }

    private fun EmbeddedServer<CIOApplicationEngine, *>.resolvedPorts(): List<Int> =
        kotlinx.coroutines.runBlocking { engine.resolvedConnectors().map { it.port } }

    private fun freePort(): Int = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName(LOOPBACK)).use { it.localPort }

    /** Whether each loopback port can be bound now. Port 0 asks the system for any port, so it always passes. */
    private fun portsFree(vararg ports: Int): Boolean =
        ports.all { port ->
            port == 0 ||
                runCatching {
                    java.net.ServerSocket().use { socket ->
                        socket.bind(java.net.InetSocketAddress(java.net.InetAddress.getByName(LOOPBACK), port))
                    }
                }.isSuccess
        }

    companion object {
        const val DEFAULT_PORT = 8765
        const val DEFAULT_REMOTE_PORT = 8766
        private const val STOP_GRACE_MS = 500L
        private const val STOP_TIMEOUT_MS = 2_000L
    }
}

internal const val LOOPBACK = "127.0.0.1"
internal const val MCP_PATH = "/mcp"
private const val NANOS_PER_MILLI = 1_000_000L
