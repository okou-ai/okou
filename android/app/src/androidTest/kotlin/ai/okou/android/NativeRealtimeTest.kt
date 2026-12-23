package ai.okou.android

import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatUpdatesModel
import ai.okou.android.chat.ComposerPersistence
import ai.okou.android.chat.ComposerSync
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.RealtimePhase
import ai.okou.android.chat.RealtimeSnapshot
import ai.okou.android.chat.RunControlPhase
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.core.ui.R as UiR
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiObject2
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeRealtimeTest {
    @Test
    fun foregroundReconnectRefreshesCanonicalConversationWithoutLosingNativeDraft() =
        runNativeCase("native-realtime-failure.png") {
            val authentication = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            val journal = createJournal("realtime-native-")
            val followupPrompt = "Review the release."
            fixture.followup = { request ->
                val key =
                    Json.parseToJsonElement(request.body.clone().readUtf8())
                        .jsonObject
                        .getValue("userEventId")
                jsonResponse(
                    """{"userEventId":$key,"followup":{"prompt":"$followupPrompt","kind":"talk"},"status":"available"}""",
                )
            }
            val external = TestRealtimeService()
            external.snapshot.value = RealtimeSnapshot(RealtimePhase.Connecting)
            replace(app::chatService, fixture.service)
            replace(app::realtimeService, external)
            replace(app::journalStore, journal)
            replace(app::controlService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::recoveryService, fixture.service)
            authentication.state.value = testAuthenticationState()
            var composerJob: Job? = null
            var chatJob: Job? = null
            var historyJob: Job? = null
            var historyModel: ConversationHistoryModel? = null
            var chats: ChatListModel? = null
            var updates: ChatUpdatesModel? = null
            var composer: ChatComposerModel? = null
            var controls: RunControlsModel? = null
            val controlPosts = AtomicInteger()
            val controlResponse = CountDownLatch(1)
            val target = ComposerTarget(threadId = CHAT_PERSONAL)
            var step = "Launch native realtime scenario"
            var stopBounds = "not located"
            onCleanup {
                runBlocking {
                    withTimeout(NATIVE_WAIT_MS) {
                        composerJob?.join()
                        chatJob?.join()
                        historyJob?.join()
                    }
                }
            }
            onCleanup { controlResponse.countDown() }
            fun diagnostics(): String {
                val control = controls?.uiState?.value
                val draft = composer?.uiState?.value
                val history = historyModel?.uiState?.value
                return buildString {
                    appendLine("step=$step")
                    appendLine(
                        "controlPosts=${controlPosts.get()}; responseHeld=${controlResponse.count}",
                    )
                    appendLine("controlPhases=${control?.phases}")
                    appendLine(
                        "pendingControls=${control?.pending?.map { it.id to it.targetId }}",
                    )
                    appendLine(
                        "historyPhase=${history?.phase}; liveRuns=${history?.transcript?.liveRunIds}",
                    )
                    appendLine(
                        "composerPersistence=${draft?.persistence}; sync=${draft?.sync(target)}",
                    )
                    appendLine(
                        "sendBusy=${draft?.busy?.contains(target.key)}; pendingSend=${draft?.entry(target)?.pending != null}; receipt=${draft?.entry(target)?.receipt?.disposition}",
                    )
                    appendLine("stopBounds=$stopBounds")
                }
            }
            onFailure { error ->
                val button = device.findObject(app.pkgDesc(R.string.controls_stop))
                val summary =
                    diagnostics() +
                        "currentStopEnabled=${button?.isEnabled}; currentStopBounds=${button?.visibleBounds}\n"
                error.addSuppressed(AssertionError(summary))
                TestStorage().openOutputFile("native-realtime-state.txt").use {
                    it.write(summary.toByteArray())
                }
            }

            val scenario = launchMain()
            // Markdown paragraphs add line terminators after the unchanged visible body.
            fun label(value: String) =
                app.pkgSelector().text(Pattern.compile(Pattern.quote(value) + "\\n*"))
            fun text(value: String) = checkNotNull(device.waitObject(label(value)))
            fun reveal(value: String) {
                val target = label(value)
                val scrollable = app.pkgSelector().scrollable(true)
                val jumpInset = (56 * app.resources.displayMetrics.density).roundToInt()
                // Compose exposes virtual descendants through the current window.
                val visible = Condition<UiObject2, Boolean> { _ -> device.hasObject(target) }
                var traversed = false
                check(
                    device.waitCondition {
                        if (hasObject(target)) return@waitCondition true
                        if (traversed) return@waitCondition false
                        val container = findObject(scrollable) ?: return@waitCondition false
                        try {
                            // Start above the jump button. Re-read virtual nodes if the
                            // transcript changes while a gesture is in progress.
                            container.setGestureMargins(0, 0, 0, jumpInset)
                            val found =
                                container.scrollUntil(Direction.UP, visible) ||
                                    container.scrollUntil(Direction.DOWN, visible)
                            traversed = !found
                            found
                        } catch (_: StaleObjectException) {
                            false
                        }
                    },
                ) {
                    "Native reply was not visible: $value"
                }
                if (!device.hasObject(target)) {
                    // The timeline can stop scrolling as the updated reply is laid out.
                    if (device.findObject(scrollable)?.scrollUntil(Direction.UP, visible) != true) {
                        device.findObject(scrollable)?.scrollUntil(Direction.DOWN, visible)
                    }
                }
                text(value)
            }
            fun condition(description: String = "Native realtime condition", check: () -> Boolean) {
                step = description
                if (!device.waitCondition { check() }) throw AssertionError(diagnostics())
            }
            val stopAction = app.pkgDesc(R.string.controls_stop)
            fun clickStop() {
                step = "Locate enabled Stop button"
                val button = checkNotNull(device.waitObject(stopAction))
                stopBounds = button.visibleBounds.toString()
                button.click()
            }
            fun ime(visible: Boolean) {
                step = "Native realtime condition"
                awaitIme(scenario, visible, ::diagnostics)
            }
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                chatJob = ready.chats.viewModelScope.coroutineContext[Job]
                chats = ready.chats
                historyModel = ready.history
                historyJob = ready.history.viewModelScope.coroutineContext[Job]
                updates = ready.updates
                composer = ready.composer
                controls = ready.controls
            }
            condition { chats?.uiState?.value?.threads?.any { it.id == CHAT_PERSONAL } == true }
            reveal("Personal chat")
            text("Personal chat").click()
            step = "Load conversation history while realtime is connecting"
            val reply = app.pkgSelector().textContains("Native history")
            assertNotNull(device.waitObject(reply))
            assertFalse(device.hasObject(label(app.getString(UiR.string.okou_retry))))
            editor(enabled = true).click()
            ime(true)
            // The composer offers the follow-up in the place of Send while its draft is empty.
            step = "Accept the suggested follow-up in the composer"
            val accept = app.pkgDesc(R.string.composer_accept_followup)
            checkNotNull(device.waitObject(accept)).click()
            condition("The suggestion fills the draft and focuses it") {
                val input = device.findObject(editText())
                input?.text == followupPrompt && input.isFocused
            }
            condition("Accept gives its place back to Send") { !device.hasObject(accept) }
            val expectedDraft = "$followupPrompt\nKeep this draft"
            editor(enabled = true).text = expectedDraft
            condition("The suggestion stays editable") {
                device.findObject(editText())?.text == expectedDraft
            }
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            ime(false)
            val replyBounds = checkNotNull(device.findObject(reply)).visibleBounds
            external.snapshot.value =
                external.snapshot.value.copy(phase = RealtimePhase.Unavailable)
            condition("Disconnect keeps the conversation visible without a retry action") {
                updates?.phase?.value == RealtimePhase.Unavailable &&
                    device.findObject(reply)?.visibleBounds == replyBounds &&
                    listOf(UiR.string.okou_retry, R.string.recovery_retry).none {
                        device.hasObject(label(app.getString(it)))
                    }
            }

            val sequence = AtomicLong(41)
            val title = AtomicReference("Changed on another client")
            fixture.events = { request ->
                val seq = sequence.get()
                val fresh =
                    (request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0) < seq
                jsonResponse(
                    """{"events":[${if (fresh) chatEventWire(seq = seq, id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa${if (seq == 41L) "41" else "52"}", kind = "renamed", title = title.get()) else ""}],"hasMore":false}""",
                )
            }
            val extraId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
            fixture.historyRows = { request ->
                val cursor = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
                val thread = checkNotNull(request.requestUrl).pathSegments[2]
                val original =
                    listOf(
                        17L to
                            historyEventWire(
                                "input",
                                17,
                                thread,
                                "input.prompt",
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello history"}]}}""",
                            ),
                        23L to historyEventWire("output", 23, thread),
                        37L to
                            historyEventWire(
                                HISTORY_LAST_EVENT,
                                37,
                                thread,
                                "run.completed",
                                "null",
                            ),
                        41L to
                            historyEventWire(
                                extraId,
                                41,
                                thread,
                                "input.automation",
                                """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"External automation"}]}}""",
                                run = null,
                            ),
                    )
                val rows = original.filter { it.first > cursor }.joinToString(",") { it.second }
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$extraId","lastSeqId":41},"hasMore":false}""",
                )
            }
            external.snapshot.value =
                RealtimeSnapshot(RealtimePhase.Connected, 1, changes = ChatChanges(resync = true))
            text("Changed on another client")
            val queueTitle = app.getString(R.string.conversation_queue_count, 1)
            step = "Open the externally updated queue"
            checkNotNull(device.waitObject(app.pkgDesc(queueTitle))).click()
            text("External automation")
            // The queue can close without the accessibility event awaited by pressBack().
            assertTrue("Could not inject Back", device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            condition("System Back closes the queue") { !device.hasObject(label(queueTitle)) }
            assertEquals(expectedDraft, checkNotNull(device.findObject(editText())).text)

            reveal("Changed on another client")
            val opened = external.opened.get()
            scenario.moveToState(Lifecycle.State.CREATED)
            condition { external.closed.get() == opened }
            title.set("Changed while backgrounded")
            sequence.set(52)
            scenario.moveToState(Lifecycle.State.RESUMED)
            condition { external.opened.get() == opened + 1 }
            text("Changed while backgrounded")
            // Confirmed active-run ownership enables transient output on the same observation.
            val activeRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val activeInput = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            val streamedEvent = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
            val savedOutput = AtomicReference(false)
            fixture.historyRows = { request ->
                val cursor = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
                val saved = savedOutput.get()
                val rows = buildList {
                    if (cursor < 53)
                        add(
                            historyEventWire(
                                activeInput,
                                53,
                                CHAT_PERSONAL,
                                "input.prompt",
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Start live output"}]}}""",
                                activeRun,
                            ),
                        )
                    if (saved && cursor < 54)
                        add(
                            historyEventWire(
                                streamedEvent,
                                54,
                                CHAT_PERSONAL,
                                "output.message",
                                """{"content":"Saved native answer"}""",
                                activeRun,
                            ),
                        )
                }
                    .joinToString(",")
                val lastId = if (saved) streamedEvent else activeInput
                val lastSeq = if (saved) 54 else 53
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$lastId","lastSeqId":$lastSeq},"hasMore":false}""",
                )
            }
            external.invalidate()
            condition { external.target.value?.runId == activeRun }
            fun chunk(index: Long, value: String) =
                RunOutputSignal.Delta(
                    SessionOutputDelta(
                        CHAT_PERSONAL,
                        activeRun,
                        streamedEvent,
                        "native-output",
                        CHAT_DATE,
                        index,
                        value,
                    ),
                )
            external.output(chunk(0, "Live native "))
            external.output(chunk(0, "duplicate"))
            external.output(chunk(1, "answer"))
            condition {
                historyModel
                    ?.output
                    ?.state
                    ?.value
                    ?.messages
                    ?.singleOrNull()
                    ?.blocks
                    ?.singleOrNull()
                    ?.text == "Live native answer"
            }
            reveal("Live native answer")
            external.output(chunk(3, " after a gap"))
            condition {
                historyModel
                    ?.output
                    ?.state
                    ?.value
                    ?.messages
                    ?.singleOrNull()
                    ?.blocks
                    ?.singleOrNull()
                    ?.text == "Live native answer after a gap"
            }
            external.snapshot.value =
                external.snapshot.value.copy(phase = RealtimePhase.Unavailable)
            condition {
                historyModel?.output?.state?.value?.phase ==
                    ai.okou.android.chat.RunOutputPhase.CatchingUp
            }
            text("Live native answer after a gap")
            external.snapshot.value =
                external.snapshot.value.copy(
                    phase = RealtimePhase.Connected,
                    revision = external.snapshot.value.revision + 1,
                )
            external.output(chunk(4, " after reconnect"))
            reveal("Live native answer after a gap after reconnect")
            savedOutput.set(true)
            external.invalidate()
            reveal("Saved native answer")
            assertFalse(device.hasObject(label("Live native answer after a gap after reconnect")))
            condition { historyModel?.output?.state?.value?.messages?.isEmpty() == true }
            // The real follow-up route accepts a new input; stop keeps that queued input intact.
            val followup = AtomicReference<String?>()
            val interrupted = AtomicReference<JsonObject?>()
            val publishControl = AtomicBoolean()
            fixture.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when {
                    request.method == "POST" && path == "/api/chat/events" -> {
                        val wire =
                            Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                        if ("interruptsRunId" in wire) {
                            controlPosts.incrementAndGet()
                            interrupted.set(wire)
                            controlResponse.await()
                            // A post-commit failure is uncertain. Recovery must only read back.
                            jsonResponse(
                                    """{"error":{"code":"CONTROL_UNCERTAIN","message":"Result unavailable"}}""",
                                )
                                .setResponseCode(503)
                        } else {
                            followup.set(wire.getValue("clientEventId").jsonPrimitive.content)
                            jsonResponse("""{"threadId":"$CHAT_PERSONAL"}""").setResponseCode(201)
                        }
                    }
                    path.contains("/inputs/") -> {
                        val id = checkNotNull(followup.get())
                        jsonResponse(
                            """{"threadId":"$CHAT_PERSONAL","eventId":"$id","input":{"eventId":"$id","seqId":55,"createdAt":"$CHAT_DATE"},"replacement":null,"status":"queued","runId":null,"terminal":null}""",
                        )
                    }
                    else -> null
                }
            }
            fixture.historyRows = { request ->
                val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
                val rows = buildList {
                    add(
                        historyEventWire(
                            activeInput,
                            53,
                            type = "input.prompt",
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Start live output"}]}}""",
                            run = activeRun,
                        ),
                    )
                    add(
                        historyEventWire(
                            streamedEvent,
                            54,
                            payload = """{"content":"Saved native answer"}""",
                            run = activeRun,
                        ),
                    )
                    followup.get()?.let {
                        add(
                            historyEventWire(
                                it,
                                55,
                                type = "input.prompt",
                                payload =
                                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Native follow-up"}]}}""",
                                run = null,
                            ),
                        )
                    }
                    if (publishControl.get())
                        interrupted.get()?.let {
                            add(
                                historyEventWire(
                                    it.getValue("clientEventId").jsonPrimitive.content,
                                    56,
                                    type = "control.interrupt",
                                    payload = "null",
                                    run = activeRun,
                                ),
                            )
                        }
                }
                    .map { ai.okou.android.chat.HistoryEvent.decode(it) }
                val last = rows.last()
                jsonResponse(
                    """{"rows":[${rows.filter { it.seqId > since }.joinToString(",") { it.archiveJson() }}],"cursor":{"lastEventId":"${last.id}","lastSeqId":${last.seqId}},"hasMore":false}""",
                )
            }
            val followupEditor = checkNotNull(device.findObject(editText()))
            followupEditor.setText("Native follow-up")
            checkNotNull(
                    device.waitObject(
                        app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true),
                    ),
                )
                .click()
            condition { followup.get() != null }
            condition {
                historyModel?.uiState?.value?.transcript?.messages?.any {
                    it.id == followup.get()
                } == true
            }
            checkNotNull(device.findObject(editText())).setText("Keep this draft")
            // Fixture receipt/transcript presence do not complete the composer or its layout.
            condition("Follow-up accepted and next draft durably synchronized") {
                val state = composer?.uiState?.value ?: return@condition false
                val entry = state.entry(target)
                entry.receipt?.eventId == followup.get() &&
                    entry.pending == null &&
                    entry.text == "Keep this draft" &&
                    target.key !in state.busy &&
                    state.persistence == ComposerPersistence.Durable &&
                    state.sync(target) == ComposerSync.Saved
            }
            // Stop takes the place of Send only while the draft is empty.
            condition("A draft keeps Send in place of Stop") { !device.hasObject(stopAction) }
            checkNotNull(device.findObject(editText())).setText("")
            condition("The emptied draft is durable") {
                val state = composer?.uiState?.value ?: return@condition false
                state.entry(target).text.isEmpty() &&
                    state.persistence == ComposerPersistence.Durable
            }
            clickStop()
            condition("Single interrupt reaches transport while the response is held") {
                controlPosts.get() == 1 &&
                    interrupted.get()?.getValue("interruptsRunId")?.jsonPrimitive?.content ==
                        activeRun &&
                    controls?.uiState?.value?.phases?.values?.singleOrNull() ==
                        RunControlPhase.Sending
            }
            condition("Stop stays in place, disabled, while its request is held") {
                generateSequence(device.findObject(stopAction)) { it.parent }
                    .take(2)
                    .any { !it.isEnabled }
            }
            checkNotNull(device.findObject(editText())).setText("Keep this draft")
            condition("Only the Stop action leaves the running layout") {
                !device.hasObject(stopAction)
            }
            reveal("Native follow-up")
            reveal(app.getString(R.string.conversation_processing))
            assertFalse(
                device.hasObject(label(app.getString(R.string.conversation_stop_unconfirmed))),
            )
            assertEquals(
                activeRun,
                interrupted.get()!!.getValue("interruptsRunId").jsonPrimitive.content,
            )
            scenario.onActivity {
                assertEquals(1, controls?.uiState?.value?.pending?.size)
            }
            assertEquals(1, controlPosts.get())
            external.snapshot.value =
                external.snapshot.value.copy(phase = RealtimePhase.Unavailable)
            condition { updates?.phase?.value == RealtimePhase.Unavailable }
            publishControl.set(true)
            controlResponse.countDown()
            external.snapshot.value =
                external.snapshot.value.copy(
                    phase = RealtimePhase.Connected,
                    revision = external.snapshot.value.revision + 1,
                    changes = ChatChanges(resync = true),
                )
            condition { controls?.uiState?.value?.pending?.isEmpty() == true }
            reveal(app.getString(R.string.conversation_run_paused))
            reveal("Native follow-up")
            reveal(app.getString(R.string.conversation_run_queued))
            assertEquals(1, controlPosts.get())
            assertTrue(
                historyModel?.uiState?.value?.transcript?.messages?.any {
                    it.id == followup.get() && it.runId == null
                } == true,
            )
            // A later failed run uses the installed recovery card and a new literal continue.
            val recovery = RecoveryApiFixture(fixture)
            recovery.model = null
            recovery.provider = "built-in"
            val recoveryRun = "abababab-abab-4bab-8bab-abababababab"
            recovery.set(
                RecoveryApiFixture.input(58, followup.get(), recoveryRun),
                RecoveryApiFixture.failure("provider_server_error", 59, run = recoveryRun),
            )
            recovery.send = { wire ->
                recovery.rows.set(
                    recovery.rows.get() +
                        ai.okou.android.chat.HistoryEvent.decode(
                            historyEventWire(
                                wire.getValue("clientEventId").jsonPrimitive.content,
                                60,
                                type = "input.prompt",
                                payload = "{\"userMessage\":${wire.getValue("userMessage")}}",
                                run = null,
                            ),
                        ),
                )
                jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
                    .setResponseCode(201)
            }
            external.invalidate(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
            condition("The failure is confirmed before scrolling to the recovery action") {
                historyModel?.uiState?.value?.transcript?.messages?.any {
                    it.id == RecoveryApiFixture.FAILURE && it.status == "run.failed"
                } == true
            }
            reveal(app.getString(UiR.string.okou_retry))
            text(app.getString(UiR.string.okou_retry)).click()
            condition { recovery.inputs.size == 1 }
            assertEquals(
                "continue",
                recovery.inputs.single().getValue("prompt").jsonPrimitive.content,
            )
            external.invalidate(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
            condition {
                historyModel?.uiState?.value?.transcript?.messages?.any {
                    it.id ==
                        recovery.inputs.single().getValue("clientEventId").jsonPrimitive.content
                } == true
            }
            assertTrue(checkNotNull(device.findObject(editText())).text.contains("Keep this draft"))
        }
}
