package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.PaneFeedback
import ai.okou.android.SettingsRow
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.state.SettingsDestination
import ai.okou.android.withKeyboardInput
import ai.okou.android.withTestFontScale
import ai.okou.android.withTouchModeDisabled
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class DefaultModelSettingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun unknownAndFailedDefaultModelCatalogExposeOneDisabledEntry() {
        val finishCatalogRead = CompletableDeferred<Unit>()
        val displayedModel = mutableStateOf<DefaultModelSettings?>(null)
        withSettingFixture(
            wrapService = { api ->
                object : WorkspaceSession by api.service {
                    override suspend fun userModels(): UserModelCatalog {
                        finishCatalogRead.await()
                        throw ApiFailure.Http(400, null, null, null)
                    }
                }
            },
            onFailure = {},
            startOverview = false,
            content = { _, snackbar ->
                DefaultModelSetting(displayedModel.value, snackbar, onFeedbackInOverlay = {})
            },
        ) {
            val row = compose.onNodeWithText("Default model")
            row.assertIsNotEnabled().assertHasNoClickAction().assertTextEquals("Default model")

            compose.runOnIdle {
                model.foreground(true)
                model.showSettings(SettingsDestination.Overview)
                displayedModel.value = model
            }
            awaitState { record != null && catalogReadStartedAt != null }
            row.assertIsNotEnabled().assertHasNoClickAction().assertTextEquals("Default model")
            finishCatalogRead.complete(Unit)
            val failure = compose.activity.getString(UiR.string.chat_list_first_load_failed)
            waitForText(failure)
            row.assertIsNotEnabled()
                .assertHasNoClickAction()
                .assertTextEquals("Default model", failure)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
        }
    }

    @Test
    fun fastUsesCatalogMultiplierAndResetsWhenSelectingAnotherModelOrAuto() =
        withTouchModeDisabled {
            withSettingFixture(
                gptModel = "gpt-6.2-sol",
                gptLabel = "GPT 6.2 Sol",
                configureFixture = { gptFastMultiplier = null },
                seedRecord =
                    DefaultModelRecord(
                        confirmed = DefaultModelPreference("gpt-6.2-sol", null, emptyMap()),
                    ),
            ) {
                awaitLoaded()
                compose.onNodeWithText("Default model").performClick()
                val gpt = selectable("GPT 6.2 Sol")
                val claude = selectable("Claude Sonnet 5")
                val auto = selectable("Okou")
                val fast = compose.onNodeWithText("Fast mode")
                gpt.assertIsSelected()
                fast.assertDoesNotExist()

                reforeground { gptFastMultiplier = 3.12567 }
                awaitState("Fast multiplier from the updated catalog is available") {
                    selected?.fastMultiplier == 3.12567
                }
                compose
                    .onNodeWithText(
                        "When on, uses 3.12567× as much of your ChatGPT subscription as standard mode",
                    )
                    .assertIsDisplayed()
                fast.assertIsOff().performClick().assertIsOn()
                awaitSave(1)
                assertEquals(JsonPrimitive("priority"), fixture.writes.last()["serviceTier"])

                val effort = effortNode()
                effort.requestFocus().assertIsFocused().performKeyInput {
                    pressKey(Key.DirectionRight)
                }
                effort.assertIsFocused()
                awaitSave(2)
                effort.assertStateDescription("High")
                assertEquals(JsonPrimitive("priority"), fixture.writes.last()["serviceTier"])
                assertEquals(
                    JsonPrimitive("high"),
                    fixture.writes.last()["modelSettingsPatch"]?.jsonObject?.get("effort"),
                )

                claude.performClick().assertIsSelected()
                awaitSave(3)
                fast.assertDoesNotExist()
                assertEquals(JsonNull, fixture.writes.last()["serviceTier"])

                gpt.performClick().assertIsSelected()
                awaitSave(4)
                fast.assertIsOff()
                effort.assertStateDescription("High")
                auto.performClick().assertIsSelected()
                awaitSave(5)
                fast.assertDoesNotExist()
                assertEquals(JsonNull, fixture.writes.last()["selectedModel"])
                assertEquals(JsonNull, fixture.writes.last()["serviceTier"])

                gpt.performClick().assertIsSelected()
                awaitSave(6)
                fast.assertIsOff()
                fast.requestFocus().assertIsFocused()
                reforeground { gptFastMultiplier = 0.0 }
                awaitState("Invalid Fast multiplier is ignored") {
                    selected?.fastMultiplier == null
                }
                fast.assertDoesNotExist()
                gpt.assertIsFocused()

                reforeground { gptFastMultiplier = 2.0 }
                awaitState("Fast returns with a valid multiplier") {
                    selected?.fastMultiplier == 2.0
                }
                fast.requestFocus().assertIsFocused()
                reforeground { planRestricted = true }
                awaitState("Selected model becomes unavailable") { selected?.canSelect == false }
                fast.assertDoesNotExist()
                compose.onNodeWithContentDescription("Back").assertIsFocused()
                assertEquals(6, fixture.writes.size)
            }
        }

    @Test
    fun reasoningEffortKeepsFocusAcrossModelsAndReturnsFocusWhenHidden() = withTouchModeDisabled {
        val model =
            DefaultModelChoice(
                "gpt",
                "GPT 6.2 Sol",
                canSelect = true,
                efforts = listOf(ModelEffort.MEDIUM, ModelEffort.HIGH),
                defaultEffort = ModelEffort.MEDIUM,
                fastMultiplier = null,
            )
        val other = model.copy(id = "claude", label = "Claude", defaultEffort = ModelEffort.HIGH)
        val choices = mutableStateOf(listOf(model, other))
        val selectedId = mutableStateOf(model.id)
        val changes = mutableStateListOf<Pair<String, ModelEffort>>()
        setPickerContent(
            choices = { choices.value },
            selectedId = { selectedId.value },
            effort = { changes.lastOrNull { it.first == selectedId.value }?.second },
            selectEffort = { changes.add(selectedId.value to it) },
        )
        val effort = effortNode()
        val gpt = selectable(model.label)
        effort.requestFocus().assertIsFocused()

        effort.performKeyInput { keyDown(Key.DirectionLeft) }
        compose.runOnIdle { selectedId.value = other.id }
        effort.assertIsFocused().assertStateDescription("High")
        effort.performKeyInput { keyUp(Key.DirectionLeft) }

        compose.runOnIdle {
            val levels = listOf(ModelEffort.LOW, ModelEffort.MEDIUM, ModelEffort.HIGH)
            choices.value = listOf(model.copy(efforts = levels), other)
            selectedId.value = model.id
        }
        effort.assertIsFocused()
        effort.performKeyInput { keyDown(Key.DirectionRight) }
        gpt.requestFocus().performKeyInput { keyUp(Key.DirectionRight) }
        compose.runOnIdle { assertEquals(listOf(model.id to ModelEffort.HIGH), changes) }

        effort.requestFocus()
        compose.runOnIdle {
            choices.value = listOf(model.copy(efforts = listOf(ModelEffort.MEDIUM)))
        }
        effort.assertDoesNotExist()
        compose.onNodeWithText("Medium").assertIsDisplayed()
        gpt.assertIsFocused()

        compose.runOnIdle { choices.value = listOf(model) }
        effort.requestFocus().assertIsFocused()
        compose.runOnIdle { choices.value = listOf(model.copy(canSelect = false)) }

        effort.assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsFocused()
    }

    @Test
    fun reasoningEffortPreviewsTheDragAndCommitsEachCompletedChangeOnce() {
        val model =
            DefaultModelChoice(
                "gpt",
                "GPT 6.2 Sol",
                canSelect = true,
                efforts = listOf(ModelEffort.LOW, ModelEffort.MEDIUM, ModelEffort.HIGH),
                defaultEffort = ModelEffort.LOW,
                fastMultiplier = null,
            )
        val other =
            model.copy(
                id = "claude",
                label = "Claude",
                efforts = listOf(ModelEffort.LOW, ModelEffort.HIGH, ModelEffort.XHIGH),
                defaultEffort = ModelEffort.HIGH,
            )
        val selectedModel = mutableStateOf(model.id)
        val selected = mutableStateOf(ModelEffort.LOW)
        val changes = mutableListOf<ModelEffort>()
        setPickerContent(
            choices = { listOf(model, other) },
            selectedId = { selectedModel.value },
            effort = { selected.value },
            selectEffort = {
                changes.add(it)
                selected.value = it
            },
        )
        val effort = effortNode()
        effort.performTouchInput {
            down(Offset(width * 0.08f, center.y))
            moveTo(Offset(width * 0.92f, center.y))
        }
        effort.assertStateDescription("High")
        compose.runOnIdle { assertEquals(emptyList<ModelEffort>(), changes) }
        effort.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(ModelEffort.HIGH), changes) }
        effort.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(listOf(ModelEffort.HIGH, ModelEffort.MEDIUM), changes) }

        effort.performTouchInput {
            down(center)
            moveTo(Offset(width * 0.92f, center.y))
        }
        effort.assertStateDescription("High")
        effort.performTouchInput { cancel() }
        compose.runOnIdle { assertEquals(listOf(ModelEffort.HIGH, ModelEffort.MEDIUM), changes) }
        effort.assertStateDescription("Medium")

        effort.performTouchInput {
            down(center)
            moveTo(Offset(width * 0.08f, center.y))
        }
        effort.assertStateDescription("Low")
        compose.runOnIdle { selectedModel.value = other.id }
        effort.assertStateDescription("High")
        effort.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(ModelEffort.HIGH, ModelEffort.MEDIUM), changes) }
    }

    @Test
    fun anUnavailableSavedModelCanBeResetToAutoWithoutClosingThePicker() =
        compose.withKeyboardInput {
            val accounts = FocusRequester()
            withSettingFixture(
                configureFixture = { onlyAuto = true },
                seedRecord =
                    DefaultModelRecord(
                        confirmed =
                            DefaultModelPreference(
                                "gpt-test",
                                ModelServiceTier.PRIORITY,
                                emptyMap(),
                            ),
                        confirmedLabel = "GPT 5.6 Sol",
                    ),
                content = { model, snackbar ->
                    Column {
                        DefaultModelSetting(model, snackbar, {}, accounts)
                        SettingsRow(
                            "Model accounts",
                            leading = {},
                            modifier = Modifier.focusRequester(accounts),
                            onClick = {},
                        )
                    }
                },
            ) {
                awaitLoaded()
                val entry = compose.onNodeWithText("Default model")
                compose.onNodeWithText("GPT 5.6 Sol").assertIsDisplayed()
                entry.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }

                val auto = selectable("Okou")
                auto.assertIsNotSelected().assertIsFocused().performClick().assertIsSelected()
                awaitSave(1, "Auto preference is confirmed")
                assertEquals(JsonNull, fixture.writes.single()["selectedModel"])
                assertEquals(JsonNull, fixture.writes.single()["serviceTier"])
                auto.assertIsDisplayed().assertIsSelected()
                compose.onNodeWithContentDescription("Back").performClick()

                entry.assertDoesNotExist()
                compose.onNodeWithText("Model accounts").assertIsFocused()
            }
        }

    @Test
    fun pickerKeepsCachedChoicesEditableDuringCatalogRefresh() = withTouchModeDisabled {
        val initialCatalog = CompletableDeferred<Unit>()
        val pendingSave = CompletableDeferred<Unit>()
        var catalogFails = false
        withSettingFixture(
            wrapService = { api ->
                object : WorkspaceSession by api.service {
                    override suspend fun userModels() =
                        initialCatalog.await().let {
                            if (catalogFails) throw ApiFailure.Http(400, null, null, null)
                            api.service.userModels()
                        }

                    override suspend fun updateDefaultModelPreference(
                        update: DefaultModelPreferenceUpdate,
                    ) = pendingSave.await().let { api.service.updateDefaultModelPreference(update) }
                }
            },
            onFailure = {
                if (!catalogFails || it !is ApiFailure.Http || it.status != 400) throw it
            },
            content = { model, snackbar ->
                Column {
                    PaneFeedback(
                        listOf(
                            settingsRefreshError(
                                snackbar,
                                model.state
                                    .collectAsStateWithLifecycle()
                                    .value
                                    .settingsCatalogRefreshFailure,
                                SettingsR.string.settings_model_catalog_refresh_failed,
                                model::dismissCatalogFailure,
                            ),
                        ),
                    )
                    DefaultModelSetting(model, snackbar, onFeedbackInOverlay = {})
                }
            },
        ) {
            val row = compose.onNodeWithText("Default model")
            row.assertIsDisplayed().assertHasNoClickAction()
            awaitState { record != null }
            row.assertTextEquals("Default model")
            initialCatalog.complete(Unit)
            awaitState { options != null }
            row.assertTextEquals("Default model", "GPT 5.6 Sol")
            row.performClick()

            val gpt = selectable("GPT 5.6 Sol")
            val claude = selectable("Claude Sonnet 5")
            gpt.requestFocus().assertIsFocused()
            assertTrue(gpt.getUnclippedBoundsInRoot().top < claude.getUnclippedBoundsInRoot().top)

            reforeground { gptSortOrder = 3 }
            awaitState { options?.choices?.lastOrNull()?.id == "gpt-test" }
            assertTrue(claude.getUnclippedBoundsInRoot().top < gpt.getUnclippedBoundsInRoot().top)
            gpt.assertIsFocused()

            val auto = selectable("Okou")
            val listTop = auto.getUnclippedBoundsInRoot().top
            reforeground { catalogFails = true }
            awaitState("Cached catalog failure reaches the model") {
                settingsCatalogRefreshFailure != null
            }
            val refreshError = "Couldn’t refresh available models. Showing the last loaded list."
            compose.onNodeWithText(refreshError).assertIsDisplayed()
            assertEquals(listTop, auto.getUnclippedBoundsInRoot().top)
            gpt.assertIsFocused()
            compose.runOnIdle { model.foreground(false) }
            compose.onNodeWithText(refreshError).assertDoesNotExist()
            assertEquals(listTop, auto.getUnclippedBoundsInRoot().top)
            claude.assertIsEnabled().performClick().assertIsSelected()
            assertTrue(fixture.writes.isEmpty())
            compose.onNodeWithText("Saving…").assertDoesNotExist()
            val panel = compose.onNodeWithTag("model-picker")
            val pendingBounds = panel.getUnclippedBoundsInRoot()
            compose.runOnIdle { pendingSave.complete(Unit) }
            awaitState { pending == null }
            assertEquals(1, fixture.writes.size)
            claude.assertIsSelected()
            assertEquals(pendingBounds, panel.getUnclippedBoundsInRoot())
        }
    }

    @Test
    fun reconnectRequiredModelStaysSelectableWithReconnectSupportingText() =
        withSettingFixture(
            gptModel = "gemini-4-neon",
            gptLabel = "Gemini 4 Neon",
            configureFixture = {
                selectAutoElsewhere()
                reconnectRequired = true
            },
        ) {
            awaitLoaded()
            compose.onNodeWithText("Default model").performClick()

            val gemini = selectable("Gemini 4 Neon")
            gemini.assertIsEnabled()
            compose
                .onNode(hasText("Gemini 4 Neon") and hasText("Reconnect required"))
                .assertIsDisplayed()
            gemini.performClick().assertIsSelected()
            awaitSave(1, "Reconnect-required model preference confirmed")
            effortNode().assertIsDisplayed()

            reforeground { planRestricted = true }
            awaitState("Plan-restricted state reached picker") { selected?.canSelect == false }
            compose
                .onNode(hasText("Gemini 4 Neon") and hasText("Requires a different plan"))
                .assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "de-rDE-w320dp-h780dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun initialReadKeepsTheDescriptionInPlaceAtLargeFont() =
        withEmailSubscriptionSheet(fontScale = 2f) {
            compose.mainClock.advanceTimeBy(300)
            val loading =
                compose.onNodeWithContentDescription(
                    text(SettingsR.string.settings_email_refreshing),
                )
            val description = compose.onNodeWithText(text(SettingsR.string.settings_email_scope))
            val before = description.assertIsDisplayed().getUnclippedBoundsInRoot()
            val placeholder = loading.assertIsDisplayed().getUnclippedBoundsInRoot()
            compose
                .onNodeWithText(text(SettingsR.string.settings_email_receive))
                .assertDoesNotExist()

            compose.runOnIdle { read.complete(Unit) }

            val row = switch().assertIsDisplayed().assertIsOff().assertIsEnabled()
            assertEquals(placeholder, row.getUnclippedBoundsInRoot())
            assertEquals(before, description.getUnclippedBoundsInRoot())
            loading.assertDoesNotExist()
        }

    @Test
    @Config(qualifiers = "en-rUS-w640dp-h360dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactPanelUsesTheFullHeaderWidthAndAlignsTheDescriptionAndSwitch() =
        withEmailSubscriptionSheet(fontScale = 2f, completeRead = true) {
            val bar = compose.onNodeWithTag("compact-panel-top-app-bar").getUnclippedBoundsInRoot()
            val description =
                compose
                    .onNodeWithText(text(SettingsR.string.settings_email_scope))
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            val toggle = switch().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(bar.left + 16.dp, description.left)
            assertEquals(description.left, toggle.left)
            assertEquals(bar.right - 16.dp, toggle.right)
        }

    @Test
    @Config(qualifiers = "de-rDE-w320dp-h780dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun optimisticToggleStaysEnabledSilentlyAndShowsPanelSnackbarOnFailure() =
        withEmailSubscriptionSheet(fontScale = 2f, completeRead = true) {
            val row = switch().assertIsOff().assertIsEnabled()
            val before = row.getUnclippedBoundsInRoot()
            val failed = compose.onNodeWithText(text(SettingsR.string.settings_email_save_failed))
            failed.assertDoesNotExist()

            row.performClick().assertIsOn().assertIsEnabled()
            failed.assertDoesNotExist()
            assertEquals(before, row.getUnclippedBoundsInRoot())

            compose.runOnIdle { write.complete(Unit) }
            row.assertIsOff().assertIsEnabled()
            failed.assertIsDisplayed()
            assertEquals(before, row.getUnclippedBoundsInRoot())
            assertTrue(notices.isEmpty())

            compose.mainClock.advanceTimeBy(5_400)
            failed.assertDoesNotExist()
            row.assertIsOff().assertIsEnabled()
        }

    @Test
    fun consecutiveTogglesWhileSavingRemainResponsiveAndConfirmLatestChoice() {
        val writes = mutableListOf<Boolean>()
        val firstWrite = CompletableDeferred<Unit>()
        val secondWrite = CompletableDeferred<Unit>()
        withEmailSubscriptionSheet(
            completeRead = true,
            update = { subscribed ->
                writes += subscribed
                if (writes.size == 1) firstWrite.await() else secondWrite.await()
                EmailSubscriptionUpdate(subscribed)
            },
        ) {
            val row = switch().assertIsOff().assertIsEnabled()

            row.performClick().assertIsOn().assertIsEnabled()
            assertEquals(listOf(true), writes)

            row.performClick().assertIsOff().assertIsEnabled()
            assertEquals(listOf(true), writes)

            compose.runOnIdle { firstWrite.complete(Unit) }
            row.assertIsOff().assertIsEnabled()
            assertEquals(listOf(true, false), writes)

            compose.runOnIdle { secondWrite.complete(Unit) }
            row.assertIsOff().assertIsEnabled()
            compose
                .onNodeWithText(text(SettingsR.string.settings_email_save_failed))
                .assertDoesNotExist()
            assertTrue(notices.isEmpty())
        }
    }

    @Test
    fun closingPanelBeforeFailureReportsSettingsNoticeWithoutReplayingOnReopen() =
        withEmailSubscriptionSheet(completeRead = true) {
            val row = switch().assertIsOff().assertIsEnabled()
            val failed = compose.onNodeWithText(text(SettingsR.string.settings_email_save_failed))

            row.performClick().assertIsOn().assertIsEnabled()
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            row.assertDoesNotExist()

            compose.runOnIdle { write.complete(Unit) }
            assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)

            compose.onNodeWithText(text(SettingsR.string.settings_email_updates)).performClick()
            switch().assertIsOff().assertIsEnabled()
            failed.assertDoesNotExist()
        }

    private inner class EmailSheetFixture(
        val read: CompletableDeferred<Unit>,
        val write: CompletableDeferred<Unit>,
        val notices: MutableList<SettingsNotice>,
    ) {
        fun text(id: Int) = compose.activity.getString(id)

        fun switch() =
            compose.onNode(
                hasText(text(SettingsR.string.settings_email_receive)) and isToggleable(),
            )
    }

    private fun withEmailSubscriptionSheet(
        fontScale: Float? = null,
        completeRead: Boolean = false,
        update: (suspend EmailSheetFixture.(Boolean) -> EmailSubscriptionUpdate)? = null,
        block: EmailSheetFixture.() -> Unit,
    ) {
        fun run() {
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
                            ): EmailSubscriptionUpdate =
                                if (update != null) sheet.update(subscribed)
                                else {
                                    check(subscribed)
                                    write.await()
                                    throw ApiFailure.Http(400, null, null, null)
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
                    compose.setContent {
                        OkouTheme(dark = false) { EmailSubscriptionSetting(model) {} }
                    }
                    compose
                        .onNodeWithText(sheet.text(SettingsR.string.settings_email_updates))
                        .performClick()
                    sheet.block()
                } finally {
                    owner.cancel()
                }
            }
        }
        if (fontScale != null) {
            withTestFontScale(
                fontScale,
                recreate = { compose.activityRule.scenario.recreate() },
                block = ::run,
            )
        } else {
            run()
        }
    }

    private inner class SettingFixture(
        val fixture: DefaultModelApiFixture,
        val model: DefaultModelSettings,
    ) {
        fun awaitState(
            description: String = "Model state ready",
            predicate: DefaultModelState.() -> Boolean,
        ) {
            compose.waitUntil(description, 10_000) {
                compose.runOnIdle { model.state.value.predicate() }
            }
        }

        fun awaitLoaded() =
            awaitState("Saved model and catalog are loaded") { options != null && record != null }

        fun awaitSave(count: Int, description: String = "Model preference is confirmed") =
            awaitState(description) { fixture.writes.size == count && pending == null }

        fun reforeground(update: DefaultModelApiFixture.() -> Unit = {}) {
            compose.runOnIdle {
                model.foreground(false)
                fixture.update()
                model.foreground(true)
            }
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
    ) {
        ChatListApiFixture().use { api ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val fixture =
                    DefaultModelApiFixture(api, gptModel = gptModel, gptLabel = gptLabel)
                        .apply(configureFixture)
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
                if (startOverview) {
                    compose.runOnUiThread {
                        model.foreground(true)
                        model.showSettings(SettingsDestination.Overview)
                    }
                }
                val snackbar = SnackbarHostState()
                compose.setContent { OkouTheme(dark = false) { content(model, snackbar) } }
                SettingFixture(fixture, model).block()
            } finally {
                scope.cancel()
            }
        }
    }

    private fun setPickerContent(
        choices: () -> List<DefaultModelChoice>,
        selectedId: () -> String,
        effort: () -> ModelEffort?,
        selectEffort: (ModelEffort) -> Unit,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                ModelPickerSheet(
                    title = "Default model",
                    choices = choices(),
                    selectedId = selectedId(),
                    effort = effort(),
                    fast = false,
                    select = {},
                    selectEffort = selectEffort,
                    selectFast = {},
                    dismiss = {},
                )
            }
        }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun selectable(label: String) = compose.onNode(hasText(label) and isSelectable())

    private fun effortNode() = compose.onNodeWithContentDescription("Reasoning effort")

    private fun SemanticsNodeInteraction.requestFocus() = apply {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
    }

    private fun SemanticsNodeInteraction.assertStateDescription(expected: String) = apply {
        assertEquals(expected, fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }
}
