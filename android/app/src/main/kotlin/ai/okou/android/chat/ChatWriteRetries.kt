package ai.okou.android.chat

import ai.okou.android.api.UnexecutedWriteRetryBudget

/** A pin reorder shares its retry budget across the individual rank writes. */
internal typealias ChatWriteRetries = UnexecutedWriteRetryBudget
