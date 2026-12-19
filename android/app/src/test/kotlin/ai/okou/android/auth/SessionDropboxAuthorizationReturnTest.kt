package ai.okou.android.auth

import ai.okou.android.CONNECTOR_DROPBOX_ACCOUNT
import ai.okou.android.CONNECTOR_DROPBOX_AUTH_CODE
import ai.okou.android.CONNECTOR_DROPBOX_CLIENT_ID
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.connectors.ConnectorTarget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionDropboxAuthorizationReturnTest : SessionModelTestFixture() {
    @Test
    fun sessionRoutesDropboxAuthorizationReturnToDirectoryAndConversationCardModels() {
        ConnectorApiFixture(includeProviderAppExamples = true).use { fixture ->
            fixture.enableAndroidProviderAppNative = true
            check(configure = { it.connectors = fixture.service }) { model, _ ->
                runCurrent()
                val ready = checkNotNull(model.uiState.value.ready)
                val directory = checkNotNull(ready.connectors)
                val card = checkNotNull(ready.actionCards?.connectors?.authorization).authorization

                for (targetModel in listOf(directory, card)) {
                    targetModel.setOpen(true, loadBrowse = false)
                    targetModel.select(ConnectorTarget.Builtin("dropbox"))
                    targetModel.uiState.first { it.detail.data != null && it.accounts.data != null }
                    targetModel.startAuthorization(
                        null,
                        "oauth",
                        emptyMap(),
                        nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
                    )
                    val step =
                        targetModel.uiState
                            .first { state ->
                                val action = state.action
                                action != null &&
                                    !action.busy &&
                                    action.authorization is ConnectorAuthorization.DropboxNative
                            }
                            .action
                            ?.authorization as ConnectorAuthorization.DropboxNative
                    targetModel.launchDropboxNative(step.attemptId) { true }
                    targetModel.uiState.first { it.action?.nativeLaunched == true }

                    // Simulate Dropbox covering MainActivity, then synchronous onNewIntent return
                    // before onResume.
                    targetModel.pause()
                    assertFalse(
                        model.onDropboxAuthorizationReturn(
                            "oauth2code:wrong:S256:offline",
                            CONNECTOR_DROPBOX_AUTH_CODE,
                        ),
                    )
                    assertTrue(
                        model.onDropboxAuthorizationReturn(
                            step.expectedAuthState,
                            CONNECTOR_DROPBOX_AUTH_CODE,
                        ),
                    )
                    targetModel.resume()

                    val authorized =
                        targetModel.uiState.first {
                            it.action?.result == ConnectorResult.Authorized
                        }
                    assertEquals(
                        CONNECTOR_DROPBOX_ACCOUNT,
                        authorized.action?.target?.connectionId,
                    )
                    targetModel.dismissAction()
                    targetModel.setOpen(false)
                }
                assertEquals(2, fixture.dropboxCallbackRequests.size)
            }
        }
    }
}
