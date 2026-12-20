@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.ProactiveSetting as Setting
import ai.okou.android.settings.SettingsNotice as Notice
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private class BlockingGate(startedCount: Int = 1) {
    val started = CountDownLatch(startedCount)
    val release = CountDownLatch(1)

    fun block() {
        started.countDown()
        check(release.await(10, TimeUnit.SECONDS))
    }

    suspend fun awaitStarted() =
        withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
}

private fun withProactive(
    configure: ProactiveSettingsApiFixture.() -> Unit = {},
    block: suspend TestScope.(ChatListApiFixture, ProactiveSettingsApiFixture) -> Unit,
) = runTest {
    ChatListApiFixture().use { api ->
        block(api, ProactiveSettingsApiFixture(api).apply(configure))
    }
}

private suspend fun withGate(
    startedCount: Int = 1,
    attach: (BlockingGate) -> Unit,
    block: suspend (BlockingGate) -> Unit,
) {
    val gate = BlockingGate(startedCount)
    attach(gate)
    try {
        block(gate)
    } finally {
        gate.release.countDown()
    }
}

private fun TestScope.proactiveModel(
    api: ChatListApiFixture,
    cache: WorkspaceSettingsCache? = null,
    identity: WorkspaceIdentity = api.identity,
    scope: CoroutineScope = backgroundScope,
    authorized: () -> Boolean = { true },
    notice: (Notice) -> Unit = {},
) =
    ProactiveSettingsModel(
        scope,
        api.service.proactivePreferences,
        identity,
        cache,
        authorized,
        {},
        notice,
        clock = TimeSource.Monotonic,
    )

private suspend fun ProactiveSettingOwner.awaitConfirmed(enabled: Boolean) = state.first {
    it.choice == null && it.confirmed?.matches(enabled) == true
}

class ProactiveSettingsModelTest {
    private val ProactiveSettingsModel.morning
        get() = morningBrief

    private val ProactiveSettingOwner.ui
        get() = state.value

    private fun withNoticeModel(
        configure: ProactiveSettingsApiFixture.() -> Unit = {},
        block:
            suspend TestScope.(
                ProactiveSettingsApiFixture,
                ProactiveSettingsModel,
                MutableStateFlow<List<Notice>>,
            ) -> Unit,
    ) =
        withProactive(configure) { api, fixture ->
            val notices = MutableStateFlow<List<Notice>>(emptyList())
            block(fixture, proactiveModel(api) { notices.value += it }, notices)
        }

    private suspend fun withBlockedMorningToggle(
        fixture: ProactiveSettingsApiFixture,
        m: ProactiveSettingsModel,
        checkFalse: Boolean = false,
        block: suspend (BlockingGate) -> Unit,
    ) =
        withGate(attach = { g -> fixture.beforeMorningWrite = g::block }) { gate ->
            m.show()
            val _ =
                m.morning.await {
                    if (checkFalse) it.confirmed?.matches(false) == true else it.confirmed != null
                }
            m.morning.choose(true)
            gate.awaitStarted()
            block(gate)
        }

    private suspend fun ProactiveSettingOwner.await(p: (ProactiveSettingState) -> Boolean) =
        state.first(p)

    private suspend fun ProactiveSettingsModel.showMorning() {
        show()
        val _ = morning.await { it.confirmed != null }
    }

    private fun ProactiveSettingsApiFixture.readCount(name: String) = reads.count { it == name }

    private fun TestScope.nextNotice(notices: MutableStateFlow<List<Notice>>) =
        async(start = CoroutineStart.UNDISPATCHED) { notices.first { it.isNotEmpty() }.single() }

