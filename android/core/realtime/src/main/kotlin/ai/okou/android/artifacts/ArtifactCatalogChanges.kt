package ai.okou.android.artifacts

interface ArtifactCatalogChanges {
    val resync: Boolean
    val list: Boolean
    val messageThreads: Set<String>
    val artifactThreads: Set<String>
    val workflowThreads: Set<String>
}
