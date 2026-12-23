package ai.okou.android

import ai.okou.android.chat.plainDraftDocument
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertNull

internal const val WORKFLOW_RELEASE = "a1111111-1111-4111-8111-111111111111"
internal const val WORKFLOW_SHARED = "a2222222-2222-4222-8222-222222222222"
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
        WorkflowGmailFixtureConfig(
            match =
                WorkflowGmailFixtureMatch(
                    subject =
                        WorkflowGmailFixtureTextMatch(
                            contains = if (chinese) "发布" else "Release",
                        ),
                ),
        )
    private val githubEnabled = AtomicBoolean(false)
    @Volatile private var sharedAutomation: SharedSchedule? = null
    @Volatile var githubAppInstalled: Boolean? = null
    @Volatile var additionalRules: List<String> = emptyList()
    @Volatile var githubAccountConnected = false
    @Volatile var calendarId: String? = null
    @Volatile var calendarEvent = "created"
    @Volatile var calendarEnabled = false
    @Volatile var calendarConnected = false
    @Volatile var calendarWarning: String? = null
    @Volatile var beforeCatalog: () -> Unit = {}
    @Volatile var beforeReleaseDetailRead: () -> Unit = {}
    @Volatile var beforeWeekdayToggle: () -> Unit = {}
    @Volatile var beforeSharedScheduleCreate: () -> Unit = {}
    @Volatile var beforeConnectionsRead: () -> Unit = {}
    @Volatile var beforeDraftRead: () -> Unit = {}
    @Volatile var beforeInstructionSave: () -> Unit = {}
    @Volatile var disconnectDraftRead = false
    @Volatile var disconnectInstructionSave = false
    @Volatile var instructionSaveConflict = false
    @Volatile var previousDraft = if (chinese) "保留原有草稿" else "Keep my existing draft"
    @Volatile
    var instruction =
        if (chinese) "1. 核对发布文案和产品说明。\n2. 查看官网、邮件和社区素材，列出缺项。\n3. 汇总负责人、发布时间和要确认的阻塞项。"
        else
            "Review launch copy and product notes.\nCheck the website, email, and community assets."
    @Volatile var releaseTitle = if (chinese) "发布检查流程" else "Release checklist"
    @Volatile var releaseFiles: Map<String, String> = emptyMap()
    @Volatile var releaseInCatalog = true
    val sharedTitle = if (chinese) "发布后跟进" else "Release follow-up"
    private val feedbackTitle = if (chinese) "客户反馈汇总" else "Customer feedback"
    @Volatile
    var releasePurpose =
        if (chinese) "按渠道核对发布文案、素材与上线安排。" else "Check launch copy, assets, and timing by channel."
    val ruleTitle = if (chinese) "工作日 09:00" else "Weekdays at 09:00"

    init {
        chats.interceptCommand(::respond)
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
                    val body = request.jsonBody()
                    body["displayName"]?.jsonPrimitive?.content?.let { releaseTitle = it }
                    body["description"]?.jsonPrimitive?.content?.let { releasePurpose = it }
                    body["instruction"]?.jsonPrimitive?.content?.let { instruction = it }
                    body["files"]?.jsonArray?.let { rows ->
                        releaseFiles = rows.associate {
                            val file = it.jsonObject
                            file.getValue("path").jsonPrimitive.content to
                                file.getValue("content").jsonPrimitive.content
                        }
                    }
                }
                jsonResponse(
                    detail(
                        release(),
                        instruction,
                        "[${releaseRules().joinToString()}]",
                        releaseFiles,
                        request.method == "GET",
                    ),
                )
            }
            "/api/workflows/$WORKFLOW_SHARED/access" ->
                jsonResponse(
                    """{"visibility":"organization","organizationRole":"viewer","canEdit":false,"canManage":false}""",
                )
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
                val body = request.jsonBody()
                val confirmed =
                    readSharedSchedule(body, body.getValue("enabled").jsonPrimitive.boolean)
                sharedAutomation = confirmed
                jsonResponse(confirmed.response()).setResponseCode(201)
            }
            "/api/chat-threads/$CHAT_PERSONAL/workflow-automations" -> automationList(::chatRule)
            "/api/workflow-automations/weekday/run" ->
                jsonResponse("""{"chatThreadId":"$CHAT_PERSONAL","runId":null}""")
                    .setResponseCode(201)
            "/api/workflow-automations" -> automationList(::automationEntry)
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
            "/api/workflow-automations/rejected-cron" -> {
                if (request.method != "PATCH") return null
                jsonResponse(
                        """{"error":{"code":"BAD_REQUEST","message":"Invalid cron expression"}}""",
                    )
                    .setResponseCode(400)
            }
            "/api/workflow-automations/first" -> {
                if (request.method != "DELETE") return null
                additionalRules = additionalRules.drop(1)
                MockResponse().setResponseCode(204)
            }
            "/api/workflow-automations/second" -> {
                if (request.method != "DELETE") return null
                jsonResponse("""{"error":{"code":"CONFLICT","message":"Rule changed"}}""")
                    .setResponseCode(409)
            }
            "/api/workflow-automations/shared-weekday" -> {
                val body = request.jsonBody()
                val confirmed = readSharedSchedule(body, checkNotNull(sharedAutomation).enabled)
                sharedAutomation = confirmed
                jsonResponse(confirmed.response())
            }
            "/api/workflows/$WORKFLOW_RELEASE/automations" -> {
                if (request.method != "POST") return null
                val body = request.jsonBody()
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
                val body = request.jsonBody()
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
                    jsonResponse(plainDraftDocument(previousDraft).toString())
                } else {
                    val document = request.jsonBody()["draftUserMessage"] as? JsonObject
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

    private fun detail(
        summary: String,
        instruction: String,
        automations: String,
        files: Map<String, String> = emptyMap(),
        includeContents: Boolean = true,
    ): String {
        val metadata = files.map { (path, content) ->
            buildJsonObject {
                put("path", path)
                put("size", content.encodeToByteArray().size)
            }
        }
        val bodies =
            if (includeContents)
                files.map { (path, content) -> mapOf("path" to path, "content" to content) }
            else null
        return summary.dropLast(1) +
            ""","createdByUserId":"user-a","updatedByUserId":"user-a","updatedAt":"$CHAT_DATE","instruction":${Json.encodeToString(instruction)},"files":${Json.encodeToString(metadata)},"recap":null,"fileContents":${Json.encodeToString(bodies)},"automations":$automations}"""
    }

    fun useRepeatedHourRules() {
        fun once(id: String, at: String) =
            """{"id":"$id","ownerUserId":"user-a","enabled":false,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"schedule","schedule":{"type":"once","atTime":"$at","timezone":"europe/london"},"scheduleSummary":"Once at 01:15"}"""
        additionalRules =
            listOf(
                once("first", "2030-10-27T00:15:23.456Z"),
                once("second", "2030-10-27T01:15:23.456Z"),
            )
    }

    fun schedule(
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

    private fun automationList(entry: (String, String) -> String): MockResponse {
        val rules = buildList {
            releaseRules().forEach { add(entry(release(), it)) }
            sharedAutomation?.let { add(entry(shared(), it.response())) }
            add(entry(feedback(), schedule(id = "feedback", enabled = true)))
        }
        return jsonResponse(rules.joinToString(prefix = "[", postfix = "]"))
    }

    private fun chatRule(workflow: String, rule: String): String {
        val summary =
            Json.parseToJsonElement(workflow).jsonObject.filterKeys {
                it in setOf("id", "name", "displayName", "description")
            }
        return rule.dropLast(1) + ""","workflow":${JsonObject(summary)}}"""
    }

    private fun automationEntry(workflow: String, rule: String) =
        """{"workflow":$workflow,"automation":$rule}"""

    fun setGmailSenderContains(sender: String) {
        val config = gmailConfig
        val match = checkNotNull(config.match)
        gmailConfig =
            config.copy(
                match =
                    match.copy(
                        from = WorkflowGmailFixtureTextMatch(contains = sender),
                    ),
            )
    }

    private fun gmail() =
        """{"id":"gmail","ownerUserId":"user-a","enabled":${gmailEnabled.get()},"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"gmail-new-message","eventConfig":${fixtureJson.encodeToString(gmailConfig)},"schedule":null,"scheduleSummary":null}"""

    private fun github() =
        """{"id":"github","ownerUserId":"user-a","enabled":${githubEnabled.get()},"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-pull-request","eventConfig":{"provider":"github","event":"pull_request","repository":"example/release","action":"opened","filters":{}},"schedule":null,"scheduleSummary":null}"""

    private fun calendarIdFromRequest(body: JsonObject) =
        body.getValue("eventConfig").jsonObject.getValue("calendarId").jsonPrimitive.content

    private fun calendar(id: String): String {
        val event = calendarEvent
        val warning =
            calendarWarning?.let { """, "warning":${Json.encodeToString(it)}""" }.orEmpty()
        return """{"id":"calendar-$event","ownerUserId":"user-a","enabled":$calendarEnabled,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"google-calendar-event-$event","eventConfig":{"provider":"google-calendar","event":"event_$event","calendarId":${Json.encodeToString(id)}},"schedule":null,"scheduleSummary":null$warning}"""
    }

    private fun releaseRules() =
        additionalRules +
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

@Serializable
internal data class WorkflowGmailFixtureConfig(
    val provider: String = "gmail",
    val event: String = "new_message",
    val threadId: String? = null,
    val match: WorkflowGmailFixtureMatch? = null,
)

@Serializable
internal data class WorkflowGmailFixtureMatch(
    val from: WorkflowGmailFixtureTextMatch? = null,
    val subject: WorkflowGmailFixtureTextMatch? = null,
    val body: WorkflowGmailFixtureTextMatch? = null,
    val to: WorkflowGmailFixtureTextMatch? = null,
    val cc: WorkflowGmailFixtureTextMatch? = null,
)

@Serializable
internal data class WorkflowGmailFixtureTextMatch(
    val contains: String? = null,
    val containsAny: List<String>? = null,
    val doesNotContain: String? = null,
    val doesNotContainAny: List<String>? = null,
)

private val fixtureJson = Json {
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
private data class DraftFixtureMessage(val version: Int, val parts: List<DraftFixturePart>)

@Serializable private data class DraftFixturePart(val type: String, val text: String)

internal object WorkflowGithubRuleFixtures {
    val closedPr =
        githubRule(
            "closed-pr",
            "pull-request",
            """{"provider":"github","event":"pull_request","repository":"example/release","action":"closed","merged":false,"filters":{"baseBranches":["main","release/2026"],"authors":["octocat"],"pullRequestNumbers":["42"],"labels":["ready-to-merge"]}}""",
        )

    val deployment =
        githubRule(
            "deployment",
            "deployment-status-created",
            """{"provider":"github","event":"deployment_status_created","filters":{"repositories":["example/release"],"environments":["Preview"],"states":["pending","success"],"refs":["refs/heads/main"],"productionEnvironment":false,"creators":["octocat"],"apps":["vercel"]}}""",
        )

    val comment =
        githubRule(
            "comment",
            "issue-comment-created",
            """{"provider":"github","event":"issue_comment_created","filters":{"repositories":["example/release"],"subject":"pull_requests","trustedAuthors":["octocat"],"commentPrefixes":["/verify, full","/review"]}}""",
        )

    val review =
        githubRule(
            "review",
            "pull-request-review-submitted",
            """{"provider":"github","event":"pull_request_review_submitted","filters":{"repositories":["example/release"],"reviewStates":["changes_requested","approved"],"baseBranches":["main"],"headBranches":["feature/example"],"trustedAuthors":["octocat"]}}""",
        )

    val job =
        githubRule(
            "job",
            "workflow-job-completed",
            """{"provider":"github","event":"workflow_job_completed","filters":{"repositories":["example/release"],"workflows":["Android"],"jobs":["build"],"conclusions":["failure","timed_out"],"branches":["main"],"runnerLabels":["linux"],"runnerGroups":["Default"]}}""",
        )

    val run =
        githubRule(
            "run",
            "workflow-run-completed",
            """{"provider":"github","event":"workflow_run_completed","filters":{"repositories":["example/release"],"workflows":["Android"],"conclusions":["failure","cancelled"],"branches":["main"],"events":["push","workflow_dispatch"],"actors":["octocat"]}}""",
        )

    private fun githubRule(id: String, event: String, config: String): String =
        """{"id":"$id","ownerUserId":"user-a","enabled":true,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-$event","eventConfig":$config,"schedule":null,"scheduleSummary":null}"""
}
