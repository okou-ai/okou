"""Apply the offline fixture only to a disposable Android Capture build."""
from pathlib import Path

app = Path("android/app/src/main/kotlin/ai/okou/android")
fixture = Path(__file__).parent
def replace(path, source, target):
    text = path.read_text()
    assert text.count(source) == 1, (source, text.count(source))
    path.write_text(text.replace(source, target))

def add_import(path, *types):
    text = path.read_text()
    for typ in types:
        if f"import {typ}" not in text:
            text = text.replace("\nimport ", "\nimport " + typ + "\nimport ", 1)
    path.write_text(text)

replace(Path("android/app/build.gradle.kts"), 'ndk { abiFilters += releaseAbis }',
        'ndk { abiFilters += "x86_64" }\n            signingConfig = signingConfigs.getByName("debug")')
replace(app.parents[4] / "main/AndroidManifest.xml", 'android:name=".OkouApplication"', 'android:name=".CaptureApplication"')
sample = Path('android/core/chat/src/testFixtures/kotlin/ai/okou/android/ChatReplayFixture.kt').read_text()
(app / "CaptureApplication.kt").write_text((fixture / "CaptureApplication.kt").read_text() + "\n" + sample[sample.index("const val CHAT_PROJECT"):sample.index("fun chatEventWire")])
main = app / 'MainActivity.kt'
configure = """
        intent?.getStringExtra("nextTrial")?.let { filesDir.resolve("trial").writeText(it) }
"""
replace(main,'        super.onNewIntent(intent)', '        super.onNewIntent(intent)' + configure.replace('intent?.','intent.'))
replace(main,'        super.onCreate(savedInstanceState)', '        super.onCreate(savedInstanceState)' + configure + """
        window.decorView.viewTreeObserver.addOnDrawListener {
            tick("draw." + session.uiState.value.stage.name)
        }
""")
replace(main,'        super.onResume()', '        super.onResume()\n        tick("resume")')
replace(main,'    override fun onNewIntent(intent: Intent) {', '''
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) tick("down")
        return super.dispatchTouchEvent(ev)
    }

    override fun onNewIntent(intent: Intent) {''')
replace(app / 'WorkspaceHubActions.kt','        chrome.focusSearch = true\n        state.navigation =\n            state.navigation.copy(\n                target = preservedTarget,','        tick("accepted")\n        chrome.focusSearch = true\n        state.navigation =\n            state.navigation.copy(\n                target = preservedTarget,')
host = app / 'WorkspaceListPaneHost.kt'
add_import(host, 'androidx.compose.ui.layout.onGloballyPositioned','androidx.compose.ui.layout.boundsInWindow')
replace(host,'.testTag("workspace_search_entry")','''.testTag("workspace_search_entry")
                .onGloballyPositioned {
                    val xy = it.boundsInWindow().center
                    android.util.Log.i("SampleButton", "pos " + xy.x.toInt() + " " + xy.y.toInt())
                }.drawBehind { tick("button") }''')
query = app / 'chat/WorkspaceSearchScreen.kt'
add_import(query,'androidx.compose.ui.draw.drawBehind')
replace(query,'.testTag("chat_search_query")', '.testTag("chat_search_query").drawBehind { ai.okou.android.tick("query"); if (search.input.text.toString() == "ca") ai.okou.android.tick("typed") }')
replace(query, 'if (it.isFocused) onInputFocusGained()', 'if (it.isFocused) { ai.okou.android.tick("focused"); android.util.Log.i("SampleButton", "field"); onInputFocusGained() }')
replace(main,'    override fun onNewIntent(intent: Intent) {','''
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.decorView.postOnAnimation { android.util.Log.i("SampleButton", "window") }
        }
    }

    override fun onNewIntent(intent: Intent) {''')
chat = Path('android/feature/chat-list/src/main/kotlin/ai/okou/android/chat/ChatListScreen.kt')
add_import(chat, 'androidx.compose.ui.draw.drawBehind')
replace(chat,'.testTag("chat_$threadId")','.testTag("chat_$threadId").drawBehind { android.os.Trace.beginSection("Sample.row"); android.os.Trace.endSection() }')
auth = Path('android/core/auth/src/main/kotlin/ai/okou/android/auth/ClerkAuthentication.kt')
replace(auth,'                val session = client?.currentSession','''                android.os.Trace.beginSection(if (error != null || failed) "Sample.clerkFailed" else if (initialized) "Sample.clerkReady" else "Sample.clerkPending")
                android.os.Trace.endSection()
                val session = client?.currentSession''')
replace(auth, '            Clerk.initialize(', '            android.os.Trace.beginSection("Sample.Clerk.initialize")\n            Clerk.initialize(')
replace(auth, '        } catch (_: IllegalArgumentException) {\n            setupFailed.value = true','        android.os.Trace.endSection()\n        } catch (_: IllegalArgumentException) {\n            setupFailed.value = true')
replace(app / "auth/SessionModel.kt","        syncPushForeground(state)",'        ai.okou.android.tick("state." + state.stage.name)\n        syncPushForeground(state)')
replace(app / "OkouApplication.kt","    Trace.beginSection(name)",'''    Trace.setCounter("artBytes", android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0)
    Trace.beginSection(name)''')
replace(app / "OkouApplication.kt","        Trace.endSection()",'''        Trace.endSection()
        Trace.setCounter("artBytes", android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0)''')
application = app / "OkouApplication.kt"
code = application.read_text()
cleanup = code.index("        applicationScope.launch {",code.index("    override fun onCreate() {"))
crash = code.index('        traceStartup("Okou.startCrashReporting")')
push = code.index('        traceStartup("Okou.startPushRegistration")')
sdk = code[crash:push]
jobs = code[cleanup:crash].replace('            cacheDir.resolve("chat-thumbnails', '            tick("cleanupBegin")\n            cacheDir.resolve("chat-thumbnails').replace('            chatCache.removeLegacyReadingAnchors()', '            chatCache.removeLegacyReadingAnchors()\n            tick("cleanupEnd")')
application.write_text((code[:cleanup] + '''
        val early = (this as? CaptureApplication)?.sdkFirst == true
        if (early) {
''' + sdk + '        }\n' + jobs + '        if (!early) {\n' + sdk + '        }\n' + code[push:]).replace("applicationScope.launch { prewarmBrandTypefaces(this@OkouApplication) }", 'applicationScope.launch { tick("prewarmBegin"); prewarmBrandTypefaces(this@OkouApplication); tick("prewarmEnd") }'))
