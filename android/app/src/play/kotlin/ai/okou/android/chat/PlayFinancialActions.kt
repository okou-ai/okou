package ai.okou.android.chat

internal val financialActions: FinancialActions? = null

// The card accepts plan parameters in any order, including extra attribution parameters.
internal val resolvePlanQuery: ((String) -> String?)? = { value ->
    TrustedPlatformUrls.parseTrustedPlatformUrl(value)
        ?.takeIf { it.isWorkspacePlanLink() }
        ?.toString()
}
