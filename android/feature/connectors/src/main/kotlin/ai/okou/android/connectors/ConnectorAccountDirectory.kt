package ai.okou.android.connectors

import ai.okou.android.isFreshMemorySnapshot
import kotlin.time.TimeMark

// The two reads describe coverage and permission to act. Neither owns a second list of names.
// A service can be confirmed independently while the rest of the directory is still unknown.
data class ConnectorAccountDirectory(
    val target: ConnectorTarget? = null,
    internal val services: Map<ConnectorTarget, ConnectedService> = emptyMap(),
    internal val overview: ConnectorRead<Unit> = ConnectorRead(),
    internal val selected: ConnectorRead<Access> = ConnectorRead(),
    internal val denied: Set<ConnectorTarget> = emptySet(),
) {
    enum class Access {
        Preview,
        Confirmed,
    }

    internal val complete: Boolean
        get() = overview.data != null && overview.confirmedAt != null

    // A service can supply rows before the overview, even when the overview is unavailable.
    internal val connected: ConnectorRead<Map<ConnectorTarget, ConnectedService>> =
        overview.withData(services.takeIf { it.isNotEmpty() || overview.data != null })

    // A missing row is only evidence of an empty list after a complete read.
    internal fun accounts(target: ConnectorTarget): List<ConnectorSavedAccount>? {
        if (target in denied) return null
        services[target]?.let {
            return it.accounts
        }
        if (this.target == target && selected.data != null) return emptyList()
        if (complete) return emptyList()
        return null
    }

    internal val confirmedAccounts: ConnectorRead<List<ConnectorSavedAccount>> =
        selected.withData(
            if (selected.data == Access.Confirmed) services[target]?.accounts.orEmpty() else null,
        )

    internal val previewTime: TimeMark?
        get() = selected.confirmedAt.takeIf { selected.data != null }

    internal fun select(
        target: ConnectorTarget?,
        confirmedAt: TimeMark?,
    ): ConnectorAccountDirectory =
        copy(
            target = target,
            selected =
                when {
                    target in denied -> ConnectorRead(failure = ConnectorReadFailure.Unavailable)
                    confirmedAt.isFreshMemorySnapshot() ->
                        ConnectorRead(Access.Preview, confirmedAt = confirmedAt)
                    else -> ConnectorRead()
                },
        )

    internal fun without(target: ConnectorTarget): ConnectorAccountDirectory =
        copy(
            services = services - target,
            selected = if (target == this.target) ConnectorRead() else selected,
        )

    internal fun requireConfirmation(): ConnectorAccountDirectory =
        copy(
            selected =
                ConnectorRead(
                    selected.data?.let { Access.Preview },
                    confirmedAt = selected.confirmedAt,
                ),
        )

    internal fun replace(
        target: ConnectorTarget,
        rows: List<ConnectorSavedAccount>,
        entry: ConnectorEntry? = services[target]?.entry,
    ): ConnectorAccountDirectory =
        copy(
            services =
                if (rows.isEmpty()) services - target
                else services + (target to ConnectedService(entry, rows)),
        )

    internal fun updateAccounts(
        target: ConnectorTarget,
        transform: (List<ConnectorSavedAccount>) -> List<ConnectorSavedAccount>,
    ): ConnectorAccountDirectory {
        val existing = services[target] ?: return this
        return replace(target, transform(existing.accounts))
    }

    internal fun confirm(
        target: ConnectorTarget,
        accounts: List<ConnectorSavedAccount>,
        entry: ConnectorEntry?,
        now: TimeMark,
    ): ConnectorAccountDirectory =
        replace(target, accounts, entry)
            .copy(
                denied = denied - target,
                selected =
                    if (target == this.target) ConnectorRead(Access.Confirmed, confirmedAt = now)
                    else selected,
            )

    internal fun deny(target: ConnectorTarget, now: TimeMark): ConnectorAccountDirectory =
        copy(
            services = services - target,
            denied = denied + target,
            selected =
                if (target == this.target)
                    ConnectorRead(failure = ConnectorReadFailure.Unavailable, confirmedAt = now)
                else selected,
        )

    // A newer list or denial wins even if the user switched services while this was in flight.
    internal fun withOverview(
        incoming: Map<ConnectorTarget, ConnectedService>,
        newer: Set<ConnectorTarget>,
        now: TimeMark,
    ): ConnectorAccountDirectory {
        val read = ConnectorRead(Unit, confirmedAt = now)
        if (newer.isEmpty()) return refreshed(incoming, read, emptySet())
        val merged = incoming.toMutableMap()
        for (key in newer) {
            val current = services[key]
            if (current == null) merged.remove(key)
            else merged[key] = current.copy(entry = incoming[key]?.entry ?: current.entry)
        }
        return refreshed(merged, read, denied.intersect(newer))
    }

    // The overview supplies identities. Keep setup, policy and inspection results by account ID.
    // Only a service read can authorize a different set of accounts.
    internal fun refreshed(
        incoming: Map<ConnectorTarget, ConnectedService>,
        read: ConnectorRead<Unit>,
        unavailable: Set<ConnectorTarget>,
    ): ConnectorAccountDirectory {
        val rows = incoming.mapValues { (key, service) ->
            val previous = services[key] ?: return@mapValues service
            if (previous.accounts === service.accounts) return@mapValues service
            val byId = previous.accounts.associateBy { it.id }
            service.copy(
                accounts =
                    service.accounts.map { account ->
                        val existing = byId[account.id]
                        if (existing == null) account else account.withDetails(existing)
                    },
            )
        }
        val next: ConnectorRead<Access> =
            when {
                target == null || target in unavailable -> selected
                // After checkpoint loss, built-in membership is unknown until the next read.
                (target is ConnectorTarget.Builtin && read.data == null) ||
                    selected.failure == ConnectorReadFailure.Unavailable ->
                    ConnectorRead(startedAt = selected.startedAt)
                selected.data != Access.Confirmed -> selected
                else -> {
                    val before = services[target]?.accounts.orEmpty()
                    val after = rows[target]?.accounts.orEmpty()
                    val ids = after.mapTo(mutableSetOf()) { it.id }
                    if (before.size == ids.size && before.all { it.id in ids }) selected
                    else
                        ConnectorRead(
                            Access.Preview,
                            confirmedAt = read.confirmedAt,
                            startedAt = selected.startedAt,
                        )
                }
            }
        return copy(services = rows, overview = read, selected = next, denied = unavailable)
    }
}

private fun <T> ConnectorRead<*>.withData(data: T?): ConnectorRead<T> =
    ConnectorRead(data, failure, confirmedAt, failureRound, startedAt)
