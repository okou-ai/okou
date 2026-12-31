package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.annotation.*

internal class ArtifactCatalogPreviewReturnRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCatalogRestoresFocusWithoutReplacingTheVisibleList() = verifyReturnAfterImageRemoval()

    @Test
    @KeyboardInput
    fun artifactsCategoryReceivesFocusWhenThePreviewWasTheLastResult() =
        verifyReturnAfterImageRemoval(removeAll = true)

    @Test
    @KeyboardInput
    fun recreatedCatalogReturnsToTheNearestResultWhenTheOpenedImageIsRemoved() =
        verifyReturnAfterImageRemoval(recreateActivity = true)

    private fun verifyReturnAfterImageRemoval(
        recreateActivity: Boolean = false,
        removeAll: Boolean = false,
    ) {
        val fixture = installAndOpen(HUB)
        val query = search("launch")
        val opened = awaitAnyMatch(hasText(fixture.image.title))
        opened.focus().press(Key.Enter)
        waitTag("artifact_image_toolbar")
        fixture.removedCatalogIds =
            if (removeAll) fixture.allItems.map { it.id }.toSet() else setOf(fixture.image.id)
        realtime.invalidate()
        if (recreateActivity) {
            recreate()
            waitTag("artifact_image_toolbar")
        } else resumeArtifactRoute()
        awaitRemovedFromCatalog(fixture.image.id, ArtifactQuery(keyword = "launch"))
        backToArtifacts()
        query.assertTextContains("launch").assertIsNotFocused()
        opened.assertDoesNotExist()
        val target =
            (if (removeAll) hasTestTag("search_type_Artifacts")
            else hasText(fixture.slides.title)) and isFocused()
        awaitMatch(target).assertIsDisplayed().apply {
            if (!removeAll) assertHeightIsAtLeast(72.dp)
        }
    }
}
