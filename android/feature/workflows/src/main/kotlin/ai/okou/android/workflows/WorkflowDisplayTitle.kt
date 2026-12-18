package ai.okou.android.workflows

fun workflowDisplayTitle(name: String, displayName: String?): String =
    displayName?.takeIf(String::isNotBlank) ?: name
