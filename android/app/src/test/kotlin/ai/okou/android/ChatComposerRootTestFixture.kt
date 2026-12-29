package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.preferences.MemberPreferences
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import java.util.UUID
import java.util.concurrent.*
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.*
import org.junit.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContentResolver

open class ComposerRootApplication : TestOkouApplication() {
    lateinit var fixture: ComposerApiFixture
    lateinit var cacheSnapshot: ChatCacheSnapshot
    val contextGate = CountDownLatch(1)
    val sendGate = CountDownLatch(1)
    var preferencesResponse = CompletableDeferred(Unit)
    val journalDirectory by lazy { noBackupFilesDir.resolve("composer-root-${UUID.randomUUID()}") }

    protected open fun createJournalStore() = ComposerJournalStore(this, journalDirectory)

    override fun onCreate() {
        fixture = ComposerApiFixture()
        fixture.beforeContextReturn = { contextGate.await() }
        fixture.beforeSendReturn = { sendGate.await() }
        chatService = fixture.workspace
        composerService = fixture.service
        workflows = fixture.workspace.workflowService
        journalStore = createJournalStore()
        cacheSnapshot = ChatCacheSnapshot(noBackupFilesDir.resolve("chat-list"), chatCache)
        super.onCreate()
    }

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val service = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by service {
            override suspend fun preferences(): MemberPreferences {
                preferencesResponse.await()
                return service.preferences()
            }
        }
    }
}

class HeldComposerJournalApplication : ComposerRootApplication() {
    val readDrafts = CountDownLatch(1)

    override fun createJournalStore(): ComposerJournalStore {
        val disk = Dispatchers.IO.limitedParallelism(1)
        disk.dispatch(EmptyCoroutineContext) { readDrafts.await(30, TimeUnit.SECONDS) }
        return ComposerJournalStore(this, journalDirectory, disk)
    }
}

open class DraftModelRootApplication : ComposerRootApplication() {
    internal lateinit var modelFixture: DefaultModelApiFixture

    override fun onCreate() {
        super.onCreate()
        modelFixture = DefaultModelApiFixture(fixture.chats)
        recoveryService = fixture.workspace
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal abstract class ChatComposerRootTestFixture : MainActivityFixture() {
    protected var editorJob: Job? = null
        private set

    protected var listJob: Job? = null
        private set

    protected var historyJob: Job? = null
        private set

    private var chatArtifactsJob: Job? = null

    protected var editor: ChatComposerModel? = null
        private set

    protected var replacement: ActivityScenario<MainActivity>? = null
    protected var cleanupApplication: ComposerRootApplication? = null

    protected fun startWithModelCatalog(
        configure: DefaultModelApiFixture.() -> Unit,
    ): HeldModelDefaultApplication {
        val app = compose.activity.application as HeldModelDefaultApplication
        cleanupApplication = app
        // The initial catalog read can start independently of the new-chat context request.
        releaseLatches(app.catalogGate.release, app.contextGate) { app.modelFixture.configure() }
        return app
    }

    protected fun openPersonalChat(capture: Boolean = true) {
        (compose.activity.application as ComposerRootApplication).contextGate.countDown()
        awaitLabel("Personal chat").performClick()
        if (capture) captureOwners()
    }

    protected fun messageText(eventId: String, text: String) =
        unmergedNode(hasText(text) and inTag("message_$eventId"))

    protected fun messageDelivery(eventId: String, status: String) =
        unmergedNode(stateDesc(status) and inTag("message_$eventId"))

    /** Wait for ConversationRoute to restore its reading anchor and mount the pending bubble. */
    protected fun awaitMessageBubbleDisplayed(eventId: String) {
        compose.waitUntil("pending message $eventId is displayed", 10_000) {
            unmergedTag("message_body_$eventId").isDisplayed()
        }
    }

    /** The sending mark waits until a send turns out to be slow. */
    protected fun assertSlowSendShown(eventId: String) {
        awaitMessageBubbleDisplayed(eventId)
        compose.mainClock.advanceTimeBy(OkouMotion.sendingIndicatorDelayMillis + 100L)
        messageDelivery(eventId, "Sending…").assertIsDisplayed()
    }

    protected fun awaitConversation(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            // Drive composition and Main-looper HTTP completions before reading the fixture.
            compose.onAllNodesWithTag("conversation").fetchSemanticsNodes()
            condition()
        }

    protected fun captureOwners(activity: MainActivity = compose.activity): Unit = onIdle {
        val state = activity.sessionModel().uiState.value
        val opened = state.opening as? OpeningWorkspace.Authorized
        val composer = checkNotNull(state.ready?.composer ?: opened?.composer)
        val chats = checkNotNull(state.ready?.chats ?: opened?.chats)
        editorJob = composer.viewModelScope.coroutineContext[Job]
        editor = composer
        listJob = chats.viewModelScope.coroutineContext[Job]
        val history = checkNotNull(state.ready?.history ?: opened?.history)
        historyJob = history.viewModelScope.coroutineContext[Job]
        // Losing history access also evicts the catalog on a separate cache writer.
        val entries = checkNotNull(state.ready?.entries ?: opened?.entries)
        chatArtifactsJob = entries.chatArtifacts.viewModelScope.coroutineContext[Job]
    }

    @After
    fun close() {
        val app = cleanupApplication ?: compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        app.sendGate.countDown()
        runAllCleanups(
            { replacement?.close() },
            { compose.activityRule.scenario.close() },
            {
                compose.waitUntil(10_000) {
                    // Finish cancellation callbacks on Robolectric's paused Main looper.
                    shadowOf(Looper.getMainLooper()).idle()
                    editorJob?.isCompleted != false &&
                        listJob?.isCompleted != false &&
                        historyJob?.isCompleted != false &&
                        chatArtifactsJob?.isCompleted != false
                }
            },
            { runBlocking { checkNotNull(app.journalStore).close() } },
            { app.fixture.close() },
            { app.cacheSnapshot.restore() },
        )
    }
}

internal fun ChatComposerRootTestFixture.input() = tag("message_input")

internal fun ChatComposerRootTestFixture.sendButton() = desc("Send")

internal fun ChatComposerRootTestFixture.clickPickerBack() =
    node(hasContentDescription("Back") and inTag("model-picker")).performClick()

internal fun ChatComposerRootTestFixture.readySession(activity: MainActivity = compose.activity) =
    compose.runOnIdle {
        checkNotNull(activity.sessionModel().uiState.value.ready)
    }

/** The open composer's model control, which names the chosen model in its state. */
internal fun modelMark(label: String) =
    hasTestTag("composer-model") and
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)

/** The open model sheet's row, which names the chosen model. */
internal fun modelRow(label: String) = hasTestTag("chat-model-list") and hasText(label)

/** Opens the model list and picks [label], which returns to the settings page. */
internal fun ChatComposerRootTestFixture.chooseModel(label: String) {
    val row = hasTestTag("chat-model-list") and isEnabled()
    waitExists(row)
    node(row).performClick()
    val choice = hasText(label) and isSelectable() and inTag("model-picker")
    waitExists(choice)
    node(choice).scrollAndClick()
    waitExists(modelRow(label))
}

/** Picks [option] in the value menu of the row with [tag]. */
internal fun ChatComposerRootTestFixture.chooseValue(tag: String, option: String) {
    waitExists(hasTestTag(tag))
    tag(tag).performClick()
    val item = hasText(option) and hasAnyAncestor(isPopup())
    waitExists(item)
    node(item).clickAndExpect { waitGone(item) }
}

internal fun ComposerRootApplication.enableAttachmentFixture(
    uploadedNames: MutableList<String>,
    uploadedTypes: MutableList<String> = mutableListOf(),
    extension: String? = "jpg",
) {
    val delegate = composerService
    val suffix = extension?.let { ".$it" }.orEmpty()
    val uploads =
        stubAttachmentService(
            upload = { file, attachment ->
                uploadedNames += attachment.filename
                uploadedTypes += attachment.contentType
                ChatAttachmentReference(
                    attachment.key,
                    attachment.filename,
                    attachment.contentType,
                    file.length(),
                    "/artifacts/${attachment.key.replace("-", "")}$suffix",
                )
            },
        ) { _, text, attachments ->
            fixture.drafts["/api/chat-drafts/composer"] = plainDraftDocument(text, attachments)
        }
    composerService =
        object : ChatComposerService by delegate {
            override val attachmentService: ChatAttachmentService = uploads
        }
}

open class ComposerReceiveContentApplication : ComposerRootApplication() {
    val uploadedFilenames = CopyOnWriteArrayList<String>()

