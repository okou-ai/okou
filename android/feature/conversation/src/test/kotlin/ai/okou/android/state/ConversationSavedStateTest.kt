package ai.okou.android.state

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.verifySavedState
import android.os.Parcel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ConversationSavedStateTest : ActivityComposeFixture() {

    private inner class ParcelHarness<T : Any>(
        private val restoration: StateRestorationTester,
        private val read: () -> T,
    ) {
        fun mutate(block: (T) -> Unit) = compose.runOnIdle { block(read()) }

        fun restore(verify: (T) -> Unit) {
            restoration.emulateSavedInstanceStateRestore()
            compose.runOnIdle { verify(read()) }
        }
    }

    private fun <T : Any> withParcel(
        rememberState: @Composable () -> T,
        transform: (Any?) -> Any? = { it },
        block: ParcelHarness<T>.() -> Unit,
    ) {
        val restoration = StateRestorationTester(compose)
        lateinit var holder: T
        restoration.setContent {
            ThroughParcel(transform) {
                val current = rememberState()
                SideEffect { holder = current }
            }
        }
        ParcelHarness(restoration) { holder }.block()
    }

    private fun findVisit(
        threadId: String = "thread",
        query: String = "query",
        target: ConversationFindTarget? = null,
        restoreFocus: Boolean = false,
        selection: TextRange = TextRange(query.length),
        index: Int = 0,
        offset: Int = 0,
        focused: String? = null,
        openingRow: DirectoryOpeningRow? = null,
        focusOnEntry: Boolean = false,
    ) =
        ConversationFindVisit(
            transcript = null,
            rows = emptyList(),
            artifactCards = false,
            restoreActionsFocus = restoreFocus,
            threadId = threadId,
            initialQuery = query,
            initialSelection = selection,
            initialFirstVisibleItemIndex = index,
            initialFirstVisibleItemScrollOffset = offset,
            initialFocusedResult = focused,
            initialOpeningRow = openingRow,
            initialTarget = target,
            initialFocusOnEntry = focusOnEntry,
        )

    @Test
    fun sharePositionRoundTripsThroughParcelAndHandlesBlankKey() {
        val presented = ConversationSharePosition("row-1", index = 3, offset = 18, true)
        val blankKey = ConversationSharePosition("", index = 1, offset = 4, false)
        withParcel({ rememberConversationSharePosition() }) {
            mutate { state ->
                state.value = presented
                verifySavedState(compose.activity)
            }
            restore { state ->
                assertEquals(presented, state.value)
                state.value = blankKey
            }
            restore { state ->
                assertEquals(ConversationSharePosition(null, 1, 4, false), state.value)
                state.value = null
            }
            restore { state -> assertNull(state.value) }
        }
    }

    @Test
    fun codeVisitRoundTripsThroughParcelAndDropsOversizedIdsOrPaths() {
        val valid =
            ConversationCodeVisit(
                threadId = "thread",
                target = ConversationCodeTarget("message", 4, "block"),
                anchor = ConversationAnchor("event", 9f),
                previewOffsetPx = 72,
                expanded = true,
            )
        val oversizedMessageId =
            valid.copy(target = ConversationCodeTarget("m".repeat(37), 0, "block"))
        val oversizedPath =
            valid.copy(target = ConversationCodeTarget("message", 0, "p".repeat(513)))
        withParcel({ rememberConversationCodeVisit() }) {
            mutate { state ->
                state.value = valid
                verifySavedState(compose.activity)
            }
            restore { state ->
                assertEquals(valid, state.value)
                state.value = oversizedMessageId
            }
            restore { state ->
                assertNull(state.value)
                state.value = oversizedPath
            }
            restore { state -> assertNull(state.value) }
        }
    }

    @Test
    fun linkPositionRoundTripsPendingTargetAndDropsPositionedOrOversizedIds() {
        val pending =
            ConversationLinkPosition(
                destination = ConversationFindTarget("event-1", null, isRun = true),
            )
        val positioned =
            ConversationLinkPosition(
                destination =
                    ConversationFindTarget(
                        "event-2",
                        null,
                        isRun = false,
                        initiallyPositioned = true,
                    ),
            )
        val oversized =
            ConversationLinkPosition(
                destination = ConversationFindTarget("e".repeat(37), null, isRun = false),
            )
        withParcel({ rememberConversationLinkPosition() }) {
            mutate { state ->
                state.value = pending
                verifySavedState(compose.activity)
            }
            restore { state ->
                val restored = checkNotNull(state.value)
                assertEquals("event-1", restored.destination?.id)
                assertEquals(true, restored.destination?.isRun)
                assertFalse(restored.destination?.positioned == true)
                state.value = positioned
            }
            restore { state ->
                assertNull(state.value)
                state.value = oversized
            }
            restore { state -> assertNull(state.value) }
        }
    }

    @Test
    fun findHostRoundTripsFieldsOmitsDefaultPaddingAndDropsOversizedEntries() {
        val captured = mutableListOf<Map<*, *>>()
        withParcel(
            rememberState = { rememberConversationFindHost() },
            transform = { saved ->
                if (saved is Map<*, *> && "threadId" in saved) captured += saved
                saved
            },
        ) {
            mutate { host ->
                host.visit =
                    findVisit(
                            target =
                                ConversationFindTarget(
                                    id = "run",
                                    markdownBlockPath = "block",
                                    isRun = true,
                                    bodyIndex = 6,
                                    markdownImage = "image",
                                    initiallyPositioned = true,
                                ),
                            restoreFocus = true,
                            selection = TextRange(1, 4),
                            index = 2,
                            offset = 29,
                            focused = "focused",
                            openingRow = DirectoryOpeningRow(3, 11),
                            focusOnEntry = true,
                        )
                        .also {
                            it.returnFocus.returningFrom(
                                "return",
                                InputMode.Keyboard,
                                previousIndex = 7,
                                rowOffset = 13,
                            )
                        }
                verifySavedState(compose.activity)
            }
            restore { host ->
                val restored = checkNotNull(host.visit)
                assertEquals("thread", restored.threadId)
                assertEquals("query", restored.input.text.toString())
                assertEquals(TextRange(1, 4), restored.input.selection)
                assertEquals("focused", restored.focusedResult)
                assertEquals(2, restored.position.firstVisibleItemIndex)
                assertEquals(29, restored.position.firstVisibleItemScrollOffset)
                assertEquals(DirectoryOpeningRow(3, 11), restored.openingRow)
                assertTrue(restored.restoreActionsFocus)
                assertTrue(restored.focusOnEntry)
                val target = checkNotNull(restored.target)
                assertEquals("run", target.id)
                assertEquals("block", target.markdownBlockPath)
                assertTrue(target.isRun)
                assertEquals(6, target.bodyIndex)
                assertEquals("image", target.markdownImage)
                assertTrue(target.positioned)

                host.visit = findVisit()
            }
            restore { host ->
                val minimal = captured.last()
                for (omitted in
                    listOf(
                        "focusedResult",
                        "returnKey",
                        "returnByKeyboard",
                        "restoreActionsFocus",
                        "focusOnEntry",
                        "hasTarget",
                        "targetId",
                        "markdownBlockPath",
                        "isRun",
                        "markdownImage",
                        "positioned",
                    )) {
                    assertFalse("Expected $omitted to be omitted", omitted in minimal)
                }
                host.visit = findVisit(query = "q".repeat(MAX_SAVED_SEARCH_QUERY_CHARS + 1))
            }
            restore { host -> assertNull(host.visit) }
        }
    }

    @Composable
    private fun ThroughParcel(transform: (Any?) -> Any?, content: @Composable () -> Unit) {
        val parent = checkNotNull(LocalSaveableStateRegistry.current)
        val registry =
            remember(parent) {
                object : SaveableStateRegistry by parent {
                    override fun registerProvider(key: String, valueProvider: () -> Any?) =
                        parent.registerProvider(key) { parcelRoundTrip(transform(valueProvider())) }
                }
            }
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
    }

    private fun parcelRoundTrip(value: Any?): Any? {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeValue(value)
            parcel.setDataPosition(0)
            parcel.readValue(javaClass.classLoader)
        } finally {
            parcel.recycle()
        }
    }
}
