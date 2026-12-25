package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.instructions.PersonalInstructions
import java.io.Closeable
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*

/** External canonical HTTP fixture, shared by actual native and host consumers. */
class InstructionsApiFixture : Closeable {
    private val transport = FixtureHttpsServer()
    val server = transport.server
    val requests = ConcurrentLinkedQueue<RecordedRequest>()
    @Volatile var denied = false
    @Volatile var disconnectSave = false
    @Volatile var rejectSave = false
    @Volatile var beforeRead: () -> Unit = {}
    @Volatile var beforeSave: () -> Unit = {}
    @Volatile var rejectRead = false
    @Volatile var responseOwner: String? = null
    private val lock = Any()
    private var revision = 1
    @Volatile
    var saved =
        PersonalInstructions(
            "org-a",
            "user-a",
            "Original instructions",
            "2026-11-14T00:00:00Z",
            "v1",
        )
        private set

    val identity: WorkspaceIdentity
    val service: CanonicalWorkspaceSession

    fun externalEdit(content: String) =
        synchronized(lock) { saved = saved.copy(content = content, version = "v${++revision}") }

    private fun body() =
        synchronized(lock) {
            Json.encodeToString(saved.copy(userId = responseOwner ?: saved.userId))
        }

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add(request)
                    if (request.path != "/api/instructions")
                        return MockResponse().setResponseCode(404)
                    if (request.method == "GET") {
                        beforeRead()
                        if (rejectRead) {
                            return MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                        }
                    }
                    if (denied) return errorResponse("FORBIDDEN", "Unavailable", 403)
                    if (request.method == "PUT") {
                        beforeSave()
                        synchronized(lock) {
                            val input = request.jsonBody()
                            if (input["ifVersion"]?.jsonPrimitive?.content != saved.version)
                                return errorResponse("CONFLICT", "Changed", 409)
                            val content = input.str("content")
                            if (rejectSave || content.contains('\u0000'))
                                return MockResponse().setResponseCode(400)
                            externalEdit(content)
                        }
                    }
                    return jsonResponse(body()).also {
                        if (request.method == "PUT" && disconnectSave)
                            it.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    }
                }
            }
        val (openedIdentity, openedService) = transport.openSession()
        identity = openedIdentity
        service = openedService
    }

    override fun close(): Unit = transport.use { service.close() }
}
