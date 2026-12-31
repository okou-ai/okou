package ai.okou.android.chat

internal fun conversationAttachmentPickerAction(
    hasComposer: Boolean,
    confirmedTarget: ComposerTarget?,
    draftKey: String?,
    sharing: Boolean,
    attachmentPicker: ChatAttachmentPicker?,
    onLaunch: () -> Unit = {},
): (() -> Unit)? {
    if (
        !hasComposer ||
            confirmedTarget == null ||
            draftKey == null ||
            sharing ||
            attachmentPicker == null ||
            attachmentPicker.active
    ) {
        return null
    }
    return {
        onLaunch()
        attachmentPicker.pick(false, draftKey, confirmedTarget.key, null)
    }
}
