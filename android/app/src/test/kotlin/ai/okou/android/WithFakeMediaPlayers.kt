package ai.okou.android

import androidx.test.core.app.ApplicationProvider

internal inline fun ComposeRuleFixture.withFakeMediaPlayers(
    players: FakeMediaPlayerRegistry = FakeMediaPlayerRegistry(),
    manualClock: Boolean = false,
    block: (FakeMediaPlayerRegistry) -> Unit,
) {
    val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
    val previous = app.mediaPlayerFactory
    app.mediaPlayerFactory = players.factory()
    try {
        if (manualClock) compose.runWithManualClock { block(players) } else block(players)
    } finally {
        app.mediaPlayerFactory = previous
    }
}
