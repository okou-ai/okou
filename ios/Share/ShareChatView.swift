import CCStateSwiftUI
import QuickLook
import SwiftUI

struct ShareChatView: View {
  let draft: ShareChatStore
  let cancel: () -> Void
  let commitEditing: () -> Void
  let finish: () -> Void
  @ResolvedValue private var content: ShareChatStore.Content?
  @State private var preview: URL?
  @FocusState private var isFocused: Bool

  init(
    draft: ShareChatStore, cancel: @escaping () -> Void,
    commitEditing: @escaping () -> Void, finish: @escaping () -> Void
  ) {
    self.draft = draft
    self.cancel = cancel
    self.commitEditing = commitEditing
    self.finish = finish
    _content = ResolvedValue(draft.value)
  }

  var body: some View {
    let current = content ?? draft.initialContent
    NavigationStack {
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.sm) {
          ForEach(current.files) { file in attachment(file, content: current) }
        }
        .padding(OkouControl.pageInset)
        .frame(maxWidth: OkouControl.readableWidth)
        .frame(maxWidth: .infinity)
      }
      .background(OkouColor.background)
      .safeAreaInset(edge: .bottom, spacing: 0) {
        VStack(alignment: .leading, spacing: OkouSpace.md) {
          if let error = current.error {
            Text(verbatim: error)
              .font(.okou(.subheadline))
              .foregroundStyle(OkouColor.destructive)
              .accessibilityAddTraits(.updatesFrequently)
          }
          composer(current)
        }
        .padding(OkouControl.pageInset)
        .frame(maxWidth: OkouControl.readableWidth)
        .frame(maxWidth: .infinity)
      }
      .navigationTitle("New chat")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button("Cancel", action: cancel).disabled(current.delivery == .sending)
        }
        ToolbarItem(placement: .topBarTrailing) { OkouWordmark(width: 60) }
      }
      .quickLookPreview($preview)
      .interactiveDismissDisabled(current.delivery == .sending)
      .task { isFocused = true }
    }
    .tint(OkouColor.foreground)
  }

  private func composer(_ content: ShareChatStore.Content) -> some View {
    OkouComposerSurface(isExpanded: true) {
      TextField(
        "Message Okou…", text: Binding(get: { content.text }, set: draft.edit), axis: .vertical
      )
      .font(.okou(.body))
      .lineLimit(3...8)
      .focused($isFocused)
      .disabled(!content.canEdit)
      .accessibilityLabel("Message")
    } leading: {
      EmptyView()
    } trailing: {
      Button {
        commitEditing()
        isFocused = false
        Task {
          if await draft.send(), !Task.isCancelled { finish() }
        }
      } label: {
        Group {
          if content.delivery == .sending {
            ProgressView().tint(OkouColor.primaryForeground)
          } else {
            OkouToolbarIcon("arrow-up")
          }
        }
        .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
        .foregroundStyle(OkouColor.primaryForeground)
        .background(OkouColor.primary, in: Circle())
        .opacity(content.canSend || content.delivery == .sending ? 1 : 0.5)
      }
      .buttonStyle(.plain)
      .disabled(!content.canSend)
      .accessibilityLabel(content.delivery == .failed ? Text("Retry send") : Text("Send"))
    }
  }

  private func attachment(
    _ file: ShareAttachmentSelection.File, content: ShareChatStore.Content
  ) -> some View {
    HStack(spacing: OkouSpace.md) {
      Button {
        preview = file.url
      } label: {
        HStack(spacing: OkouSpace.md) {
          OkouIcon(file.contentType.hasPrefix("image/") ? "image" : "file")
            .foregroundStyle(OkouColor.mutedForeground)
          VStack(alignment: .leading, spacing: OkouSpace.xs) {
            Text(verbatim: file.filename).font(.okou(.body)).lineLimit(2)
            Text(ByteCountFormatter.string(fromByteCount: Int64(file.size), countStyle: .file))
              .font(.okou(.subheadline))
              .foregroundStyle(OkouColor.mutedForeground)
          }
          .frame(maxWidth: .infinity, alignment: .leading)
        }
        .contentShape(Rectangle())
      }
      .buttonStyle(.plain)
      .accessibilityLabel("Preview \(file.filename)")
      Button {
        draft.remove(file.id)
      } label: {
        OkouToolbarIcon("circle-x")
          .foregroundStyle(OkouColor.mutedForeground)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
      }
      .buttonStyle(.plain)
      .disabled(!content.canEdit)
      .accessibilityLabel("Remove \(file.filename)")
    }
    .padding(OkouSpace.md)
    .background(OkouColor.card, in: RoundedRectangle(cornerRadius: OkouRadius.control))
    .overlay {
      RoundedRectangle(cornerRadius: OkouRadius.control)
        .strokeBorder(OkouColor.border, lineWidth: OkouSpace.hairline)
    }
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
          ProgressView("Preparing attachments…").font(.okou(.body))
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