    @Test
    fun morningLoadsIndependentlyAndSuggestionsWritesBothChannelsFromPartial() =
        withProactive({ suggestionsEligible = false }) { api, fixture ->
            val m = proactiveModel(api)
            runCurrent()
            assertTrue(fixture.reads.isEmpty())
            m.show()
            assertEquals(false, m.morning.await { it.confirmed != null }.enabled)
            val unavailable = m.suggestions.await { it.hidden }
            assertNull(unavailable.confirmed)
            assertFalse(unavailable.readFailed)
            assertEquals(1, fixture.readCount("suggestions"))
            assertTrue(fixture.reads.containsAll(listOf("morning-brief", "suggestions")))
            fixture.suggestionsEligible = true
            fixture.cardsEnabled = true
            m.leaveSettings()
            m.show()
            val partial = m.suggestions.await { it.confirmed?.partial == true }
            assertEquals(false, partial.confirmed?.enabled)
            assertEquals(true, partial.confirmed?.cardsEnabled)
            m.suggestions.choose(false)
            m.suggestions.awaitConfirmed(false)
            assertEquals(listOf(Setting.Suggestions to false), fixture.writes)
            assertFalse(fixture.cardsEnabled)
        }

    @Test
    fun pendingMorningReadHasItsOwnClockAndLeavingClearsIt() = withProactive { api, fixture ->
        val m = proactiveModel(api)
        withGate(attach = { g -> fixture.beforeMorningRead = g::block }) {
            assertNull(m.morning.ui.initialReadStartedAt)
            m.show()
            assertNull(m.suggestions.await { it.confirmed != null }.initialReadStartedAt)
            assertNull(m.morning.await { it.initialReadStartedAt != null }.confirmed)
            m.leaveSettings()
            assertNull(m.morning.ui.initialReadStartedAt)
        }
    }

    @Test
    fun rapidChangesKeepTheLatestIntentWhileTheOtherServiceCanSave() =
        withProactive { api, fixture ->
            val m = proactiveModel(api)
            withGate(attach = { g -> fixture.beforeMorningWrite = g::block }) { gate ->
                m.showMorning()
                val _ = m.suggestions.await { it.confirmed != null }
                m.morning.choose(true)
                assertEquals(true, m.morning.ui.enabled)
                gate.awaitStarted()
                m.morning.choose(false)
                assertEquals(false, m.morning.ui.enabled)
                m.suggestions.choose(true)
                m.suggestions.awaitConfirmed(true)
                assertEquals(
                    listOf(Setting.MorningBrief to true, Setting.Suggestions to true),
                    fixture.writes,
                )
                gate.release.countDown()
                m.morning.awaitConfirmed(false)
                assertEquals(
                    listOf(true, false),
                    fixture.writes.filter { it.first == Setting.MorningBrief }.map { it.second },
                )
            }
        }

    @Test
    fun schedulingErrorPreservesTheSavedChoiceAndRejectionRestoresIt() =
        withNoticeModel({ scheduleError = true }) { fixture, m, notices ->
            m.showMorning()
            m.morning.choose(true)
            assertEquals(
                true,
                m.morning
                    .await { it.confirmed?.status == ProactiveStatus.Error && it.choice == null }
                    .enabled,
            )
            fixture.morningWriteStatus = 400
            val feedback = nextNotice(notices)
            m.morning.choose(false)
            assertEquals(false, m.morning.ui.enabled)
            assertEquals(Notice.MorningBriefSaveFailed, feedback.await())
            assertEquals(true, m.morning.ui.enabled)
            assertEquals(listOf(true, false), fixture.writes.map { it.second })
        }

    @Test
    fun revertingAQueuedMorningToggleDoesNotWriteAfterTheTimezoneGuardRejectsIt() =
        withNoticeModel({ morningWriteStatus = 409 }) { fixture, m, notices ->
            withBlockedMorningToggle(fixture, m, checkFalse = true) { gate ->
                m.morning.choose(false)
                assertEquals(false, m.morning.ui.enabled)
                val revertedAt = currentTime
                gate.release.countDown()
                val settled = m.morning.await { it.choice == null }
                assertEquals(revertedAt, currentTime)
                assertEquals(false, settled.enabled)
                assertEquals(listOf(Setting.MorningBrief to true), fixture.writes)
                runCurrent()
                assertTrue(notices.value.isEmpty())
            }
        }

