package ai.okou.android.preferences

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberSystemTimeFormatRevision
import android.icu.text.TimeZoneNames
import android.icu.util.TimeZone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import java.text.CollationKey
import java.text.Collator
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.zone.ZoneRules
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val utcTimezone = "Etc/UTC"
private const val gmtTimezone = "Etc/GMT"

private class CanonicalTimezone(val id: String, val zone: TimeZone, val rules: ZoneRules?)

private val locationTimezones: List<CanonicalTimezone> by lazy {
    val ids =
        TimeZone.getAvailableIDs()
            .asSequence()
            .mapNotNull { TimeZone.getCanonicalID(it) }
            .distinct()
            // ICU uses the world region for zones without a named location.
            .filter { TimeZone.getRegion(it) != "001" }
            .toMutableSet()
    ids += utcTimezone
    ids.map { id -> CanonicalTimezone(id, TimeZone.getFrozenTimeZone(id), zoneRulesFor(id)) }
}

data class TimezoneOption(val id: String, val name: String?, val offsetMinutes: Int?)

internal data class TimezoneOffsetWindow(
    val validFromMillis: Long,
    val validUntilInclusiveMillis: Long,
) {
    operator fun contains(atMillis: Long): Boolean =
        atMillis in validFromMillis..validUntilInclusiveMillis

    fun intersect(other: TimezoneOffsetWindow): TimezoneOffsetWindow =
        TimezoneOffsetWindow(
            maxOf(validFromMillis, other.validFromMillis),
            minOf(validUntilInclusiveMillis, other.validUntilInclusiveMillis),
        )
}

internal data class PreparedTimezoneCatalog(
    val locale: Locale,
    val utcName: String,
    val window: TimezoneOffsetWindow,
    val options: List<TimezoneOption>,
    val indexById: Map<String, Int>,
) {
    fun matches(locale: Locale, utcName: String, atMillis: Long): Boolean =
        this.locale == locale && this.utcName == utcName && atMillis in window
}

private data class PreparedTimezoneSelection(
    val current: String,
    val window: TimezoneOffsetWindow,
    val options: List<TimezoneOption>,
) {
    fun matches(current: String, atMillis: Long): Boolean =
        this.current == current && atMillis in window
}

private data class TimezoneCacheSlot(
    val catalog: PreparedTimezoneCatalog,
    val selection: PreparedTimezoneSelection? = null,
)

private class SortableTimezoneOption(
    val option: TimezoneOption,
    val sortKey: CollationKey,
) : Comparable<SortableTimezoneOption> {
    override fun compareTo(other: SortableTimezoneOption): Int {
        val leftOffset = option.offsetMinutes ?: Int.MAX_VALUE
        val rightOffset = other.option.offsetMinutes ?: Int.MAX_VALUE
        if (leftOffset != rightOffset) return leftOffset.compareTo(rightOffset)
        val byName = sortKey.compareTo(other.sortKey)
        if (byName != 0) return byName
        return option.id.compareTo(other.option.id)
    }
}

/**
 * Prepares full time zone picker options off the main thread and retains at most one active locale
 * and constant-offset period so reopens do not rebuild or retain stale periods.
 */
class TimezoneOptionStore(
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val cacheLock = Any()

    @Volatile private var slot: TimezoneCacheSlot? = null

    fun getIfValid(
        current: String,
        locale: Locale,
        utcName: String,
        atMillis: Long,
    ): List<TimezoneOption>? {
        val cached = slot ?: return null
        if (!cached.catalog.matches(locale, utcName, atMillis)) return null
        if (current in cached.catalog.indexById) return cached.catalog.options
        val selection = cached.selection
        if (selection != null && selection.matches(current, atMillis)) return selection.options
        return null
    }

    suspend fun prepare(
        current: String,
        locale: Locale,
        utcName: String,
        atMillis: Long,
    ): List<TimezoneOption> =
        withContext(dispatcher) {
            val context = currentCoroutineContext()
            val existing =
                synchronized(cacheLock) {
                    context.ensureActive()
                    val currentSlot = slot
                    when {
                        currentSlot == null -> null
                        !currentSlot.catalog.matches(locale, utcName, atMillis) -> {
                            // Drop stale locale or offset-period entries immediately so they are
                            // not retained while rebuilding or if this preparation is cancelled.
                            slot = null
                            null
                        }
                        currentSlot.selection != null &&
                            !currentSlot.selection.matches(current, atMillis) -> {
                            TimezoneCacheSlot(currentSlot.catalog).also { slot = it }
                        }
                        else -> currentSlot
                    }
                }
            val catalog =
                existing?.catalog
                    ?: buildCanonicalTimezoneCatalog(locale, utcName, atMillis) {
                        context.ensureActive()
                    }
            context.ensureActive()
            if (current in catalog.indexById) {
                synchronized(cacheLock) {
                    context.ensureActive()
                    if (slot?.catalog !== catalog) {
                        slot = TimezoneCacheSlot(catalog)
                    }
                }
                return@withContext catalog.options
            }
            val existingSelection = existing?.takeIf { it.catalog === catalog }?.selection
            val selection =
                if (existingSelection != null && existingSelection.matches(current, atMillis)) {
                    existingSelection
                } else {
                    deriveTimezoneSelection(catalog, current, atMillis) { context.ensureActive() }
                }
            synchronized(cacheLock) {
                context.ensureActive()
                slot = TimezoneCacheSlot(catalog, selection)
            }
            selection.options
        }
}

