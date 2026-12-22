import CCStateSwiftUI
import SwiftUI

/// The extension supplies its draft and completion; the home and composer are shared UI.
struct ShareChatView: View {
  let draft: ShareChatStore
  let cancel: () -> Void
  let finish: () -> Void
  @ResolvedValue private var content: ShareChatStore.Content?
  @State private var isFocused = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  init(draft: ShareChatStore, cancel: @escaping () -> Void, finish: @escaping () -> Void) {
    self.draft = draft
    self.cancel = cancel
    self.finish = finish
    _content = ResolvedValue(draft.value)
  }

  var body: some View {
    let current = content ?? draft.initialContent
    NavigationStack {
      NewChatHome(greeting: NewChatTagline.text(index: 0, name: nil)) {
        draft.editor.dismissKeyboard()
      } composer: {
        composer(current)
          .frame(maxWidth: OkouControl.readableWidth)
          .frame(maxWidth: .infinity)
      }
      .background(OkouColor.background)
      .navigationTitle("New chat")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button("Cancel", action: cancel).disabled(!current.canCancel)
        }
        ToolbarItem(placement: .topBarTrailing) { OkouWordmark(width: 60) }
      }
      .interactiveDismissDisabled(!current.canCancel)
      .task { isFocused = true }
    }
    .tint(OkouColor.foreground)
  }

  private func composer(_ current: ShareChatStore.Content) -> some View {
    let expanded = isFocused || !current.text.isEmpty
    return ChatComposerLayout(isExpanded: isFocused) {
      ChatAttachmentChips(
        items: current.files, importingCount: current.importingCount,
        isDisabled: !current.canEdit, remove: draft.remove)
      if let error = current.error {
        OkouBanner(Text(verbatim: error), icon: "circle-alert", tone: .problem)
      }
    } input: {
      OkouComposerSurface(isExpanded: expanded) {
        ChatComposerTextInput(
          text: Binding(get: { draft.snapshot.text }, set: { draft.edit($0) }),
          isFocused: $isFocused,
          acceptsImages: current.canEdit,
          isCurrent: { draft.snapshot.canEdit },
          pasteImages: draft.importImages,
          editor: draft.editor,
          document: Binding(get: { draft.snapshot.document }, set: { draft.edit($0) }),
          startsAtEnd: true,
          placeholder: String(localized: "What can I help with?"), expanded: isFocused
        )
        .disabled(!current.canEdit)
      } leading: {
        EmptyView()
      } trailing: {
        ChatComposerPrimaryAction(
          showsAcceptFollowup: false, showsProgress: current.delivery == .sending,
          showsStop: false, hasContent: current.hasContent,
          canPerformPrimaryAction: current.canSend,
          actionSize: OkouControl.minimumTarget, reduceMotion: reduceMotion, accept: {},
          performPrimary: {
            Task {
              if await draft.send(), !Task.isCancelled { finish() }
            }
          })
      }
    }
    .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: isFocused)
  }
}

struct SharePreparationView: View {
  var error: String?
  let cancel: () -> Void

  var body: some View {
    NavigationStack {
      Group {
        if let error {
          Text(verbatim: error).font(.okou(.body)).foregroundStyle(OkouColor.destructive)
        } else {
          ProgressView("Loading Okou…").font(.okou(.body))
        }
      }
      .padding(OkouControl.pageInset)
      .frame(maxWidth: .infinity, maxHeight: .infinity)
      .background(OkouColor.background)
      .navigationTitle("New chat")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: cancel) }
      }
    }
    .tint(OkouColor.foreground)
  }
}
