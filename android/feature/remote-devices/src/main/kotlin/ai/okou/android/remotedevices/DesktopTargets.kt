package ai.okou.android.remotedevices

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// The wire uses these ordinals for command 8 and status packets.
internal enum class PrivacyStyle {
    Off,
    Work,
    Cloud,
    Peek,
    Black,
}

internal enum class PrivacyEvent {
    Applied,
    Unavailable,
    Locked,
    LockFailed,
}

internal data class DesktopPrivacy(
    val last: PrivacyStyle,
    val current: PrivacyStyle = PrivacyStyle.Off,
    val pending: PrivacyStyle? = null,
    val event: PrivacyEvent? = null,
) {
    val covered: Boolean
        get() = current != PrivacyStyle.Off
}

internal data class DesktopTarget(
    val catalog: DisplayCatalog? = null,
    val pending: Int? = null,
    val input: DesktopInput? = null,
    val privacy: DesktopPrivacy? = null,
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
        if (enabled && current.value.input == null) return
        preferences.control = enabled
        current.value.input?.setControl(enabled)
    }

    @Synchronized
    fun enablePrivacy(inherited: PrivacyStyle? = null) {
        val saved = preferences.privacy.style.takeUnless { it == PrivacyStyle.Off }
        // A confirmed handoff inherits even Off. Only a fresh session restores a saved choice.
        val last = inherited?.takeUnless { it == PrivacyStyle.Off } ?: saved ?: PrivacyStyle.Work
        val privacy = DesktopPrivacy(last = last, current = inherited ?: PrivacyStyle.Off)
        current.value = current.value.copy(privacy = privacy)
        if (inherited == null && saved != null) setPrivacy(saved)
    }

    @Synchronized
    fun setPrivacy(style: PrivacyStyle) {
        val target = current.value
        val privacy = target.privacy ?: return
        if (target.pending != null || privacy.pending != null || style == privacy.current) return
        current.value = target.copy(privacy = privacy.copy(pending = style, event = null))
        checkNotNull(sender).setPrivacy(style)
    }

    @Synchronized
    fun receivePrivacy(style: PrivacyStyle, event: PrivacyEvent) {
        val target = current.value
        val privacy = requireNotNull(target.privacy)
        val next = privacy.copy(current = style, event = event)
        val confirmed =
            when (event) {
                PrivacyEvent.Applied -> {
                    require(style == privacy.pending)
                    preferences.privacy.style = style
                    next.copy(pending = null, last = if (next.covered) style else privacy.last)
                }
                PrivacyEvent.Unavailable -> next.copy(pending = null)
                PrivacyEvent.Locked -> {
                    require(!next.covered)
                    setControl(false)
                    next
                }
                PrivacyEvent.LockFailed -> {
                    require(next.covered)
                    next
                }
            }
        current.value = target.copy(privacy = confirmed)
    }

    @Synchronized
    fun select(id: Int) {
        val target = current.value
        val catalog = target.catalog ?: return
        if (target.privacy?.pending != null) return
        if (target.selected == id || catalog.displays.none { it.id == id }) return
        beginSelection(target, id)
        sender?.selectDisplay(id)
    }

    @Synchronized
    fun changeQuality(limit: CaptureLimit) {
        val target = current.value
        val privacy = target.privacy ?: return
        val catalog = target.catalog ?: return
        if (privacy.pending != null || target.input == null || limit == preferences.resolution)
            return
        preferences.control = false
        preferences.resolution = limit
        beginSelection(target, catalog.active)
        checkNotNull(sender).changeQuality(limit)
    }

    private fun beginSelection(target: DesktopTarget, id: Int) {
        target.input?.retire()
        current.value = target.copy(pending = id, input = null)
        selection++
    }

    @Synchronized
    fun configure(next: DisplayCatalog, output: DesktopInput) {
        require(next.selection <= selection)
        if (next.selection < selection) return
        // A catalog in flight before a downgrade can still have the old, larger dimensions.
        val limit = preferences.resolution
        require(next.width <= limit.width && next.height <= limit.height)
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
            current.value = target.copy(catalog = next, pending = null, input = null)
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
