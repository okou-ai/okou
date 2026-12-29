package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.state.SettingsDestination
import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
internal class DefaultModelSettingTest : ActivityFileFixture() {

    @Test
    fun unknownAndFailedDefaultModelCatalogExposeOneDisabledEntry() {
        val finishCatalogRead = CompletableDeferred<Unit>()
        val displayedModel = mutableStateOf<DefaultModelSettings?>(null)
        withSettingFixture(
            wrapService = { api ->
                object : WorkspaceSession by api.service {
                    override suspend fun userModels(): UserModelCatalog {
                        finishCatalogRead.await()
                        throw httpError(400)
                    }
                }
            },
            onFailure = {},
            startOverview = false,
            content = { _, snackbar ->
                DefaultModelSetting(displayedModel.value, snackbar, onFeedbackInOverlay = {})
            },
        ) {
            val row = text("Default model")
            row.assertIsNotEnabled().assertHasNoClickAction().assertTextEquals("Default model")
            onIdle {
                model.foreground(true)
                model.showSettings(SettingsDestination.Overview)
                displayedModel.value = model
            }
            awaitState { record != null && catalogReadStartedAt != null }
            row.assertIsNotEnabled().assertHasNoClickAction().assertTextEquals("Default model")
            finishCatalogRead.complete(Unit)
            val failure = str(UiR.string.chat_list_first_load_failed)
            waitAny(hasText(failure), 5_000)
            row.assertIsNotEnabled()
                .assertHasNoClickAction()
                .assertTextEquals("Default model", failure)
                .assert(politeLiveRegion)
        }
    }

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w640dp-h360dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactPanelUsesTheFullHeaderWidthAndAlignsTheDescriptionAndSwitch() =
        withEmailSubscriptionSheet(completeRead = true) {
            val bar = tag("compact-panel-top-app-bar").bounds()
            val description = text(str(SettingsR.string.settings_email_scope)).displayedBounds()
            val toggle = switch().displayedBounds()
            // The card spans the panel's 16dp content edge; the scope is the section note under
            // it, inset 16dp from the card's edge as a SwiftUI Form insets section text.
            assertEquals(bar.left + 16.dp, toggle.left)
            assertEquals(bar.right - 16.dp, toggle.right)
            assertEquals(toggle.left + 16.dp, description.left)
            assertTrue(description.top >= toggle.bottom)
        }

    @Test
    fun closingPanelBeforeFailureReportsSettingsNoticeWithoutReplayingOnReopen() =
        withEmailSubscriptionSheet(completeRead = true) {
            val row = switch().assertIsOff().assertIsEnabled()
            val failed = failedNotice()
            row.performClick().assertIsOn().assertIsEnabled()
            node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            row.assertDoesNotExist()
            onIdle { write.complete(Unit) }
            assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)
            text(str(SettingsR.string.settings_email_updates)).performClick()
            switch().assertIsOff().assertIsEnabled()
            failed.assertDoesNotExist()
        }

    private inner class EmailSheetFixture(
        val read: CompletableDeferred<Unit>,
        val write: CompletableDeferred<Unit>,
        val notices: MutableList<SettingsNotice>,
    ) {
        fun switch() =
            node(hasText(str(SettingsR.string.settings_email_receive)) and isToggleable())

        fun failedNotice() = text(str(SettingsR.string.settings_email_save_failed))
    }

    private fun withEmailSubscriptionSheet(
        completeRead: Boolean = false,
        block: EmailSheetFixture.() -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val read = CompletableDeferred<Unit>().apply { if (completeRead) complete(Unit) }
            val write = CompletableDeferred<Unit>()
            val notices = mutableListOf<SettingsNotice>()
            val sheet = EmailSheetFixture(read, write, notices)
            try {
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun emailSubscription(): EmailSubscription {
                            read.await()
                            return EmailSubscription(
                                false,
                                "qa@x.test",
                                EmailDeliveryStatus.AVAILABLE,
                            )
                        }

                        override suspend fun updateEmailSubscription(
                            subscribed: Boolean,
                        ): EmailSubscriptionUpdate {
                            check(subscribed)
                            write.await()
                            throw httpError(400)
                        }
                    }
                val model =
                    EmailSubscriptionSettings(
                        owner,
                        service,
                        api.identity,
                        cache = null,
                        authorized = { true },
                        onSessionFailure = {},
                        nowMillis = System::currentTimeMillis,
                        notice = notices::add,
                    )
                compose.setOkouContent { EmailSubscriptionSetting(model) {} }
                text(str(SettingsR.string.settings_email_updates)).performClick()
                sheet.block()
            } finally {
                owner.cancel()
            }
        }
    }

    private inner class SettingFixture(
        val fixture: DefaultModelApiFixture,
        val model: DefaultModelSettings,
    ) {
        fun awaitState(
            description: String = "Model state ready",
            predicate: DefaultModelState.() -> Boolean,
        ) = waitIdle(description) { model.state.value.predicate() }

        fun awaitLoaded() =
            awaitState("Saved model and catalog are loaded") { options != null && record != null }

        fun awaitSave(count: Int, description: String = "Model preference is confirmed") =
            awaitState(description) { fixture.writes.size == count && pending == null }

        fun reforeground(update: DefaultModelApiFixture.() -> Unit = {}): Unit = onIdle {
            model.foreground(false)
            fixture.update()
            model.foreground(true)
        }
    }

    private fun withSettingFixture(
        gptModel: String = "gpt-test",
        gptLabel: String = "GPT 5.6 Sol",
        configureFixture: DefaultModelApiFixture.() -> Unit = {},
        seedRecord: DefaultModelRecord? = null,
        wrapService: (ChatListApiFixture) -> WorkspaceSession = { it.service },
        onFailure: (Exception) -> Unit = { throw it },
        startOverview: Boolean = true,
        content: @Composable (DefaultModelSettings, SnackbarHostState) -> Unit =
            { model, snackbar ->
                DefaultModelSetting(model, snackbar, onFeedbackInOverlay = {})
            },
        block: SettingFixture.() -> Unit,
    ): Unit =
        ChatListApiFixture().use { api ->
            withFixtureScope(SupervisorJob() + Dispatchers.Main.immediate) { scope ->
                val fixture =
                    DefaultModelApiFixture(api, gptModel, gptLabel).apply(configureFixture)
                val file = temporary.newFolder().resolve("default-model.preferences_pb")
                val store = DefaultModelStore(PreferenceDataStoreFactory.create { file }, scope)
                if (seedRecord != null) store.save(api.identity, seedRecord)
                val model =
                    DefaultModelSettings(
                        scope,
                        wrapService(api),
                        api.identity,
                        store,
                        { true },
                        onFailure = onFailure,
                    )
                if (startOverview)
                    compose.runOnUiThread {
                        model.foreground(true)
                        model.showSettings(SettingsDestination.Overview)
                    }
                val snackbar = SnackbarHostState()
                compose.setOkouContent { content(model, snackbar) }
                SettingFixture(fixture, model).block()
            }
        }

    private fun str(@StringRes id: Int) = compose.activity.getString(id)
}