private val SharedTimezoneOptionStore = TimezoneOptionStore()

val LocalTimezoneOptionStore = staticCompositionLocalOf { SharedTimezoneOptionStore }

// The picker has one row per canonical location and a single UTC/GMT row.
fun timezoneOptionId(id: String): String? {
    val canonical = TimeZone.getCanonicalID(id)
    return if (isUtcTimezone(canonical)) utcTimezone else canonical
}

fun timezoneOptions(
    current: String,
    locale: Locale,
    utcName: String,
    atMillis: Long = System.currentTimeMillis(),
): List<TimezoneOption> {
    val catalog = buildCanonicalTimezoneCatalog(locale, utcName, atMillis)
    if (current in catalog.indexById) return catalog.options
    return deriveTimezoneSelection(catalog, current, atMillis).options
}

private fun zoneRulesFor(id: String): ZoneRules? =
    try {
        ZoneId.of(id).rules
    } catch (_: DateTimeException) {
        null
    }

private fun zoneOffsetWindow(
    zone: TimeZone,
    rules: ZoneRules?,
    atMillis: Long,
    instant: Instant,
    inclusiveInstant: Instant,
): TimezoneOffsetWindow {
    if (zone.id == TimeZone.UNKNOWN_ZONE_ID) {
        return TimezoneOffsetWindow(Long.MIN_VALUE, Long.MAX_VALUE)
    }
    if (rules == null) {
        return TimezoneOffsetWindow(atMillis, atMillis)
    }
    if (rules.isFixedOffset) {
        return TimezoneOffsetWindow(Long.MIN_VALUE, Long.MAX_VALUE)
    }
    val previous = rules.previousTransition(inclusiveInstant)
    val next = rules.nextTransition(instant)
    val from = previous?.instant?.toEpochMilli() ?: Long.MIN_VALUE
    val untilInclusive = next?.instant?.toEpochMilli()?.let { it - 1 } ?: Long.MAX_VALUE
    return TimezoneOffsetWindow(from, untilInclusive)
}

internal fun buildCanonicalTimezoneCatalog(
    locale: Locale,
    utcName: String,
    atMillis: Long,
    checkActive: () -> Unit = {},
): PreparedTimezoneCatalog {
    checkActive()
    val zones = locationTimezones
    val names = TimeZoneNames.getInstance(locale)
    val collator = Collator.getInstance(locale)
    val instant = Instant.ofEpochMilli(atMillis)
    val inclusiveInstant = instant.plusNanos(1)
    var validFrom = Long.MIN_VALUE
    var validUntilInclusive = Long.MAX_VALUE
    val sortable = ArrayList<SortableTimezoneOption>(zones.size)
    for (entry in zones) {
        checkActive()
        val zone = entry.zone
        val name = if (entry.id == utcTimezone) utcName else names.getExemplarLocationName(entry.id)
        val window = zoneOffsetWindow(zone, entry.rules, atMillis, instant, inclusiveInstant)
        if (window.validFromMillis > validFrom) validFrom = window.validFromMillis
        if (window.validUntilInclusiveMillis < validUntilInclusive) {
            validUntilInclusive = window.validUntilInclusiveMillis
        }
        val option = TimezoneOption(entry.id, name, zone.getOffset(atMillis) / 60_000)
        sortable.add(
            SortableTimezoneOption(option, collator.getCollationKey(option.name ?: option.id)),
        )
    }
    checkActive()
    sortable.sort()
    val options = ArrayList<TimezoneOption>(sortable.size)
    val indexById = HashMap<String, Int>((sortable.size * 4) / 3 + 1)
    for (index in sortable.indices) {
        val option = sortable[index].option
        options.add(option)
        indexById[option.id] = index
    }
    return PreparedTimezoneCatalog(
        locale = locale,
        utcName = utcName,
        window = TimezoneOffsetWindow(validFrom, validUntilInclusive),
        options = options,
        indexById = indexById,
    )
}

