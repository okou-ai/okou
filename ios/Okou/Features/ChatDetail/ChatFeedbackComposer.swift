import ChatDomain
import SwiftUI

/// Each quoted passage owns its native note editor. Text gaps keep the canonical order.
struct ChatFeedbackComposer: View {
  let state: ComposerDraftStore
  /// The composer's graph value for this render; editor callbacks read the owner directly.
  let presentation: ComposerDraftPresentation
  let inputID: UUID
  @Binding var isFocused: Bool
  let acceptsImages: Bool
  var placeholder = ""
  var followup: String?
  var showsTrailingParagraph = true
  var expanded = false
  var mentionSource: ComposerMentionSource?
  let sendFromKeyboard: (@MainActor () -> Void)?
  @State private var focusedBlock: UUID?
  @State private var contentHeight: CGFloat = 24

  var body: some View {
    let generation = presentation.draft.generation
    let blocks = presentation.editorBlocks
    let appendID = blocks.last(where: { $0.isFeedback || $0.hasParagraph })?.id ?? blocks.last?.id
    ScrollViewReader { scroll in
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.md) {
          ForEach(Array(blocks.enumerated()), id: \.element.id) { order, block in
            if block.isFeedback || !block.content.text.isEmpty
              || block.content.parts.contains(where: { !ChatDraftDocument.isTemplate($0) })
              || (block.id == blocks.last?.id
                && (showsTrailingParagraph || !presentation.draft.document.hasFeedback))
              || focusedBlock == block.id
            {
              VStack(alignment: .leading, spacing: OkouSpace.sm) {
                if let quote = block.quote {
                  HStack(alignment: .top, spacing: OkouSpace.sm) {
                    Text(quote).font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
                      .frame(maxWidth: .infinity, alignment: .leading)
                      .modifier(ForkQuoteViewport())
                      .padding(.leading, OkouSpace.ten)
                      .overlay(alignment: .leading) {
                        Rectangle().fill(OkouColor.borderOnFill).frame(width: 2)
                      }
                    Button {
                      state.removeFeedback(block.id)
                    } label: {
                      OkouToolbarIcon("x").frame(
                        width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
                    }
                    .okouHoverEffect(.circle)
                    .accessibilityLabel("Remove feedback")
                    .accessibilityIdentifier("remove-feedback-\(block.id)")
                  }
                  .accessibilityIdentifier("feedback-quote-\(block.id)")
                }
                ChatComposerTextInput(
                  text: Binding(
                    get: {
                      state.editorBlocks.first(where: { $0.id == block.id })?.content.text ?? ""
                    },
                    set: { state.editBlock(block.id, text: $0) }),
                  isFocused: Binding(
                    get: { (state.focusRequest?.blockID ?? focusedBlock) == block.id },
                    set: { focused in
                      if focused {
                        focusedBlock = block.id
                        isFocused = true
                      } else if focusedBlock == block.id {
                        focusedBlock = nil
                        isFocused = false
                      }
                    }),
                  acceptsImages: acceptsImages,
                  isCurrent: {
                    state.signals.isCurrent(generation: generation, blockID: block.id)
                      && state.attachments.inputID == inputID
                  },
                  pasteImages: state.attachments.importPastedImages,
                  editor: state.editor, editorBlockID: block.id, editorOrder: order,
                  isAppendTarget: block.id == appendID,
                  document: Binding(
                    get: {
                      state.editorBlocks.first(where: { $0.id == block.id })?.content
                        ?? ChatDraftDocument()
                    },
                    set: { state.editBlock(block.id, document: $0) }),
                  searchableRanges: {
                    state.editorBlocks.first(where: { $0.id == block.id })?.searchableRanges ?? []
                  },
                  focusRequested: { state.requestEditorFocus(block.id) },
                  inputReady: { state.voice?.startRequestedInputIfReady() },
                  sendFromKeyboard: sendFromKeyboard,
                  placeholder: block.isFeedback
                    ? String(localized: "Ask or comment on this quote") : placeholder,
                  followup: block.isFeedback ? nil : followup,
                  identifier: block.isFeedback ? "feedback-note-\(block.id)" : "message-input",
                  expanded: expanded || presentation.draft.document.hasFeedback || isFocused,
                  mentionSource: mentionSource
                )
              }
              .id(block.id)
            }
          }
        }
        .onGeometryChange(for: CGFloat.self) {
          $0.size.height
        } action: {
          contentHeight = $0
        }
      }
      .frame(height: min(contentHeight, 280))
      .onChange(of: presentation.draft.focusRequest) { _, id in
        guard let request = id else { return }
        let id = request.blockID
        focusedBlock = id
        isFocused = true
        scroll.scrollTo(id, anchor: .bottom)
        state.consumeFocusRequest(request)
      }
      .onChange(of: presentation.draft.generation) { _, _ in
        focusedBlock = isFocused ? state.editorBlocks.last?.id : nil
      }
      .onAppear {
        if let request = state.focusRequest {
          focusedBlock = request.blockID
          isFocused = true
          state.consumeFocusRequest(request)
        } else if isFocused {
          focusedBlock = blocks.last?.id
        }
      }
    }
  }
}

extension EnvironmentValues {
  @Entry var scrollsForkQuote = false
}

/// A long passage can push the toolbar under the iPad keyboard. Scroll just the quoted
/// text so the remove button and the note stay in place while reading the passage.
private struct ForkQuoteViewport: ViewModifier {
  @Environment(\.scrollsForkQuote) private var scrolls
  @ScaledMetric(relativeTo: .subheadline) private var maximumHeight: CGFloat = 80
  @State private var textHeight = OkouControl.minimumTarget

  func body(content: Content) -> some View {
    if scrolls {
      ScrollView {
        content
          .fixedSize(horizontal: false, vertical: true)
          .onGeometryChange(for: CGFloat.self) {
            ceil($0.size.height)
          } action: {
            textHeight = $0
          }
      }
      .frame(height: min(textHeight, maximumHeight))
      .scrollBounceBehavior(.basedOnSize)
    } else {
      content
    }
  }
}