    @Test
    fun ambiguousWriteRollsBackAndNormalRefreshAppliesTheServerValue() =
        withNoticeModel { fixture, m, notices ->
            m.showMorning()
            fixture.morningWriteStatus = 503
            fixture.commitBeforeError = true
            val failure = nextNotice(notices)
            m.morning.choose(true)
            assertEquals(true, m.morning.ui.enabled)
            val rolledBack = m.morning.await { it.choice == null }
            assertTrue(rolledBack.canChoose)
            assertEquals(false, rolledBack.enabled)
            assertEquals(Notice.MorningBriefSaveFailed, failure.await())
            assertEquals(1, fixture.readCount("morning-brief"))
            m.refresh()
            val _ = m.morning.await { it.enabled == true }
            assertEquals(listOf(Setting.MorningBrief to true), fixture.writes)
            assertEquals(2, fixture.readCount("morning-brief"))
        }

    @Test
    fun ambiguousSuggestionsSaveRestoresBothConfirmedChannelsUntilRefresh() =
        withNoticeModel { fixture, m, notices ->
            m.show()
            val _ = m.suggestions.await { it.confirmed?.matches(false) == true }
            fixture.suggestionsWriteStatus = 503
            fixture.commitBeforeError = true
            m.suggestions.choose(true)
            assertEquals(Notice.SuggestionsSaveFailed, notices.first { it.isNotEmpty() }.single())
            assertTrue(m.suggestions.ui.confirmed?.matches(false) == true)
            assertNull(m.suggestions.ui.choice)
            assertEquals(1, fixture.readCount("suggestions"))
            assertEquals(1, fixture.readCount("feed-sources"))
            m.refresh()
            val _ = m.suggestions.await { it.confirmed?.matches(true) == true }
            assertEquals(listOf(Setting.Suggestions to true), fixture.writes)
            assertEquals(2, fixture.readCount("suggestions"))
            assertEquals(2, fixture.readCount("feed-sources"))
        }

    @Test
    fun aNewerToggleFollowsAnAmbiguousWriteWithoutReadingBack() =
        withNoticeModel({ morningWriteStatus = 503 }) { fixture, m, notices ->
            withGate(
                attach = { g ->
                    fixture.beforeMorningWrite = {
                        if (fixture.writes.size == 1) g.block()
                        else fixture.morningWriteStatus = 200
                    }
                },
            ) { gate ->
                m.showMorning()
                m.morning.choose(true)
                gate.awaitStarted()
                m.morning.choose(false)
                assertEquals(false, m.morning.ui.enabled)
                assertEquals(listOf(true), fixture.writes.map { it.second })
                gate.release.countDown()
                assertEquals(false, m.morning.await { it.choice == null }.confirmed?.enabled)
                assertTrue(notices.value.isEmpty())
                assertEquals(listOf(true, false), fixture.writes.map { it.second })
                assertEquals(1, fixture.readCount("morning-brief"))
            }
        }