    override fun onCreate() {
        super.onCreate()
        enableAttachmentFixture(uploadedFilenames, extension = null)
    }
}

internal fun imageClip(uri: Uri): ClipData =
    ClipData(ClipDescription("image", arrayOf("image/png")), ClipData.Item(uri))

internal fun registerTestContentProvider(
    context: Context,
    authority: String,
    path: String,
    displayName: String?,
    mimeType: String?,
    bytes: ByteArray,
    contentResolver: ContentResolver = context.contentResolver,
): Uri =
    registerCountingContentProvider(
            context,
            authority,
            path,
            displayName,
            mimeType,
            bytes,
            contentResolver = contentResolver,
        )
        .first

internal fun registerCountingContentProvider(
    context: Context,
    authority: String,
    path: String,
    displayName: String?,
    mimeType: String?,
    bytes: ByteArray,
    streamTypes: Array<String>? = null,
    contentResolver: ContentResolver = context.contentResolver,
): Pair<Uri, AttachmentMetadataProvider> {
    val uri = Uri.parse("content://$authority/$path")
    val provider =
        AttachmentMetadataProvider(mimeType, displayName, bytes.size.toLong(), streamTypes)
    provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
    ShadowContentResolver.registerProviderInternal(authority, provider)
    shadowOf(contentResolver).registerInputStream(uri, bytes.inputStream())
    return uri to provider
}

class HeldModelDefaultApplication : DraftModelRootApplication() {
    val catalogGate = LatchGate()

    override fun onCreate() {
        super.onCreate()
        modelFixture.beforeCatalogReturn = { catalogGate.hold() }
    }
}

class ReplyForkTestApplication : TestOkouApplication() {
    internal val fixture = ComposerApiFixture(simulateHistory = false)

    val readDrafts = CountDownLatch(1)

    override fun onCreate() {
        val disk = Dispatchers.IO.limitedParallelism(1)
        disk.dispatch(EmptyCoroutineContext) { readDrafts.await() }
        journalStore = ComposerJournalStore(this, dispatcher = disk)
        DefaultModelApiFixture(fixture.chats)
        fixture.chats.installSettings()
        chatService = fixture.workspace
        recoveryService = fixture.workspace
        composerService = fixture.service
        super.onCreate()
    }
}
