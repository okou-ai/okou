package ai.okou.android.settings

import org.junit.Assert.*
import org.junit.Test

internal class DefaultModelOptionsTest {
    private val model =
        ModelCatalogItem(
            id = "gpt",
            name = "GPT",
            provider = ModelProvider.CODEX,
            shortName = "GPT",
            efforts = listOf(ModelEffort.MEDIUM, ModelEffort.HIGH),
            defaultEffort = ModelEffort.MEDIUM,
            tiers = listOf(ModelTier.PRIORITY),
        )

    private fun options(vararg items: ModelCatalogItem) =
        UserModelCatalog(DefaultModelPreference(null, null, emptyMap()), items.toList())
            .modelOptions()

    @Test
    fun onlyAutoAliasesCollapseToTheBuiltInRow() {
        val catalog = options(model.copy(id = "auto"), model.copy(id = "okou-1.0"))
        assertFalse(catalog.hasSelectableChoices)
        assertNull(modelPickerId(null))
        assertNull(modelPickerId("auto"))
        assertNull(modelPickerId("okou-1.0"))
        val missing = modelPickerId("removed")
        assertEquals("removed", missing)
        assertNull(catalog.choice(missing))
        assertNull(catalog.selectableChoice(missing))
    }

    @Test
    fun restrictedModelsKeepTheirLabelButOnlyReconnectAllowsSelection() {
        val restricted = options(model.copy(availability = ModelAvailability.PLAN_RESTRICTED))
        val row = checkNotNull(restricted.choice(model.id))
        assertEquals("GPT", row.label)
        assertFalse(restricted.hasSelectableChoices)
        assertNull(restricted.selectableChoice(model.id))
        assertFalse(row.canSelectEffort(ModelEffort.HIGH))
        assertFalse(row.resolveFast(true))

        val reconnect = options(model.copy(availability = ModelAvailability.RECONNECT_REQUIRED))
        val choice = checkNotNull(reconnect.selectableChoice(model.id))
        assertTrue(reconnect.hasSelectableChoices)
        assertTrue(choice.reconnectRequired)
        assertTrue(choice.canSelectEffort(ModelEffort.HIGH))
        assertTrue(choice.resolveFast(true))
    }

    @Test
    fun aStaleEffortUsesOnlyASupportedCatalogDefault() {
        val choice = checkNotNull(options(model).selectableChoice(model.id))
        assertEquals(ModelEffort.HIGH, choice.resolveEffort(ModelEffort.HIGH))
        assertEquals(ModelEffort.MEDIUM, choice.resolveEffort(null))
        assertFalse(choice.canSelectEffort(ModelEffort.ULTRA))
        assertEquals(ModelEffort.MEDIUM, choice.resolveEffort(ModelEffort.ULTRA))

        val invalid = options(model.copy(defaultEffort = ModelEffort.ULTRA))
        val noDefault = checkNotNull(invalid.selectableChoice(model.id))
        assertNull(noDefault.resolveEffort(ModelEffort.ULTRA))
        assertNull(noDefault.resolveEffort(null))
    }

    @Test
    fun effortEditsPreserveOnlySupportedTiersAndLeaveStandardOpenToConcurrentChanges() {
        fun verify(tiers: List<ModelTier>, fast: Boolean, ultrafast: Boolean, standard: Boolean) {
            val choice = checkNotNull(options(model.copy(tiers = tiers)).selectableChoice(model.id))
            assertFalse(choice.resolveFast(false))
            assertEquals(fast, choice.resolveFast(true))
            assertEquals(fast, choice.preservesSpeedOnEffortChange(ModelSpeed.Fast))
            assertEquals(ultrafast, choice.preservesSpeedOnEffortChange(ModelSpeed.Ultrafast))
            assertEquals(standard, choice.preservesSpeedOnEffortChange(ModelSpeed.Standard))
        }

        verify(emptyList(), fast = false, ultrafast = false, standard = false)
        verify(listOf(ModelTier.PRIORITY), fast = true, ultrafast = false, standard = true)
        verify(listOf(ModelTier.ULTRAFAST), fast = false, ultrafast = true, standard = true)
        verify(ModelTier.entries, fast = true, ultrafast = true, standard = true)
    }
}
