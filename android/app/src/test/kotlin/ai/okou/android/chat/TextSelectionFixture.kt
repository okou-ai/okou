package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ConversationTextContextMenuKeys as MenuKeys
import android.content.*
import android.content.pm.*
import androidx.compose.foundation.text.contextmenu.data.*
import androidx.compose.foundation.text.contextmenu.provider.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi", shadows = [NoOpMagnifierShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal abstract class TextSelectionFixture : ActivityFileFixture() {
    protected class CapturingToolbarProvider : TextContextMenuProvider {
        var dataProvider: TextContextMenuDataProvider? = null
            private set

        private var activeSession: CompletableDeferred<Unit>? = null

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            val deferred = CompletableDeferred<Unit>()
            this.dataProvider = dataProvider
            this.activeSession = deferred
            try {
                deferred.await()
            } finally {
                if (this.dataProvider === dataProvider) this.dataProvider = null
                if (this.activeSession === deferred) this.activeSession = null
            }
        }

        fun dismiss() {
            activeSession?.complete(Unit)
        }
    }

    protected class FakeSession : TextContextMenuSession {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    protected fun renderWithSelectionToolbar(
        inputMode: InputModeManager? = null,
        content: @Composable () -> Unit,
    ): CapturingToolbarProvider {
        val provider = CapturingToolbarProvider()
        compose.setOkouContent {
            val providers = buildList {
                add(LocalTextContextMenuToolbarProvider provides provider)
                if (inputMode != null) add(LocalInputModeManager provides inputMode)
            }
            CompositionLocalProvider(*providers.toTypedArray(), content = content)
        }
        compose.waitForIdle()
        return provider
    }

    protected fun List<TextContextMenuItem>.hasKey(key: Any) = any { it.key == key }

    protected fun List<TextContextMenuItem>.item(key: Any) = single { it.key == key }

    protected fun assertNativeOnlyMenu(
        items: List<TextContextMenuItem>,
        processTextLabel: String? = null,
    ) {
        assertTrue(items.hasKey(TextContextMenuKeys.CopyKey))
        assertTrue(items.hasKey(TextContextMenuKeys.SelectAllKey))
        if (processTextLabel != null) {
            assertTrue(items.any { it.key is ProcessTextKey && it.label == processTextLabel })
        }
        assertFalse(items.hasKey(MenuKeys.Quote))
        assertFalse(items.hasKey(MenuKeys.Fork))
        assertFalse(items.hasKey(MenuKeys.SelectAll))
        assertFalse(items.any { it.key is MenuKeys.ProcessText })
    }

    protected fun assertMenuOrder(
        items: List<TextContextMenuItem>,
        vararg keys: Any,
        trailing: ((TextContextMenuItem) -> Boolean)? = null,
    ): List<TextContextMenuItem> {
        val indices =
            keys.map { key -> items.indexOfFirst { it.key == key } } +
                listOfNotNull(trailing?.let { items.indexOfFirst(it) })
        assertTrue(indices.first() >= 0)
        indices.zipWithNext().forEach { (prev, next) -> assertTrue(next > prev) }
        return indices.map(items::get)
    }

    protected fun readMenuItems(provider: CapturingToolbarProvider): List<TextContextMenuItem> =
        onIdle {
            checkNotNull(provider.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
        }

    protected fun registerProcessTextActivity(
        packageName: String = "com.example.translate",
        className: String = "$packageName.TranslateActivity",
        label: String = "Translate",
        exported: Boolean = true,
        permission: String? = null,
    ) {
        val component = ComponentName(packageName, className)
        val activityInfo =
            ActivityInfo().apply {
                this.packageName = packageName
                this.name = className
                this.exported = exported
                this.permission = permission
                nonLocalizedLabel = label
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        flags = ApplicationInfo.FLAG_INSTALLED
                    }
            }
        val filter =
            IntentFilter(Intent.ACTION_PROCESS_TEXT).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataType("text/plain")
            }
        val packageManager = shadowOf(compose.activity.packageManager)
        packageManager.addOrUpdateActivity(activityInfo)
        packageManager.addIntentFilterForActivity(component, filter)
    }

    protected fun selectAll(
        provider: CapturingToolbarProvider,
        items: List<TextContextMenuItem>,
        selectAllKey: Any = MenuKeys.SelectAll,
    ): Pair<FakeSession, List<TextContextMenuItem>> {
        val session = FakeSession()
        updateAndSettle { items.single { it.key == selectAllKey }.onClick.invoke(session) }
        assertNotNull(provider.dataProvider)
        return session to readMenuItems(provider)
    }

    protected fun assertSelectionContent(selected: String, expectedContent: List<String>) {
        val forbiddenLabels =
            listOf(
                "Kotlin",
                "Diagram",
                "Table",
                "Diagram source",
                "Couldn’t render this diagram",
                "Showing 12 / 16 lines",
                "View full code",
            )

        for (token in expectedContent) {
            assertTrue("Expected '$token' in: $selected", selected.contains(token))
        }
        for (label in forbiddenLabels) {
            assertFalse("Control label '$label' leaked into: $selected", selected.contains(label))
        }
    }

    protected fun longClickMenu(
        provider: CapturingToolbarProvider,
        label: String,
        scroll: Boolean = false,
    ): List<TextContextMenuItem> {
        partialText(label)
            .let { if (scroll) it.performScrollTo() else it }
            .performTouchInput { longClick() }
        waitMainIdle(5_000) { provider.dataProvider != null }
        return readMenuItems(provider)
    }

    protected fun invokeMenuItem(provider: CapturingToolbarProvider, item: TextContextMenuItem) {
        val session = FakeSession()
        onIdle { item.onClick.invoke(session) }
        waitMainIdle(5_000) { provider.dataProvider == null }
        assertTrue(session.closed)
    }

    protected fun resetClipboard(): Unit = onIdle {
        compose.activity
            .clipboardManager()
            .setPrimaryClip(ClipData.newPlainText("test", "__clipboard_sentinel__"))
    }

    private fun clipboardText(): String? = onIdle {
        compose.activity.clipboardManager().primaryClip?.getItemAt(0)?.text?.toString()
    }

    protected fun awaitClipboardUpdate(): String {
        var copied: String? = null
        waitMainIdle(5_000) {
            copied = clipboardText()?.takeUnless { it == "__clipboard_sentinel__" }
            copied != null
        }
        return checkNotNull(copied)
    }

    protected fun copySelectedCode(provider: CapturingToolbarProvider, substring: String): String {
        resetClipboard()
        node(hasTestTag("conversation_code_source") and hasText(substring, substring = true))
            .performScrollTo()
            .performTouchInput { longClick(Offset(16.dp.toPx(), 10.dp.toPx())) }
        waitMainIdle(5_000) { provider.dataProvider != null }
        val session = FakeSession()
        onIdle {
            readMenuItems(provider)
                .single { it.key == TextContextMenuKeys.CopyKey }
                .onClick
                .invoke(session)
        }
        assertTrue(session.closed)
        val copied = awaitClipboardUpdate()
        provider.dismiss()
        waitMainIdle(5_000) { provider.dataProvider == null }
        return copied
    }
}
