package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectRecord
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ProjectSnapshotVariant2
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class ProjectSyncTest {
    private val archiveUrl = "https://storage.test/projects-archive"
    private val validNames = listOf("\u001C", "\u001D", "\u001E", "\u001F", "a".repeat(119) + "🚀")

    private fun TestScope.sync(reader: Reader) =
        ProjectSync(reader, StandardTestDispatcher(testScheduler))

    @Test
    fun projectReceiptsKeepControlSeparatorsAndNamesAtTheCodePointLimit() {
        for (name in validNames) {
            val record = ProjectRecord(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE)
            assertEquals(name, record.asConfirmedProject(CHAT_PROJECT).name)
        }
    }

    @Test
    fun projectRecordsAndSnapshotsRejectBlankAndOverlongNames() = runTest {
        for (name in listOf("", " ", "\uFEFF", " \uFEFF\t", "a".repeat(120) + "🚀")) {
            val record = ProjectRecord(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE)
            expectFailure<ApiFailure.IncompatibleResponse> {
                record.asConfirmedProject(CHAT_PROJECT)
            }
            val project = ConfirmedProject(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE)
            val reader =
                Reader(
                    snapshot = { ProjectSnapshotVariant2(archiveUrl, CHAT_EVENT, 17) },
                    archive = { ProjectArchive(listOf(project), CHAT_EVENT, 17) },
                )
            expectFailure<ApiFailure.IncompatibleResponse> { sync(reader).synchronize(null) }
        }
    }

    private class Reader(
        var snapshot: suspend () -> ProjectSnapshot = {
            ProjectSnapshotVariant1(emptyList(), null, 0)
        },
        var archive: suspend (String) -> ProjectArchive = { ProjectArchive(emptyList(), null, 0) },
        var events: suspend (Long) -> ProjectEvents = {
            ProjectEvents(emptyList(), hasMore = false)
        },
    ) : ProjectMetadataReader {
        val calls = mutableListOf<String>()

        override suspend fun projectSnapshot(): ProjectSnapshot {
            calls += "snapshot"
            return snapshot()
        }

        override suspend fun projectArchive(url: String): ProjectArchive {
            calls += "archive:$url"
            return archive(url)
        }

        override suspend fun projectEvents(since: Long): ProjectEvents {
            calls += "events:$since"
            return events(since)
        }
    }
}
