package ai.okou.android

import io.sentry.JsonSerializer
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import io.sentry.protocol.Device
import io.sentry.protocol.User
import java.io.StringWriter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReportingTest {
    @Test
    fun crashReportKeepsDeviceModelWithoutExposingInstallationId() {
        val installationId = "test-installation-id"
        val event = SentryEvent()
        event.user = User().apply { id = installationId }
        event.contexts.setDevice(
            Device().apply {
                id = installationId
                model = "Pixel 9"
            },
        )

        val output = StringWriter()
        JsonSerializer(SentryOptions()).serialize(CrashReporting.sanitize(event), output)

        val report = output.toString()
        assertTrue(report.contains("Pixel 9"))
        assertFalse(report.contains(installationId))
    }
}
