package ai.okou.android.chat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal val ProjectFolder.displayPath: String
    get() = path.abbreviatingHome(home)

private fun String.abbreviatingHome(home: String): String =
    when {
        this == home -> "~"
        home == "/" -> "~$this"
        startsWith("$home/") -> "~" + removePrefix(home)
        else -> this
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
        InvalidPath,
        Denied,
        Missing,
    }
}

// Some hosts trim the requested name and return a different directory.
private fun FolderRead.Listing.matches(requested: String?): Boolean {
    if (requested == null) return true
    val address = if (requested.startsWith('~')) path.abbreviatingHome(home) else path
    return requested == address || (address != "/" && requested == "$address/")
}

internal fun String.validProjectPath(): Boolean =
    startsWith('/') &&
        hasAtMostCodePoints(1024) &&
        this == trimJsWhitespace() &&
        none { it == '\u0000' || it == '\r' || it == '\n' }

/** One visit, isolated from the confirmed choice until Select. */
internal class ProjectFolderBrowser(initial: ProjectFolder?) {
    val search = TextFieldState()
    var page by mutableStateOf(initial?.let { Page(it.connectionId, it.computerName, it.path) })

    class Page(val connectionId: String, val name: String, path: String?) {
        sealed interface Read {
            val listing: FolderRead.Listing?

            class Loading(val path: String?, override val listing: FolderRead.Listing?) : Read

            class Loaded(override val listing: FolderRead.Listing) : Read

            class Failed(
                val path: String?,
                val reason: FolderRead.Failure,
                override val listing: FolderRead.Listing?,
            ) : Read

            data object Revoked : Read {
                override val listing: FolderRead.Listing? = null
            }
        }

        // A typed path only replaces the browsing result after a successful read.
        private class PathEdit(val input: TextFieldState) {
            var attempt by mutableStateOf<Read?>(null)
        }

        private var browse by mutableStateOf<Read>(Read.Loading(path, null))
        private var editor by mutableStateOf<PathEdit?>(null)
        val input
            get() = editor?.input

        val read: Read?
            get() {
                val current = editor ?: return browse
                return current.attempt?.takeUnless {
                    it is Read.Failed && it.path != current.input.text.toString()
                }
            }

        val request
            get() = read as? Read.Loading

        val selection: FolderRead.Listing?
            get() = (read as? Read.Loaded)?.listing?.takeIf { it.path.validProjectPath() }

        fun edit() {
            val path = browse.listing?.path ?: (browse as? Read.Failed)?.path ?: "~"
            editor = PathEdit(TextFieldState(path))
        }

        fun cancelEdit() {
            editor = null
        }

        fun open(path: String?) = update(Read.Loading(path, read?.listing))

        fun retry() {
            val failure = read as? Read.Failed ?: return
            open(failure.path)
        }

        private fun update(result: Read) {
            val current = editor
            if (current == null) browse = result else current.attempt = result
        }

        fun revoke() {
            browse = Read.Revoked
            editor = null
        }

        fun complete(request: Read.Loading, result: FolderRead) {
            if (read !== request) return
            fun fail(reason: FolderRead.Failure) {
                update(Read.Failed(request.path, reason, request.listing))
            }
            when (result) {
                is FolderRead.Listing -> {
                    if (result.matches(request.path)) {
                        browse = Read.Loaded(result)
                        editor = null
                    } else fail(FolderRead.Failure.InvalidPath)
                }
                FolderRead.Failure.Access -> revoke()
                is FolderRead.Failure -> fail(result)
            }
        }
    }
}
