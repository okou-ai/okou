package ai.okou.android.settings

fun resettableCodexSubscription(
    accountId: String,
    email: String = "$accountId@example.test",
) =
    ModelAccountSubscription(
        id = accountId,
        type = ModelAccountType.CODEX_OAUTH_TOKEN,
        framework = ModelAccountFramework.CODEX,
        accountEmail = email,
        createdAt = "2026-12-07T00:00:00Z",
        updatedAt = "2026-12-07T00:00:00Z",
        needsReconnect = false,
        lastRefreshErrorCode = null,
        subscriptionResetSupported = true,
        subscriptionResetCredits = 1,
    )
