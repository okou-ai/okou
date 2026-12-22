package ai.okou.android.remotedevices

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class DesktopTarget(
    val catalog: DisplayCatalog? = null,
    val pending: Int? = null,
    val input: DesktopInput? = null,
) {
    val selected: Int?
        get() = pending ?: catalog?.active

    val waitingForHost: Boolean
        get() = pending != null || catalog?.active == 0
}

/** A request retires input immediately. Only a picture from the confirmed target restores it. */
internal class DesktopTargets(private val preferences: DesktopPreferences) {
    private val current = MutableStateFlow(DesktopTarget())
    val state = current.asStateFlow()
    private var sender: DesktopInput? = null
    private var selection = 0

    @Synchronized
    fun setControl(enabled: Boolean) {
        preferences.control = enabled
        current.value.input?.setControl(enabled)
    }

    @Synchronized
    fun select(id: Int) {
        val target = current.value
        val catalog = target.catalog ?: return
        if (target.selected == id || catalog.displays.none { it.id == id }) return
        target.input?.retire()
        current.value = DesktopTarget(catalog, pending = id)
        selection++
        sender?.selectDisplay(id)
    }

    @Synchronized
    fun configure(next: DisplayCatalog, output: DesktopInput) {
        require(next.selection <= selection)
        if (next.selection < selection) return
        val target = current.value
        val previous = target.catalog
        sender = output
        if (previous?.epoch == next.epoch) {
            require(
                previous.active == next.active &&
                    previous.width == next.width &&
                    previous.height == next.height &&
                    previous.selection == next.selection,
            )
            current.value = target.copy(catalog = next)
        } else {
            target.input?.retire()
            current.value = DesktopTarget(next)
        }
    }

    @Synchronized
    fun present(output: DesktopInput, spec: DisplaySpec, source: DisplayCatalog?) {
        val target = current.value
        if (target.waitingForHost || source?.epoch != target.catalog?.epoch) return
        current.value = target.copy(input = output.forDisplay(spec, preferences.control))
    }

    @Synchronized
    fun close() {
        current.value.input?.retire()
        current.value = DesktopTarget()
        sender = null
    }
}
