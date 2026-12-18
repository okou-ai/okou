package ai.okou.android.connectors

import java.util.Locale

sealed interface ConnectorTarget {
    val wireKey: String
    val rowKey: String

    data class Builtin(val slug: String) : ConnectorTarget {
        override val wireKey: String
            get() = "$BUILTIN_PREFIX$slug"

        override val rowKey: String
            get() = "$ROW_PREFIX$slug"
    }

    data class Custom(val id: String) : ConnectorTarget {
        val canonicalId: String
            get() = id.lowercase(Locale.ROOT)

        override val wireKey: String
            get() = "$CUSTOM_PREFIX$canonicalId"

        override val rowKey: String
            get() = "$CUSTOM_ROW_PREFIX$canonicalId"

        override fun equals(other: Any?): Boolean =
            other is Custom && canonicalId == other.canonicalId

        override fun hashCode(): Int = canonicalId.hashCode()
    }

    companion object {
        private const val BUILTIN_PREFIX = "builtin:"
        private const val CUSTOM_PREFIX = "custom:"
        private const val ROW_PREFIX = "connector-"
        private const val CUSTOM_ROW_PREFIX = "connector-custom-"

        fun parseWireKey(raw: String): ConnectorTarget? =
            when {
                raw.startsWith(BUILTIN_PREFIX) ->
                    raw.removePrefix(BUILTIN_PREFIX).takeIf(String::isNotEmpty)?.let(::Builtin)
                raw.startsWith(CUSTOM_PREFIX) ->
                    raw.removePrefix(CUSTOM_PREFIX)
                        .takeIf(String::isNotEmpty)
                        ?.let { Custom(it.lowercase(Locale.ROOT)) }
                raw.isNotEmpty() -> Builtin(raw)
                else -> null
            }
    }
}
