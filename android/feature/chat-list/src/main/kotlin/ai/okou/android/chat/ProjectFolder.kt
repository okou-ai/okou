package ai.okou.android.chat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

data class ProjectFolder(
    val connectionId: String,
    val path: String,
    val home: String,
    val computerName: String,
) {
    val displayPath: String
        get() =
            when {
                path == home -> "~"
                path.startsWith("$home/") -> "~" + path.removePrefix(home)
                else -> path
            }
}

data class ProjectComputer(
    val connectionId: String,
    val name: String,
    val shared: Boolean,
    val offline: Boolean,
    @param:DrawableRes val image: Int,
)

class ProjectComputers(
    val devices: List<ProjectComputer>?,
    val failed: Boolean,
    val denied: Boolean,
    val retry: () -> Unit,
    val list: suspend (String, String?) -> FolderRead,
) {
    fun removed(id: String): Boolean = denied || devices?.none { it.connectionId == id } == true
}

sealed interface FolderRead {
    data class Listing(
        val path: String,
        val parent: String?,
        val home: String,
        val children: List<String>,
        val truncated: Boolean,
    ) : FolderRead

    enum class Failure : FolderRead {
        Access,
        Offline,
        Unsupported,
        Disconnected,
        Denied,
        Missing,
    }
}

internal fun String.validProjectPath(): Boolean =
    length in 1..1024 &&
        startsWith('/') &&
        this == trim() &&
        none { it == '\u0000' || it == '\r' || it == '\n' }

/** One visit, isolated from the confirmed choice until Select. */
internal class ProjectFolderBrowser(initial: ProjectFolder?) {
    val search = TextFieldState()
    var page by mutableStateOf(initial?.let { Page(it.connectionId, it.computerName, it.path) })

    class Page(val connectionId: String, val name: String, path: String?) {
        class Request(val path: String?)

        var pending by mutableStateOf<Request?>(Request(path))
            private set

        var listing by mutableStateOf<FolderRead.Listing?>(null)
            private set

        var error by mutableStateOf<FolderRead.Failure?>(null)
            private set

        var editing by mutableStateOf(false)
            private set

        val input = TextFieldState()
        private var lastPath = path

        fun edit() {
            input.setTextAndPlaceCursorAtEnd(listing?.path ?: lastPath ?: "~")
            error = null
            editing = true
        }

        fun cancelEdit() {
            editing = false
            pending = null
            error = null
            if (listing == null) open(null)
        }

        fun open(path: String? = lastPath) {
            error = null
            lastPath = path
            pending = Request(path)
        }

        fun revoke() {
            listing = null
            pending = null
            editing = false
            input.clearText()
            error = FolderRead.Failure.Access
        }

        fun complete(request: Request, result: FolderRead) {
            if (pending !== request) return
            pending = null
            when (result) {
                is FolderRead.Listing -> {
                    listing = result
                    editing = false
                }
                is FolderRead.Failure -> {
                    error = result
                    if (result == FolderRead.Failure.Access) revoke()
                }
            }
        }
    }
}
