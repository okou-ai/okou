package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.preferences.*
import android.os.Trace
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal fun tick(label: String) {
    Trace.beginSection("Sample.$label")
    Trace.endSection()
}

private val member = WorkspaceMembership("workspace", "Sample", "org:member")
private val access = MembershipAccess(member.id, member.role, emptyList())

// Temporary offline release fixture. Only synthetic state is visible to the app.
class CaptureApplication : OkouApplication() {
    private val mode by lazy {
        filesDir.resolve("trial").takeIf { it.exists() }?.readText() ?: "seed"
    }
    val sdkFirst get() = mode != "both" && mode != "seed"

    override fun onCreate() {
        val trial = mode
        tick("app.$trial")
        super.onCreate()
        if (trial == "seed") {
            val owner = WorkspaceIdentity(BuildConfig.API_ORIGIN, "cached", "earlier", member.id)
                .withAccess(member.role, access)
            runBlocking {
                chatCache.open(owner) { true }.use {
                    val page = ChatArchive(listOf(testConfirmedChat(title = "Cached")))
                    checkNotNull(it.saveWithEpoch(ChatCheckpoint(page, ChatCursor(), emptyList(), ChatCursor()), System.currentTimeMillis()))
                }
            }
        }
        tick("appEnd")
    }

    override fun startCrashReporting() {
        if (mode != "clerk" && mode != "none") super.startCrashReporting()
    }

    override fun createAuthentication(): Authentication {
        val sdk = if (mode == "sentry" || mode == "none") null else super.createAuthentication()
        tick("adapter")
        if (mode == "failure") return checkNotNull(sdk)
        return object : Authentication {
            private val cached = mode != "uncached"
            private val session = NativeSession(if (cached) "cached" else "uncached", "local", member.id, true)
            private val signedIn = AuthenticationState(
                initialized = true, session = session, complete = true,
                membershipAccess = if (cached) listOf(access) else null,
            )
            override val state = MutableStateFlow(when (mode) {
                "signedout" -> AuthenticationState(initialized = true)
                "slow" -> AuthenticationState()
                else -> signedIn
            })

            override fun initialize() {
                sdk?.initialize()
                if (mode == "slow") applicationScope.launch {
                    delay(1800)
                    state.value = signedIn
                }
            }

            override suspend fun refresh(expected: NativeSession): MembershipAccess {
                tick("refresh")
                delay(1300)
                tick("verified")
                return access
            }

            override suspend fun token(expected: NativeSession): String? = awaitCancellation()
            override suspend fun memberships(expected: NativeSession) = listOf(member)
            override fun cachedWorkspaceMembership(expected: NativeSession) = if (cached) member else null
            override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) = error("Unexpected selection")
            override suspend fun signOut(expected: NativeSession) = error("Unexpected sign-out")
        }
    }

    override fun createWorkspaceSession(identity: WorkspaceIdentity, tokens: WorkspaceTokenProvider): WorkspaceSession {
        val session = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by session {
            override suspend fun organization() = Organization(
                member.id, member.name, tier = "pro", computerLimit = 5L, role = OrganizationRole.MEMBER,
            )
            override val memberPreferences = object : MemberPreferencesService by session.memberPreferences {
                override suspend fun preferences() = MemberPreferences(
                    timezone = "UTC", locale = MemberLocale.EN_US, supportedLocales = MemberLocale.entries,
                    theme = MemberTheme.SYSTEM, colorTheme = MemberColorTheme.DEFAULT,
                )
            }
        }
    }
}
