// Reduction only. Remove each entry with its corresponding imported read.
export const layoutReads = {
  "chat-page/panel-coordinator.ts": [
    "threadPanelLayoutRootRef$ | pageSignal$ | e3787680680570ef",
    "openThreadMailList$ | pageSignal$ | de83dee732a3762c",
    "openThreadMailDraft$ | pageSignal$ | 09b87bf164ff725f",
    "closeWorkspacePanel$ | pageSignal$ | 4337d159c6fcb4ec",
  ],
  "chat-page/thread-mail-location.ts": [
    "closeThreadMailLocation$ | pageSignal$ | 4337d159c6fcb4ec",
  ],
  "chat-page/thread-panel.ts": [
    "createThreadPanelSignals/publishTarget$ | pageSignal$ | 06f05ec5f8b58f49",
    "createThreadPanelSignals/dismiss$ | pageSignal$ | 683ec288e9ed3b66",
    "createThreadPanelSignals/toggleFullscreen$ | pageSignal$ | 06f05ec5f8b58f49",
  ],
  "chat-page/workspace-panel-layout.ts": [
    "workspacePanelResizeHandleRef$/ownerSignal | pageSignal$ | 8a040a94dd73c5ac",
    "workspacePanelResizeHandleRef$ | pageSignal$ | d021a00cae437478",
    "workspacePanelResizeHandleRef$/signal | pageSignal$ | 7929c0175a3b7bb0",
  ],
  "okou-page/unified-chat-workspace.ts": [
    "setStoredChatListHidden$ | pageSignal$ | 4045c354bf58a7bf",
    "setLiveChatListWidth$ | pageSignal$ | 7265bedd5f8e26fb",
    "chatListResizeHandleRef$/ownerSignal | pageSignal$ | 8a040a94dd73c5ac",
    "chatListResizeHandleRef$ | pageSignal$ | 3f0a2fc02d2c89f3",
    "chatListResizeHandleRef$/signal | pageSignal$ | 7929c0175a3b7bb0",
  ],
};