    @Test
    fun aQueuedRefreshWaitsForTheChoiceAfterCancellingItsOlderRead() =
        withProactive { api, fixture ->
            val scope =
                CoroutineScope(
                    backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler),
                )
            val m = proactiveModel(api, scope = scope)
            m.showMorning()
            val firstRefreshValue = CompletableDeferred<Boolean>()
            withGate(
                attach = { oldRead ->
                    fixture.beforeMorningRead = {
                        if (oldRead.started.count != 0L) oldRead.block()
                        else {
                            val _ = firstRefreshValue.complete(fixture.morningEnabled)
                        }
                    }
                },
            ) { oldRead ->
                withGate(attach = { write -> fixture.beforeMorningWrite = write::block }) { write ->
                    m.refresh()
                    oldRead.awaitStarted()
                    m.refresh()
                    m.morning.choose(true)
                    write.awaitStarted()
                    oldRead.release.countDown()
                    write.release.countDown()
                    m.morning.awaitConfirmed(true)
                    assertTrue(firstRefreshValue.await())
                }
            }
        }

    @Test
    fun aRefreshDuringAnOldReadObservesTheNewTimezone() =
        withProactive({ morningNeedsTimezone = true }) { api, fixture ->
            val m = proactiveModel(api)
            withGate(attach = { g -> fixture.beforeMorningRead = g::block }) { gate ->
                m.show()
                gate.awaitStarted()
                fixture.morningNeedsTimezone = false
                m.refresh()
                gate.release.countDown()
                val _ = m.morning.await { it.confirmed?.needsTimezone == false }
                assertEquals(2, fixture.readCount("morning-brief"))
            }
        }

    @Test
    fun retiredWorkspaceCannotPublishAReadReleasedAfterItsAuthorizationChanges() =
        withProactive { api, fixture ->
            val job = Job(backgroundScope.coroutineContext[Job])
            var authorized = true
            val m =
                proactiveModel(
                    api,
                    scope = CoroutineScope(backgroundScope.coroutineContext + job),
                    authorized = { authorized },
                )
            try {
                withGate(attach = { g -> fixture.beforeMorningRead = g::block }) { gate ->
                    m.show()
                    gate.awaitStarted()
                    val inFlight = job.children.toList()
                    authorized = false
                    gate.release.countDown()
                    inFlight.forEach { it.join() }
                    assertNull(m.morning.ui.confirmed)
                }
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test
    fun hidingSubpageRetainsFailureReportingUntilLeavingSettings() =
        withNoticeModel({ morningWriteStatus = 400 }) { fixture, m, notices ->
            withBlockedMorningToggle(fixture, m) { gate ->
                m.hidePage()
                gate.release.countDown()
                assertEquals(
                    Notice.MorningBriefSaveFailed,
                    notices.first { it.isNotEmpty() }.single(),
                )
                assertEquals(false, m.morning.ui.enabled)
            }
        }

    @Test
    fun leavingSettingsSuppressesLateRollbackNoticeFromExitedVisit() =
        withNoticeModel({ morningWriteStatus = 400 }) { fixture, m, notices ->
            withBlockedMorningToggle(fixture, m) { gate ->
                m.leaveSettings()
                m.show()
                gate.release.countDown()
                val _ = m.morning.await { it.choice == null }
                runCurrent()
                assertTrue(notices.value.isEmpty())
            }
        }

    @Test
    fun write403EvictsMemoryAndDiskCacheForAllFiveSettings() = withProactive { api, fixture ->
        val dir = java.nio.file.Files.createTempDirectory("proactive-write-403").toFile()
        try {
            val cache =
                WorkspaceSettingsCache.create(backgroundScope) {
                    dir.resolve("proactive.preferences_pb")
                }
            val notices = MutableStateFlow<List<Notice>>(emptyList())
            val m = proactiveModel(api, cache = cache) { notices.value += it }
            m.show()
            for (setting in Setting.entries) {
                val _ = m[setting].await { it.confirmed != null }
            }

            fixture.morningWriteStatus = 403
            fixture.suggestionsWriteStatus = 403
            fixture.sourceWriteStatus = 403
            for (setting in Setting.entries) {
                val current = checkNotNull(m[setting].ui.confirmed).enabled
                m[setting].choose(!current)
            }
            for (setting in Setting.entries) {
                val state = m[setting].await { it.confirmed == null && it.choice == null }
                if (setting == Setting.Suggestions) {
                    assertTrue(state.hidden)
                    assertFalse(state.readFailed)
                } else {
                    assertTrue(state.readFailed)
                }
                assertNull(
                    cache.load(
                        api.identity,
                        setting.cacheKey,
                        ProactivePreference.serializer(),
                    ),
                )
            }
            assertEquals(5, notices.value.size)
        } finally {
            dir.deleteRecursively()
        }
    }
}

class ForYouSourceSettingsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun openingSharesTheSourceReadAndAppliesTheServerDefaults() = withProactive { api, fixture ->
        val model = proactiveModel(api)
        assertTrue(fixture.reads.isEmpty())
        model.show()

        for (source in sources) model[source].awaitConfirmed(true)
        model.suggestions.awaitConfirmed(false)
        model.morningBrief.awaitConfirmed(false)
        assertEquals(1, fixture.reads.count { it == "feed-sources" })
    }

    @Test
    fun firstReadExhaustionLeavesTheSourcesUnknownUntilReopen() =
        withProactive({ sourcesReadStatus = 429 }) { api, fixture ->
            val model = proactiveModel(api)
            model.show()

            for (source in sources) {
                val state = model[source].state.first { it.readFailed }
                assertNull(state.enabled)
                assertFalse(state.canChoose)
                assertNull(state.initialReadStartedAt)
            }
            model.morningBrief.awaitConfirmed(false)
            assertEquals(3, fixture.reads.count { it == "feed-sources" })

            fixture.sourcesReadStatus = 200
            model.leaveSettings()
            model.show()
            for (source in sources) model[source].awaitConfirmed(true)
        }

    @Test
    fun coalescesOneSourceAndIgnoresSiblingValuesInTheLatePatchResponse() =
        withProactive { api, fixture ->
            val model = proactiveModel(api)
            val whatsNew = model[Setting.WhatsNew]
            val offers = model[Setting.Offers]
            val systemUpdates = model[Setting.SystemUpdates]
            withGate(
                attach = { gate ->
                    fixture.beforeSourceWriteResponse = {
                        if (it == Setting.WhatsNew) gate.block()
                    }
                },
            ) { gate ->
                model.show()
                whatsNew.awaitConfirmed(true)
                offers.awaitConfirmed(true)
                systemUpdates.awaitConfirmed(true)
                model.suggestions.awaitConfirmed(false)
                model.morningBrief.awaitConfirmed(false)

                whatsNew.choose(false)
                assertEquals(false, whatsNew.state.value.enabled)
                gate.awaitStarted()
                whatsNew.choose(true)
                whatsNew.choose(false)
                whatsNew.choose(true)
                assertEquals(true, whatsNew.state.value.pending)

                offers.choose(false)
                offers.awaitConfirmed(false)
                systemUpdates.choose(false)
                systemUpdates.awaitConfirmed(false)
                model.suggestions.choose(true)
                val suggestions = model.suggestions.awaitConfirmed(true)
                assertEquals(true, suggestions.confirmed?.cardsEnabled)
                model.morningBrief.choose(true)
                model.morningBrief.awaitConfirmed(true)

                gate.release.countDown()
                whatsNew.awaitConfirmed(true)
                assertEquals(false, offers.state.value.enabled)
                assertEquals(false, systemUpdates.state.value.enabled)
                assertEquals(true, model.suggestions.state.value.enabled)
                assertEquals(
                    listOf(
                        Setting.WhatsNew to false,
                        Setting.Offers to false,
                        Setting.SystemUpdates to false,
                        Setting.Suggestions to true,
                        Setting.MorningBrief to true,
                        Setting.WhatsNew to true,
                    ),
                    fixture.writes,
                )
                assertTrue(fixture.cardsEnabled)
                assertFalse(fixture.offers)
                assertFalse(fixture.systemUpdates)
            }
        }

    @Test
    fun rejectionAndRetryExhaustionRestoreOnlyTheAffectedSwitches() =
        withProactive({ sourceWriteStatus = 400 }) { api, fixture ->
            val notices = MutableStateFlow<List<Notice>>(emptyList())
            val model = proactiveModel(api) { notices.value += it }
            model.show()
            for (source in sources) model[source].awaitConfirmed(true)

            model[Setting.Offers].choose(false)
            notices.first { it.isNotEmpty() }
            assertEquals(true, model[Setting.Offers].state.value.enabled)
            assertEquals(true, model[Setting.SystemUpdates].state.value.enabled)

            fixture.sourceWriteStatus = 429
            model[Setting.SystemUpdates].choose(false)
            assertEquals(
                listOf(Notice.OffersSaveFailed, Notice.SystemUpdatesSaveFailed),
                notices.first { it.size == 2 },
            )
            assertEquals(true, model[Setting.SystemUpdates].state.value.enabled)
            assertEquals(true, model[Setting.WhatsNew].state.value.enabled)
            assertEquals(
                listOf(Setting.Offers to false) + List(3) { Setting.SystemUpdates to false },
                fixture.writes,
            )
        }

    @Test
    fun aLostResponseRollsBackAndTheNextReadReconcilesTheCommittedSource() =
        withProactive({ loseSourceWriteResponse = true }) { api, fixture ->
            val notices = MutableStateFlow<List<Notice>>(emptyList())
            val model = proactiveModel(api) { notices.value += it }
            model.show()
            val whatsNew = model[Setting.WhatsNew]
            whatsNew.awaitConfirmed(true)
            whatsNew.choose(false)

            assertEquals(listOf(Notice.WhatsNewSaveFailed), notices.first { it.isNotEmpty() })
            assertEquals(true, whatsNew.state.value.enabled)
            assertEquals(listOf(Setting.WhatsNew to false), fixture.writes)
            assertFalse(fixture.whatsNew)
            model.refresh()
            whatsNew.awaitConfirmed(false)
            assertEquals(listOf(Notice.WhatsNewSaveFailed), notices.value)
        }

    @Test
    fun aHeldPreWriteReadCannotReplaceTheConfirmation() = withProactive { api, fixture ->
        val model = proactiveModel(api)
        val offers = model[Setting.Offers]
        model.show()
        for (source in sources) model[source].awaitConfirmed(true)
        model.suggestions.awaitConfirmed(false)
        withGate(attach = { gate -> fixture.beforeSourcesReadResponse = gate::block }) { gate ->
            fixture.systemUpdates = false
            model.refresh()
            gate.awaitStarted()
            offers.choose(false)
            offers.awaitConfirmed(false)
            gate.release.countDown()
            model[Setting.SystemUpdates].awaitConfirmed(false)
            assertEquals(false, offers.state.value.enabled)
        }
    }

    @Test
    fun confirmedCacheReopensWhileReadingAndIsIsolatedByMemberAndWorkspace() =
        withProactive({ offers = false }) { api, fixture ->
            val file = temporary.newFolder().resolve("settings.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
            val original = proactiveModel(api, cache)
            original.show()
            original[Setting.Offers].awaitConfirmed(false)
            original.leaveSettings()

            fixture.offers = true
            withGate(
                startedCount = 3,
                attach = { gate -> fixture.beforeSourcesReadResponse = gate::block },
            ) { gate ->
                val reopened = proactiveModel(api, cache)
                val otherWorkspace =
                    proactiveModel(api, cache, api.identity.copy(workspaceId = "other"))
                val otherMember = proactiveModel(api, cache, api.identity.copy(userId = "other"))
                reopened.show()
                otherWorkspace.show()
                otherMember.show()
                gate.awaitStarted()
                val offers = reopened[Setting.Offers]
                offers.awaitConfirmed(false)
                assertTrue(offers.state.value.canChoose)
                assertNull(otherWorkspace[Setting.Offers].state.value.enabled)
                assertNull(otherMember[Setting.Offers].state.value.enabled)

                gate.release.countDown()
                offers.awaitConfirmed(true)
                otherWorkspace[Setting.Offers].awaitConfirmed(true)
                otherMember[Setting.Offers].awaitConfirmed(true)
            }
        }

    private val sources = listOf(Setting.WhatsNew, Setting.Offers, Setting.SystemUpdates)
}
