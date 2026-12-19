package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.net.toUri
import androidx.pdf.PdfRect
import androidx.pdf.selection.ContextMenuComponent
import androidx.pdf.selection.PdfSelectionMenuKeys
import androidx.pdf.selection.Selection
import androidx.pdf.selection.SelectionMenuComponent
import androidx.pdf.selection.SelectionMenuSession
import androidx.pdf.selection.model.GoToLinkSelection
import androidx.pdf.selection.model.HyperLinkSelection
import androidx.pdf.selection.model.TextSelection
import androidx.pdf.view.PdfView
import java.io.File
import java.lang.reflect.Field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = ArtifactsTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class ArtifactPdfSelectionQuoteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private class FakeSession : SelectionMenuSession {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    private fun tempPdf(name: String): File =
        temporary.newFile(name).apply { writeText("%PDF-1.7") }

    private fun openReadyPdf(
        name: String,
        selectionQuote: () -> PdfSelectionQuoteAction?,
        onLockPaging: (Boolean) -> Unit = {},
    ): Pair<PdfView, FakePdfDocumentHandle> {
        val file = tempPdf(name)
        val handle = FakePdfDocumentHandle(Uri.fromFile(file), pageCount = 2)
        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalPdfDocumentOpener provides PdfDocumentOpener { _, _, _ -> handle.document },
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                        description = name,
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                        onLockPagingChanged = onLockPaging,
                        selectionQuote = selectionQuote(),
                    )
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        return requirePdfView() to handle
    }

    private fun requirePdfView(): PdfView =
        checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) }) {
            "Expected PdfView in hierarchy"
        }

    private fun dispatchSelection(pdfView: PdfView, selection: Selection?) {
        compose.runOnIdle {
            @Suppress("UNCHECKED_CAST")
            val listeners =
                checkNotNull(
                    readField(pdfView) { it.name == "onSelectionChangedListeners" }
                        as? List<PdfView.OnSelectionChangedListener>,
                )
            assertTrue("Expected PdfViewerState selection observer", listeners.isNotEmpty())
            listeners.forEach { it.onSelectionChanged(selection) }
        }
        compose.waitForIdle()
    }

    private fun prepareMenu(pdfView: PdfView): List<ContextMenuComponent> = compose.runOnIdle {
        @Suppress("UNCHECKED_CAST")
        val preparers =
            checkNotNull(
                readField(pdfView) { it.name == "selectionMenuItemPreparers" }
                    as? List<PdfView.SelectionMenuItemPreparer>,
            )
        val items =
            mutableListOf<ContextMenuComponent>(
                SelectionMenuComponent(PdfSelectionMenuKeys.CopyKey, "Copy", "Copy") {},
                SelectionMenuComponent(
                    PdfSelectionMenuKeys.SelectAllKey,
                    "Select all",
                    "Select all",
                ) {},
            )
        preparers.forEach { it.onPrepareSelectionMenuItems(items) }
        items
    }

    private fun quoteItem(items: List<ContextMenuComponent>): SelectionMenuComponent? =
        items.filterIsInstance<SelectionMenuComponent>().firstOrNull { it.key == PdfQuoteMenuKey }

    @Test
    fun textSelectionAppendsQuoteItemAndClosesSessionOnClick() {
        val quoted = mutableListOf<String>()
        val lockStates = mutableListOf<Boolean>()
        val action =
            PdfSelectionQuoteAction(
                label = "Quote",
                canQuote = { it.trim().isNotEmpty() },
                onQuote = { text ->
                    quoted += text
                    true
                },
            )
        val (pdfView, _) =
            openReadyPdf("report.pdf", selectionQuote = { action }) { lockStates += it }
        val bounds = listOf(PdfRect(0, 12f, 20f, 180f, 44f))

        dispatchSelection(pdfView, TextSelection("Quarterly margin rose 14%.", bounds))
        assertTrue(lockStates.lastOrNull() == true)

        val menu = prepareMenu(pdfView)
        assertEquals(3, menu.size)
        assertEquals(PdfSelectionMenuKeys.CopyKey, menu[0].key)
        assertEquals(PdfSelectionMenuKeys.SelectAllKey, menu[1].key)
        val item = checkNotNull(quoteItem(menu))
        assertEquals("Quote", item.label)
        assertEquals("Quote", item.contentDescription)

        val session = FakeSession()
        compose.runOnIdle { item.onClick.invoke(session) }
        compose.waitForIdle()
        assertTrue(session.closed)
        assertEquals(listOf("Quarterly margin rose 14%."), quoted)
    }

    @Test
    fun linkSelectionAppendsQuoteItemUsingVisibleLinkText() {
        val quoted = mutableListOf<String>()
        val action =
            PdfSelectionQuoteAction(
                label = "Quote",
                canQuote = { it.trim().isNotEmpty() },
                onQuote = {
                    quoted += it
                    true
                },
            )
        val (pdfView, _) = openReadyPdf("links.pdf", selectionQuote = { action })
        val bounds = listOf(PdfRect(0, 10f, 10f, 120f, 24f))

        dispatchSelection(
            pdfView,
            HyperLinkSelection("https://okou.ai/docs".toUri(), "Architecture Guide", bounds),
        )
        val hyperItem = checkNotNull(quoteItem(prepareMenu(pdfView)))
        val firstSession = FakeSession()
        compose.runOnIdle { hyperItem.onClick.invoke(firstSession) }
        assertTrue(firstSession.closed)

        dispatchSelection(
            pdfView,
            GoToLinkSelection(
                GoToLinkSelection.Destination(1, 0f, 0f, 1f),
                "Appendix B",
                bounds,
            ),
        )
        val goToItem = checkNotNull(quoteItem(prepareMenu(pdfView)))
        val secondSession = FakeSession()
        compose.runOnIdle { goToItem.onClick.invoke(secondSession) }
        assertTrue(secondSession.closed)

        assertEquals(listOf("Architecture Guide", "Appendix B"), quoted)
    }

    @Test
    fun whitespaceAndNonTextSelectionsOmitQuoteItem() {
        val action =
            PdfSelectionQuoteAction(
                label = "Quote",
                canQuote = { text ->
                    text.any { !it.isWhitespace() && it != '\u00A0' && it != '\uFEFF' }
                },
                onQuote = { true },
            )
        val (pdfView, _) = openReadyPdf("blank.pdf", selectionQuote = { action })
        val bounds = listOf(PdfRect(0, 10f, 10f, 60f, 24f))

        dispatchSelection(pdfView, TextSelection("  \n\t\u00A0\uFEFF ", bounds))
        assertNull(quoteItem(prepareMenu(pdfView)))

        dispatchSelection(
            pdfView,
            object : Selection {
                override val bounds: List<PdfRect> = bounds
            },
        )
        assertNull(quoteItem(prepareMenu(pdfView)))

        dispatchSelection(pdfView, null)
        assertNull(quoteItem(prepareMenu(pdfView)))
    }

    @Test
    fun dynamicSelectionQuoteUpdatesWithoutRecreatingPdfView() {
        val quoted = mutableListOf<String>()
        val actionState = mutableStateOf<PdfSelectionQuoteAction?>(null)
        val (initialPdfView, handle) =
            openReadyPdf("dynamic.pdf", selectionQuote = { actionState.value })
        val bounds = listOf(PdfRect(0, 10f, 10f, 120f, 24f))

        dispatchSelection(initialPdfView, TextSelection("Live selection", bounds))
        assertNull(quoteItem(prepareMenu(initialPdfView)))

        // Transition null -> non-null without recreating PdfView (guards androidx.pdf factory
        // freeze)
        compose.runOnIdle {
            actionState.value =
                PdfSelectionQuoteAction(
                    label = "Quote",
                    canQuote = { it.trim().isNotEmpty() },
                    onQuote = {
                        quoted += it
                        true
                    },
                )
        }
        compose.waitForIdle()
        assertSame(initialPdfView, requirePdfView())
        assertFalse(handle.closed.get())

        val enabledItem = checkNotNull(quoteItem(prepareMenu(initialPdfView)))
        val session = FakeSession()
        compose.runOnIdle { enabledItem.onClick.invoke(session) }
        assertTrue(session.closed)
        assertEquals(listOf("Live selection"), quoted)

        // Transition non-null -> null without recreating PdfView
        compose.runOnIdle { actionState.value = null }
        compose.waitForIdle()
        assertSame(initialPdfView, requirePdfView())
        assertNull(quoteItem(prepareMenu(initialPdfView)))
    }

    @Test
    fun staleClickRevalidatesLiveActionAndSelectionBeforeQuoting() {
        val quoted = mutableListOf<String>()
        val actionState =
            mutableStateOf<PdfSelectionQuoteAction?>(
                PdfSelectionQuoteAction(
                    label = "Quote",
                    canQuote = { it.trim().isNotEmpty() },
                    onQuote = {
                        quoted += it
                        true
                    },
                ),
            )
        val (pdfView, _) = openReadyPdf("stale.pdf", selectionQuote = { actionState.value })
        val bounds = listOf(PdfRect(0, 10f, 10f, 120f, 24f))

        dispatchSelection(pdfView, TextSelection("Captured text", bounds))
        val item = checkNotNull(quoteItem(prepareMenu(pdfView)))

        // Revoke eligibility before clicking the already-created menu item
        compose.runOnIdle { actionState.value = null }
        compose.waitForIdle()
        val session = FakeSession()
        compose.runOnIdle { item.onClick.invoke(session) }
        assertTrue(session.closed)
        assertTrue(quoted.isEmpty())
    }

    @Test
    fun rejectedQuoteStillClosesMenuSessionCleanly() {
        val attempts = mutableListOf<String>()
        val action =
            PdfSelectionQuoteAction(
                label = "Quote",
                canQuote = { it.trim().isNotEmpty() },
                onQuote = {
                    attempts += it
                    false
                },
            )
        val (pdfView, _) = openReadyPdf("reject.pdf", selectionQuote = { action })
        val bounds = listOf(PdfRect(0, 10f, 10f, 120f, 24f))

        dispatchSelection(pdfView, TextSelection("Rejected text", bounds))
        val item = quoteItem(prepareMenu(pdfView))
        assertNotNull(item)
        val session = FakeSession()
        compose.runOnIdle { item?.onClick?.invoke(session) }
        assertTrue(session.closed)
        assertEquals(listOf("Rejected text"), attempts)
    }

    private fun findPdfView(view: View): PdfView? {
        if (view is PdfView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = findPdfView(view.getChildAt(index))
                if (found != null) return found
            }
        }
        return null
    }

    private fun readField(target: Any, match: (Field) -> Boolean): Any? =
        target.javaClass.declaredFields
            .firstOrNull(match)
            ?.apply { isAccessible = true }
            ?.get(target)
}
