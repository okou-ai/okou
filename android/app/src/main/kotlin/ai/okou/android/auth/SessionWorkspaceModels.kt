package ai.okou.android.auth

import ai.okou.android.OkouAppModels

/** A metadata retry can keep an authorized workspace even while the entry screen is unavailable. */
internal fun SessionUiState.workspaceModels(): OkouAppModels? {
    if (ready != null) {
        return OkouAppModels(
            identity = ready.identity,
            chats = ready.chats,
            authorizedHistory = ready.history,
            composer = ready.composer,
            actionCards = ready.actionCards,
            updates = ready.updates,
            controls = ready.controls,
            projectExpansion = ready.projectExpansion,
            recovery = ready.recovery,
            sharing = ready.sharing,
            entries = ready.entries,
            defaultModel = ready.settings.defaultModel,
            memberPreferences = ready.preferences,
            forYou = ready.forYou,
            namePresentation = ready.namePresentation,
        )
    }

    return when (val workspace = opening) {
        null -> null
        is OpeningWorkspace.CheckingAccess ->
            OkouAppModels(
                identity = workspace.identity,
                composer = workspace.draftComposer,
                namePresentation = workspace.namePresentation,
            )
        is OpeningWorkspace.Cached ->
            OkouAppModels(
                identity = workspace.identity,
                cachedStartupChats = workspace.chats,
                history = workspace.history,
                composer = workspace.draftComposer,
                cardModelsPending = true,
                projectExpansion = workspace.projectExpansion,
                entries = workspace.entries,
                forYou = workspace.forYou,
                namePresentation = workspace.namePresentation,
            )
        is OpeningWorkspace.Authorized ->
            OkouAppModels(
                identity = workspace.identity,
                chats = workspace.chats,
                authorizedHistory = workspace.history,
                composer = workspace.composer,
                actionCards = workspace.actionCards,
                projectExpansion = workspace.projectExpansion,
                entries = workspace.entries,
                forYou = workspace.forYou,
                namePresentation = workspace.namePresentation,
            )
    }
}
