package ai.okou.android.remotedevices

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Serializes user selection, host changes and the first rendered picture of each decoder. */
internal class DesktopTargets(private val preferences: DesktopPreferences) {
    private val current = MutableStateFlow<DisplayCatalog?>(null)
    private val ready = MutableStateFlow<DesktopInput?>(null)
    private var sender: DesktopInput? = null
    private var selection = 0
    val catalog = current.asStateFlow()
    val input = ready.asStateFlow()

    // A control change can arrive between retiring one picture and presenting the next.
    @Synchronized
    fun setControl(enabled: Boolean) {
        preferences.control = enabled
        ready.value?.setControl(enabled)
    }

    @Synchronized
    fun select(id: Int) {
        val displays = current.value ?: return
        if (displays.active == id && displays.selection == selection) return
        if (displays.displays.none { it.id == id }) return
        pause()
        selection++
        sender?.selectDisplay(id)
    }

    @Synchronized
    fun configure(next: DisplayCatalog, output: DesktopInput): Boolean {
        val previous = current.value
        if (previous?.epoch != next.epoch) pause()
        else
            require(
                previous.active == next.active &&
                    previous.width == next.width &&
                    previous.height == next.height,
            )
        sender = output
        current.value = next
        return next.active != 0 && next.selection == selection
    }

    @Synchronized
    fun present(output: DesktopInput, spec: DisplaySpec, source: DisplayCatalog?) {
        if (
            source != null &&
                (source.epoch != current.value?.epoch || source.selection != selection)
        )
            return
        ready.value = output.forDisplay(spec, preferences.control)
    }

    private fun pause() {
        ready.value?.let {
            it.retire()
            ready.value = null
        }
    }

    @Synchronized
    fun close() {
        pause()
        current.value = null
        sender = null
    }
}