private fun deriveTimezoneSelection(
    catalog: PreparedTimezoneCatalog,
    current: String,
    atMillis: Long,
    checkActive: () -> Unit = {},
): PreparedTimezoneSelection {
    checkActive()
    val names = TimeZoneNames.getInstance(catalog.locale)
    val collator = Collator.getInstance(catalog.locale)
    val zone = TimeZone.getFrozenTimeZone(current)
    val selectedZone = timezoneOptionId(current)
    val currentOption = timezoneOption(current, zone, names, catalog.utcName, atMillis)
    val replaceIndex = selectedZone?.let(catalog.indexById::get)
    val base = catalog.options
    val result = ArrayList<TimezoneOption>(if (replaceIndex != null) base.size else base.size + 1)
    for (index in base.indices) {
        if (index != replaceIndex) result.add(base[index])
    }
    val currentOffset = currentOption.offsetMinutes ?: Int.MAX_VALUE
    val currentLabel = currentOption.name ?: currentOption.id
    var insertAt = result.size
    for (index in result.indices) {
        val item = result[index]
        val itemOffset = item.offsetMinutes ?: Int.MAX_VALUE
        if (itemOffset < currentOffset) continue
        if (itemOffset > currentOffset) {
            insertAt = index
            break
        }
        val byName = collator.compare(currentLabel, item.name ?: item.id)
        if (byName < 0 || (byName == 0 && currentOption.id < item.id)) {
            insertAt = index
            break
        }
    }
    result.add(insertAt, currentOption)
    val instant = Instant.ofEpochMilli(atMillis)
    val rules =
        if (zone.id == TimeZone.UNKNOWN_ZONE_ID) null
        else zoneRulesFor(TimeZone.getCanonicalID(current) ?: current) ?: zoneRulesFor(current)
    val window =
        catalog.window.intersect(
            zoneOffsetWindow(zone, rules, atMillis, instant, instant.plusNanos(1)),
        )
    return PreparedTimezoneSelection(current, window, result)
}

private fun isUtcTimezone(canonical: String?) = canonical == utcTimezone || canonical == gmtTimezone

private fun timezoneOption(
    id: String,
    names: TimeZoneNames,
    utcName: String,
    atMillis: Long,
): TimezoneOption = timezoneOption(id, TimeZone.getFrozenTimeZone(id), names, utcName, atMillis)

private fun timezoneOption(
    id: String,
    zone: TimeZone,
    names: TimeZoneNames,
    utcName: String,
    atMillis: Long,
): TimezoneOption {
    if (zone.id == TimeZone.UNKNOWN_ZONE_ID) return TimezoneOption(id, null, null)
    val canonical = TimeZone.getCanonicalID(id)
    val name =
        if (isUtcTimezone(canonical)) utcName else names.getExemplarLocationName(canonical ?: id)
    return TimezoneOption(id, name, zone.getOffset(atMillis) / 60_000)
}

@Composable
fun timezoneLabel(id: String, atMillis: Long? = null): String {
    val locale = LocalConfiguration.current.locales[0]
    val revision = rememberSystemTimeFormatRevision()
    val names = remember(locale) { TimeZoneNames.getInstance(locale) }
    val utcName = stringResource(UiR.string.settings_timezone_utc)
    val option =
        remember(id, names, utcName, revision, atMillis) {
            timezoneOption(id, names, utcName, atMillis ?: System.currentTimeMillis())
        }
    return timezoneLabel(option)
}

@Composable
fun timezoneLabel(option: TimezoneOption): String {
    val name = option.name ?: return option.id
    val offsetMinutes = option.offsetMinutes ?: return option.id
    return stringResource(UiR.string.settings_timezone_format, name, timezoneOffset(offsetMinutes))
}

fun timezoneOffsetLabel(offset: ZoneOffset): String =
    "UTC" + timezoneOffset(offset.totalSeconds / 60)

private fun timezoneOffset(offsetMinutes: Int): String {
    val hours = abs(offsetMinutes) / 60
    val minutes = abs(offsetMinutes) % 60
    val sign = if (offsetMinutes < 0) "-" else "+"
    return if (minutes == 0) "$sign$hours" else "$sign$hours:${minutes.toString().padStart(2, '0')}"
}
