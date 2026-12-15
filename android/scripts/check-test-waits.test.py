"""Exercise Kotlin test synchronization diagnostics on isolated source sets."""

import runpy
import tempfile
import unittest
from pathlib import Path

policy = runpy.run_path(str(Path(__file__).with_name("check-test-waits.py")))


class TestWaitsTest(unittest.TestCase):
    def scan(self, source, directory="app/src/test"):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            file = root / directory / "kotlin/ScreenTest.kt"
            file.parent.mkdir(parents=True)
            file.write_text(source)
            return policy["violations"](root)

    def test_blocking_sleeps_in_test_sources(self):
        for directory, call in (
            ("core/api/src/test", "Thread.sleep(20)"),
            ("app/src/sharedTest", "TimeUnit.SECONDS.sleep(1)"),
            ("app/src/androidTest", "android.os.SystemClock.sleep(100)"),
        ):
            with self.subTest(directory=directory):
                errors = self.scan(call, directory)
                self.assertEqual(1, len(errors))
                self.assertIn(f"{directory}/kotlin/ScreenTest.kt:1:", errors[0])
        self.assertEqual([], self.scan("Thread.sleep(20)", "app/src/main"))

    def test_direct_and_aliased_pauses_report_each_idle_wait(self):
        errors = self.scan(
            """val scenario = ui.activityRule.scenario
ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
ui.mainClock.advanceTimeByFrame()
val player = ui.runOnIdle { players.current }
scenario.moveToState(Lifecycle.State.RESUMED)
ui.waitForIdle()
scenario.moveToState(
    Lifecycle.State.CREATED
)
ui.waitForIdle()
ui.awaitIdle()
"""
        )
        self.assertEqual(3, len(errors))
        for error, line in zip(errors, [4, 10, 11]):
            self.assertIn(f"ScreenTest.kt:{line}:", error)
            self.assertIn("runOnUiThread", error)

    def test_waits_follow_the_last_move_in_a_chain_or_assignment(self):
        errors = self.scan(
            """val scenario = ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
ui.waitForIdle()
scenario.moveToState(Lifecycle.State.CREATED)
    .moveToState(Lifecycle.State.RESUMED)
ui.waitForIdle()
scenario.moveToState(Lifecycle.State.STARTED)
val active = ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
ui.runOnIdle { check(loaded) }
active.moveToState(Lifecycle.State.CREATED)
ui.awaitIdle()
"""
        )
        self.assertEqual(2, len(errors))
        self.assertIn("ScreenTest.kt:2:", errors[0])
        self.assertIn("ScreenTest.kt:10:", errors[1])

    def test_string_templates_distinguish_code_from_examples(self):
        errors = self.scan(
            '''val example = "Try ${if (slow) "Thread.sleep(20)" else "waitUntil"}"
val diagnostic = "result ${run { SystemClock.sleep(10) }}"
val raw = """"${run { Thread.sleep(10) }} Thread.sleep(20)""""
Thread.sleep(30)
'''
        )
        self.assertEqual(3, len(errors))
        for error, line in zip(errors, [2, 3, 4]):
            self.assertIn(f"ScreenTest.kt:{line}:", error)

    def test_only_the_paused_rule_in_its_own_block_is_affected(self):
        self.assertEqual(
            [],
            self.scan(
                """fun paused() {
    val scenario = compose.activityRule.scenario
    scenario.moveToState(Lifecycle.State.STARTED)
    compose.runOnUiThread { fixture.release() }
    other.waitForIdle()
    scenario.moveToState(Lifecycle.State.RESUMED)
    compose.runOnIdle { check(loaded) }
    scenario.moveToState(Lifecycle.State.DESTROYED)
}
fun independent() {
    val scenario = ActivityScenario.launch(OtherActivity::class.java)
    scenario.moveToState(Lifecycle.State.CREATED)
    compose.waitForIdle()
}
"""
            ),
        )

    def test_examples_and_controlled_time_are_allowed(self):
        self.assertEqual(
            [],
            self.scan(
                '''// Thread.sleep(10)
/* outer /* SystemClock.sleep(10) */ comment */
val example = """TimeUnit.SECONDS.sleep(3)"""
val text = "compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)"
compose.waitForIdle()
compose.waitUntil(5_000) { request.isCompleted }
mainLooper.idleFor(3, TimeUnit.SECONDS)
advanceTimeBy(100)
'''
            ),
        )


if __name__ == "__main__":
    unittest.main()
