import SwiftUI

extension ChatAttachmentChips {
  init(
    draft: AttachmentDraftStore, content: AttachmentDraftStore.Content, isDisabled: Bool,
    @ViewBuilder leading: () -> Leading
  ) {
    self.init(
      items: content.items, importingCount: content.importingCount, isDisabled: isDisabled,
      remove: draft.remove, retry: draft.retry, leading: leading)
  }
}
