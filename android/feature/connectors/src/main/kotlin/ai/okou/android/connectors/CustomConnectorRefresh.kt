package ai.okou.android.connectors

import kotlin.time.TimeMark

internal enum class CustomConnectorSource {
    Directory,
    Detail,
    Create,
    Update,
}

/** One response, reconciled against the definitions still in use. No independent cache. */
internal class CustomConnectorRefresh(
    private val source: CustomConnectorSource,
    private val received: List<CustomConnectorDefinition>,
    private val confirmedAt: TimeMark,
    state: ConnectorUiState,
    recent: List<CustomConnectorDefinition>,
) {
    private val single = if (source == CustomConnectorSource.Directory) null else received.single()
    private val previousDirectory = state.customConnectors
    private val previousRow = single?.let { row ->
        previousDirectory.data?.firstOrNull { it.target == row.target }
    }
    private val definitions = mutableMapOf<ConnectorTarget.Custom, CustomConnectorDefinition>()

    init {
        // Only a complete directory can revoke access by omission. Never add a missing row
        // back from the editor, a detail snapshot or an older directory.
        for (row in received) if (!row.integrationManaged) definitions[row.target] = row
        if (single == null) previousDirectory.data?.forEach(::retainNewer)
        else previousRow?.let(::retainNewer)
        state.detail.data?.customDefinition?.let(::retainNewer)
        state.customEditor
            ?.takeUnless { it.problem == CustomConnectorSaveProblem.Unavailable }
            ?.session
            ?.baseline
            ?.let(::retainNewer)
        recent.forEach(::retainNewer)
    }

    private fun retainNewer(known: CustomConnectorDefinition) {
        if (known.integrationManaged) return
        val target = known.target
        val incoming = definitions[target] ?: return
        when {
            known.updatedAt > incoming.updatedAt -> definitions[target] = known
            // Both can be written in the same millisecond. Neither is safe to edit.
            known.updatedAt == incoming.updatedAt && known != incoming -> definitions.remove(target)
        }
    }

    val created: CustomConnectorDefinition?
        get() =
            if (source == CustomConnectorSource.Create) definitions[received.single().target]
            else null

    fun covers(target: ConnectorTarget?) =
        target is ConnectorTarget.Custom && (single == null || single.target == target)

    operator fun get(target: ConnectorTarget.Custom) = definitions[target]

    fun directory(): ConnectorRead<List<CustomConnectorDefinition>> {
        if (single == null) {
            val rows = received.mapNotNull {
                if (it.integrationManaged) it else definitions[it.target]
            }
            return ConnectorRead(rows, confirmedAt = confirmedAt)
        }
        val latest = definitions[single.target]
        if (source == CustomConnectorSource.Create && latest != null) {
            val rows =
                previousDirectory.data.orEmpty().filterNot { it.target == single.target } + latest
            return previousDirectory.copy(data = rows, confirmedAt = confirmedAt)
        }
        if (previousRow == null || previousRow == latest) return previousDirectory
        return previousDirectory.copy(
            data =
                previousDirectory.data?.mapNotNull {
                    if (it.target == single.target) latest else it
                },
        )
    }

    fun detail(
        target: ConnectorTarget?,
        previous: ConnectorRead<ConnectorServiceDetail>,
    ): ConnectorRead<ConnectorServiceDetail> {
        if (target !is ConnectorTarget.Custom || !covers(target)) return previous
        if (single == null && previous.failure == ConnectorReadFailure.Unavailable) return previous
        val latest =
            definitions[target]
                ?: return ConnectorRead(
                    failure = ConnectorReadFailure.Unavailable,
                    confirmedAt = confirmedAt,
                )
        // Only a current detail or write response renews a detail snapshot's lifetime.
        if (single == latest)
            return ConnectorRead(latest.toServiceDetail(), confirmedAt = confirmedAt)
        if (previous.data?.customDefinition == latest) return previous
        if (previous.data == null) {
            if (single == null) return previous
            // The directory can have advanced while the first detail request was in flight.
            return ConnectorRead(
                latest.toServiceDetail(),
                confirmedAt = previousDirectory.confirmedAt,
            )
        }
        return previous.copy(data = latest.toServiceDetail())
    }
}
