// Reduction only. Remove each entry with its corresponding imported read.
export const chatReads = {
  "chat-database/realtime.ts": [
    "startThreadListSync$/signal | rootSignal$ | 7761aedc16026f9e",
  ],
  // Keyboard navigation may leave the page. The caller must supply its owner.
  "chat-page/chat-keyboard.ts": [
    "setChatKeyboardScrollRoot$/navigateAdjacentChatThread | rootSignal$ | c86ad07877210fb3",
  ],
  // onRef removal refreshes the remaining sidebar after its element aborts.
  "chat-page/chat-list-layout.ts": [
    "refreshSidebarChatThreadLayoutOnRef$/rootSignal | rootSignal$ | d163f47a32384c5c",
  ],
  "chat-page/chat-list-navigation.ts": [
    "navigateChatList$ | rootSignal$ | 26ebb3d8d9d22cff",
  ],
  "chat-page/chat-thread-archive.ts": [
    "setChatThreadArchivedWithFeedback$/action/onClick | rootSignal$ | 2efa3f752e8118f3",
  ],
  "chat-page/chat-thread-event-sourcing.ts": [
    "initialChatThreadEventCacheHydrationDeferred$ | rootSignal$ | bfa1133fc7d9b659",
    "initialChatThreadEventCanonicalReadyDeferred$ | rootSignal$ | bfa1133fc7d9b659",
    "createThreadMetaLookup/canonicalEventStreamReady | rootSignal$ | 74dfb3e8bdad4e23",
  ],
  "chat-page/chat-thread-fork.ts": [
    "forkChatThread$/currentPage | pageSignal$ | af56f4c3f38208f3",
    "forkChatThread$ | rootSignal$ | 11a515b2e3471dae",
  ],
  "chat-page/chat-thread-indicators.ts": [
    "startChatThreadIndicatorsRefresh$/signal | rootSignal$ | 7761aedc16026f9e",
  ],
  "chat-page/chat-thread-mute.ts": [
    "setChatThreadMutedWithFeedback$/action/onClick | rootSignal$ | 1ba7681af3092f4a",
  ],
  // An unmounted input loses blur. Commit after disconnection, outside the ref.
  "chat-page/sidebar-chat-thread-item.ts": [
    "createInlineRenameSignals/inlineRenameInputRef$/rootSignal | rootSignal$ | d163f47a32384c5c",
  ],
  "chat-page/thread-mail.ts": [
    "createMailBulkConfirmCommand/confirm$/signal | rootSignal$ | 7761aedc16026f9e",
  ],
};
