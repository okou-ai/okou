package ai.okou.android

import ai.okou.android.api.generated.WorkflowAutomationVariant11Warning
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfig
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigEvent
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatch
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchFrom
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchSubject
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigProvider
import ai.okou.android.api.generated.WorkflowRunHistory
import ai.okou.android.api.generated.WorkflowRunHistoryEntry
import ai.okou.android.api.generated.WorkflowRunHistoryEntryEventType
import ai.okou.android.api.generated.WorkflowRunHistoryEntryStatus
import ai.okou.android.api.generated.WorkflowRunHistoryEntryTrigger
import ai.okou.android.chat.plainDraftDocument
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertNull

internal const val WORKFLOW_RELEASE = "a1111111-1111-4111-8111-111111111111"
internal const val WORKFLOW_SHARED = "a2222222-2222-4222-8222-222222222222"
internal const val WORKFLOW_SOURCE_RUN = "b1111111-1111-4111-8111-111111111111"
internal const val WORKFLOW_NO_SOURCE_RUN = "b2222222-2222-4222-8222-222222222222"
private const val WORKFLOW_FEEDBACK = "a3333333-3333-4333-8333-333333333333"

internal class WorkflowApiFixture(
    private val chinese: Boolean = false,
    val chats: ChatListApiFixture = ChatListApiFixture(),
) : AutoCloseable {
    val service = chats.service
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val active = AtomicBoolean(false)
    val gmailEnabled = AtomicBoolean(false)
    val gmailConnected = AtomicBoolean(false)
    @Volatile
    var gmailConfig =
        WorkflowAutomationVariant3EventConfig(
            provider = WorkflowAutomationVariant3EventConfigProvider.GMAIL,
            event = WorkflowAutomationVariant3EventConfigEvent.NEW_MESSAGE,
            match =
                WorkflowAutomationVariant3EventConfigMatch(
                    subject =
                        WorkflowAutomationVariant3EventConfigMatchSubject(
                            contains = if (chinese) "发布" else "Release",
                        ),
                ),
        )
    private val githubEnabled = AtomicBoolean(false)
    @Volatile private var sharedAutomation: SharedSchedule? = null
    @Volatile var githubAppInstalled: Boolean? = null
    @Volatile var additionalGithubRules: List<String> = emptyList()
    @Volatile var githubAccountConnected = false
    @Volatile var calendarId: String? = null
    @Volatile var calendarEvent = "created"
    @Volatile var calendarEnabled = false
    @Volatile var calendarConnected = false
    @Volatile var calendarWarning: WorkflowAutomationVariant11Warning? = null
    @Volatile var beforeCatalog: () -> Unit = {}
    @Volatile var beforeReleaseDetailRead: () -> Unit = {}
    @Volatile var beforeWeekdayToggle: () -> Unit = {}
    @Volatile var beforeSharedScheduleCreate: () -> Unit = {}
    @Volatile var beforeHistoryRead: () -> Unit = {}
    @Volatile
    var firstRunHistory =
        WorkflowRunHistory(
            runs =
                listOf(
                    WorkflowRunHistoryEntry(
                        id = WORKFLOW_SOURCE_RUN,
                        createdAt = "2026-11-23T01:00:00.000Z",
                        status = WorkflowRunHistoryEntryStatus.RUNNING,
                        trigger = WorkflowRunHistoryEntryTrigger.SCHEDULE,
                        eventType = null,
                        chatThreadId = CHAT_PERSONAL,
                    ),
                    WorkflowRunHistoryEntry(
                        id = WORKFLOW_NO_SOURCE_RUN,
                        createdAt = "2026-11-22T08:15:00.000Z",
                        status = WorkflowRunHistoryEntryStatus.FAILED,
                        trigger = WorkflowRunHistoryEntryTrigger.EVENT,
                        eventType = WorkflowRunHistoryEntryEventType.GMAIL_NEW_MESSAGE,
                        chatThreadId = null,
                    ),
                    WorkflowRunHistoryEntry(
                        id = "b3333333-3333-4333-8333-333333333333",
                        createdAt = "2026-11-21T09:30:00.000Z",
                        status = WorkflowRunHistoryEntryStatus.COMPLETED,
                        trigger = WorkflowRunHistoryEntryTrigger.MANUAL,
                        eventType = null,
                        chatThreadId = CHAT_PERSONAL,
                    ),
                ),
            nextCursor = null,
        )
    @Volatile var earlierRunHistory = WorkflowRunHistory(emptyList(), null)
    @Volatile var beforeConnectionsRead: () -> Unit = {}
    @Volatile var beforeDraftRead: () -> Unit = {}
    @Volatile var beforeInstructionSave: () -> Unit = {}
    @Volatile var disconnectDraftRead = false
    @Volatile var rejectDraftRead = false
    @Volatile var disconnectInstructionSave = false
    @Volatile var instructionSaveConflict = false
    @Volatile var previousDraft = if (chinese) "保留原有草稿" else "Keep my existing draft"
    @Volatile
    var instruction =
        if (chinese) "1. 核对发布文案和产品说明。\n2. 查看官网、邮件和社区素材，列出缺项。\n3. 汇总负责人、发布时间和要确认的阻塞项。"
        else
            "Review launch copy and product notes.\nCheck the website, email, and community assets."
    @Volatile var releaseTitle = if (chinese) "发布检查流程" else "Release checklist"
    @Volatile var releaseInCatalog = true
    val sharedTitle = if (chinese) "发布后跟进" else "Release follow-up"
    private val feedbackTitle = if (chinese) "客户反馈汇总" else "Customer feedback"
    @Volatile
    var releasePurpose =
        if (chinese) "按渠道核对发布文案、素材与上线安排。" else "Check launch copy, assets, and timing by channel."
    val ruleTitle = if (chinese) "工作日 09:00" else "Weekdays at 09:00"

    init {
        val composerResponse = chats.commandResponse
        chats.commandResponse = { request -> respond(request) ?: composerResponse(request) }
    }

    private fun respond(request: RecordedRequest): MockResponse? {
        requests += request
        val path = request.requestUrl?.encodedPath
        return when (path) {
            "/api/connectors/connected" -> {
                beforeConnectionsRead()
                val connectors = buildList {
                    if (gmailConnected.get()) add(connector("gmail", "Gmail"))
                    if (githubAccountConnected) add(connector("github", "GitHub"))
                    if (calendarConnected || calendarId != null)
                        add(connector("google-calendar", "Google Calendar"))
                }
                jsonResponse(
                    """{"builtinConnectors":[${connectors.joinToString()}],"customConnectors":[]}""",
                )
            }
            "/api/workflows" -> {
                assertNull(request.requestUrl?.query)
                beforeCatalog()
                val workflows =
                    listOfNotNull(
                        if (releaseInCatalog) release() else null,
                        shared(),
                        feedback(),
                        official(),
                    )
                jsonResponse(workflows.joinToString(prefix = "[", postfix = "]"))
            }
            "/api/workflows/$WORKFLOW_RELEASE" -> {
                if (request.method == "GET") beforeReleaseDetailRead()
                if (request.method == "PATCH") {
                    beforeInstructionSave()
                    if (disconnectInstructionSave)
                        return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    if (instructionSaveConflict)
                        return jsonResponse(
                                """{"error":{"code":"CONFLICT","message":"Workflow changed during update; retry the request"}}""",
                            )
                            .setResponseCode(409)
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    body["displayName"]?.jsonPrimitive?.content?.let { releaseTitle = it }
                    body["description"]?.jsonPrimitive?.content?.let { releasePurpose = it }
                    body["instruction"]?.jsonPrimitive?.content?.let { instruction = it }
                }
                jsonResponse(detail(release(), instruction, "[${releaseRules().joinToString()}]"))
            }
            "/api/workflows/$WORKFLOW_SHARED" ->
                jsonResponse(
                    detail(
                        shared(),
                        if (chinese) "整理发布发现。" else "Collect launch findings.",
                        sharedAutomation?.let { "[${it.response()}]" } ?: "[]",
                    ),
                )
            "/api/workflows/$WORKFLOW_SHARED/automations" -> {
                if (request.method != "POST") return null
                beforeSharedScheduleCreate()
                val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                val confirmed =
                    readSharedSchedule(body, body.getValue("enabled").jsonPrimitive.boolean)
                sharedAutomation = confirmed
                jsonResponse(confirmed.response()).setResponseCode(201)
            }
            "/api/workflows/$WORKFLOW_RELEASE/run-history" -> {
                beforeHistoryRead()
                val page =
                    if (request.requestUrl?.queryParameter("cursor") == null) firstRunHistory
                    else earlierRunHistory
                jsonResponse(Json.encodeToString(page))
            }
            "/api/workflows/$WORKFLOW_SHARED/run-history" ->
                jsonResponse(Json.encodeToString(WorkflowRunHistory(emptyList(), null)))
            "/api/workflow-automations" -> {
                val rules = buildList {
                    releaseRules().forEach { add(automationEntry(release(), it)) }
                    sharedAutomation?.let { add(automationEntry(shared(), it.response())) }
                    add(automationEntry(feedback(), schedule(id = "feedback", enabled = true)))
                }
                jsonResponse(rules.joinToString(prefix = "[", postfix = "]"))
            }
            "/api/workflow-automations/weekday/enable" -> {
                beforeWeekdayToggle()
                active.set(true)
                jsonResponse(schedule())
            }
            "/api/workflow-automations/weekday/disable" -> {
                beforeWeekdayToggle()
                active.set(false)
                jsonResponse(schedule())
            }
            "/api/workflow-automations/shared-weekday/enable",
            "/api/workflow-automations/shared-weekday/disable" -> {
                val confirmed =
                    checkNotNull(sharedAutomation).copy(enabled = path.endsWith("/enable"))
                sharedAutomation = confirmed
                jsonResponse(confirmed.response())
            }
            "/api/workflow-automations/shared-weekday" -> {
                val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                val confirmed = readSharedSchedule(body, checkNotNull(sharedAutomation).enabled)
                sharedAutomation = confirmed
                jsonResponse(confirmed.response())
            }
            "/api/workflows/$WORKFLOW_RELEASE/automations" -> {
                if (request.method != "POST") return null
                val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                calendarEvent =
                    body
                        .getValue("eventType")
                        .jsonPrimitive
                        .content
                        .removePrefix(
                            "google-calendar-event-",
                        )
                calendarEnabled = body.getValue("enabled").jsonPrimitive.boolean
                val savedId = calendarIdFromRequest(body)
                calendarId = savedId
                jsonResponse(calendar(savedId)).setResponseCode(201)
            }
            "/api/workflow-automations/calendar-$calendarEvent" -> {
                if (request.method != "PATCH") return null
                val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                val savedId = calendarIdFromRequest(body)
                calendarId = savedId
                jsonResponse(calendar(savedId))
            }
            "/api/workflow-automations/gmail/disable" -> {
                gmailEnabled.set(false)
                jsonResponse(gmail())
            }
            "/api/workflow-automations/github/enable" -> {
                if (githubAppInstalled == true) {
                    githubEnabled.set(true)
                    jsonResponse(github())
                } else {
                    jsonResponse(
                            """{"error":{"code":"BAD_REQUEST","message":"Install GitHub before creating GitHub webhook automations"}}""",
                        )
                        .setResponseCode(400)
                }
            }
            "/api/onboarding/status" ->
                jsonResponse(
                    """{"needsOnboarding":false,"onboardingComplete":true,"isAdmin":false,"hasOrg":true}""",
                )
            "/api/chat-drafts/composer" -> {
                if (request.method == "GET") {
                    beforeDraftRead()
                    if (disconnectDraftRead)
                        return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    if (rejectDraftRead) {
                        return jsonResponse(
                                """{"error":{"code":"BAD_REQUEST","message":"Draft unavailable"}}""",
                            )
                            .setResponseCode(400)
                    }
                    jsonResponse(plainDraftDocument(previousDraft).toString())
                } else {
                    val document =
                        Json.parseToJsonElement(request.body.clone().readUtf8())
                            .jsonObject["draftUserMessage"]
                            as? JsonObject
                    previousDraft =
                        document
                            ?.let {
                                // Read through the same wire format as a normal draft response.
                                Json.decodeFromString<DraftFixtureMessage>(it.toString())
                                    .parts
                                    .single()
                                    .text
                            }
                            .orEmpty()
                    MockResponse().setResponseCode(204)
                }
            }
            else -> null
        }
    }

    private fun release() =
        summary(WORKFLOW_RELEASE, "release-review", releaseTitle, releasePurpose)

    private fun shared() =
        summary(
            WORKFLOW_SHARED,
            "release-follow-up",
            sharedTitle,
            if (chinese) "整理发布表现和回访待办。" else "Review launch performance and follow-up tasks.",
            visibility = "public",
            manage = false,
            owner = "user-b",
        )

    private fun feedback() =
        summary(
            WORKFLOW_FEEDBACK,
            "customer-feedback",
            feedbackTitle,
            if (chinese) "归类当天的客户反馈，整理跟进项。"
            else "Summarize today's feedback and track action items.",
        )

    private fun official() =
        summary(
            "a4444444-4444-4444-8444-444444444444",
            "launch-official",
            "Official launch workflow",
            "Installed workflow",
            manage = false,
            official =
                """{"definitionName":"launch-official","installationState":"installed","definitionLifecycle":"active","readOnly":true}""",
        )

    private fun summary(
        id: String,
        name: String,
        title: String,
        purpose: String,
        visibility: String = "private",
        manage: Boolean = true,
        owner: String = "user-a",
        official: String = "null",
    ) =
        """{"id":"$id","name":"$name","displayName":"$title","description":"$purpose","visibility":"$visibility","ownerUserId":"$owner","createdAt":"$CHAT_DATE","canManage":$manage,"canPublish":$manage,"official":$official,"shadowedBy":null,"importSource":null}"""

    private fun detail(summary: String, instruction: String, automations: String) =
        summary.dropLast(1) +
            ""","createdByUserId":"user-a","updatedByUserId":"user-a","updatedAt":"$CHAT_DATE","instruction":${Json.encodeToString(instruction)},"files":null,"fileContents":null,"automations":$automations}"""

    private fun schedule(
        id: String = "weekday",
        enabled: Boolean = active.get(),
        cron: String = "0 9 * * 1-5",
        timezone: String = "Asia/Shanghai",
    ): String {
        val next = if (enabled) """"2026-11-23T01:00:00.000Z"""" else "null"
        return """{"id":"$id","ownerUserId":"user-a","enabled":$enabled,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":$next,"lastRunAt":"2026-11-20T01:00:00.000Z","official":null,"kind":"schedule","schedule":{"type":"cron","cronExpression":"$cron","timezone":"$timezone"},"scheduleSummary":"Weekdays at 09:00"}"""
    }

    private data class SharedSchedule(val cron: String, val timezone: String, val enabled: Boolean)

    private fun readSharedSchedule(body: JsonObject, enabled: Boolean): SharedSchedule {
        val schedule = body.getValue("schedule").jsonObject
        return SharedSchedule(
            schedule.getValue("cronExpression").jsonPrimitive.content,
            schedule.getValue("timezone").jsonPrimitive.content,
            enabled,
        )
    }

    private fun SharedSchedule.response() = schedule("shared-weekday", enabled, cron, timezone)

    private fun automationEntry(workflow: String, rule: String) =
        """{"workflow":$workflow,"automation":$rule}"""

    fun setGmailSenderContains(sender: String) {
        val config = gmailConfig
        val match = checkNotNull(config.match)
        gmailConfig =
            config.copy(
                match =
                    match.copy(
                        from = WorkflowAutomationVariant3EventConfigMatchFrom(contains = sender),
                    ),
            )
    }

    private fun gmail() =
        """{"id":"gmail","ownerUserId":"user-a","enabled":${gmailEnabled.get()},"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"gmail-new-message","eventConfig":${Json.encodeToString(gmailConfig)},"schedule":null,"scheduleSummary":null}"""

    private fun github() =
        """{"id":"github","ownerUserId":"user-a","enabled":${githubEnabled.get()},"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-pull-request","eventConfig":{"provider":"github","event":"pull_request","repository":"example/release","action":"opened","filters":{}},"schedule":null,"scheduleSummary":null}"""

    private fun calendarIdFromRequest(body: JsonObject) =
        body.getValue("eventConfig").jsonObject.getValue("calendarId").jsonPrimitive.content

    private fun calendar(id: String): String {
        val event = calendarEvent
        val warning =
            calendarWarning?.let { """, "warning":${Json.encodeToString(it)}""" }.orEmpty()
        return """{"id":"calendar-$event","ownerUserId":"user-a","enabled":$calendarEnabled,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"google-calendar-event-$event","eventConfig":{"provider":"google-calendar","event":"event_$event","calendarId":${Json.encodeToString(id)}},"schedule":null,"scheduleSummary":null$warning}"""
    }

    private fun releaseRules() =
        additionalGithubRules +
            listOfNotNull(
                schedule(),
                gmail(),
                githubAppInstalled?.let { github() },
                calendarId?.let(::calendar),
            )

    private fun connector(slug: String, label: String) =
        """{"slug":"$slug","label":"$label","icon":{"url":"/$slug.svg","invertInDarkMode":false},"hasPermissions":true}"""

    override fun close() = chats.close()
}

@kotlinx.serialization.Serializable
private data class DraftFixtureMessage(val version: Int, val parts: List<DraftFixturePart>)

@kotlinx.serialization.Serializable
private data class DraftFixturePart(val type: String, val text: String)
