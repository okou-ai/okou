import ChatData
import ChatDomain
import SwiftUI

/// The template the next message follows, in the row with its files. Tapping it opens the
/// template; a template that no longer exists says so and has nothing to open.
struct ComposerTemplateCard: View {
  let source: ComposerTemplateSource
  let part: MessageJSON
  let isDisabled: Bool
  /// Missing where the template can only be read or removed.
  let open: (() -> Void)?
  let remove: () -> Void
  let availabilityChanged: (Bool) -> Void

  var body: some View {
    ComposerTemplateReader(source) { catalog in
      let unavailable = catalog.isUnavailable(part)
      let template = catalog.template(for: part)
      let name = template?.title ?? part.templateTitle
      OkouAttachmentCard(isProblem: unavailable) {
        HStack(spacing: OkouSpace.xs) {
          let label = ComposerTemplateLabel(
            part: part, template: template, isLoading: catalog.isLoading,
            isUnavailable: unavailable
          )
          .frame(maxWidth: OkouControl.composerItemMaxWidth, alignment: .leading)
          if let open, template?.mode != nil {
            Button(action: open) { label.contentShape(Rectangle()) }
              .okouPlainButtonStyle()
              .accessibilityHint(Text("Opens the template", tableName: "Templates"))
          } else {
            label
          }
          OkouAttachmentRemoveButton(name: name, isProblem: unavailable, action: remove)
            .disabled(isDisabled)
        }
      }
      .accessibilityElement(children: .contain)
      .accessibilityIdentifier("composer-template")
      .onChange(of: unavailable, initial: true) { _, value in availabilityChanged(!value) }
    }
  }
}

/// The template a sent message followed, over its text. The name comes from the message, so the
/// card reads the same when the template has since changed or gone.
struct SentTemplateCard: View {
  let part: MessageJSON
  @Environment(\.composerTemplates) private var source

  var body: some View {
    Group {
      if let source {
        ComposerTemplateReader(source) { catalog in
          TemplateLabel(
            part: part, template: catalog.template(for: part), isLoading: catalog.isLoading)
        }
      } else {
        TemplateLabel(part: part, template: nil, isLoading: false)
      }
    }
    .padding(OkouSpace.ten)
    .modifier(OkouSurfaceStyle(radius: OkouRadius.control))
    .accessibilityElement(children: .combine)
    .accessibilityIdentifier("sent-template")
  }
}

private struct ComposerTemplateLabel: View {
  let part: MessageJSON
  let template: ChatTemplate?
  let isLoading: Bool
  var isUnavailable = false

  private var cover: URL? { template?.selectedTheme(for: part)?.cover ?? template?.cover }

  var body: some View {
    let square = template.map { $0.coverAspect <= 1 } ?? !part.hasWideCover
    let title =
      isUnavailable
      ? Text("No longer available")
      : Text(verbatim: template?.title ?? part.templateTitle)
    OkouComposerItemLabel(
      title: title,
      isProblem: isUnavailable,
      pictureWidth: square
        ? OkouControl.composerItemThumbnail : OkouControl.composerItemWideCoverWidth
    ) {
      if isUnavailable {
        OkouIcon("circle-alert", size: OkouIconSize.badge)
          .foregroundStyle(OkouColor.destructive)
      } else {
        TemplateArtwork(
          url: cover, icon: template?.symbol ?? "layout-grid",
          isPrivate: template?.isWorkspace == true
        ) { state in
          OkouCover(
            state: template == nil && isLoading ? .loading : state,
            aspect: square ? 1 : OkouControl.coverAspect, radius: OkouRadius.thumbnail)
        }
      }
    }
  }
}

private struct TemplateLabel: View {
  @Environment(\.workflowAsSkills) private var asSkills
  let part: MessageJSON
  let template: ChatTemplate?
  let isLoading: Bool
  var isUnavailable = false

  private var detail: Text {
    if isUnavailable { return Text("No longer available") }
    return template.map { Text(verbatim: $0.detail(for: part, asSkills: asSkills)) }
      ?? Text("Template", tableName: "Templates")
  }

  private var cover: URL? { template?.selectedTheme(for: part)?.cover ?? template?.cover }

  var body: some View {
    let square = template.map { $0.coverAspect <= 1 } ?? !part.hasWideCover
    OkouAttachmentLabel(
      title: Text(verbatim: template?.title ?? part.templateTitle), detail: detail,
      isProblem: isUnavailable,
      pictureWidth: square ? OkouControl.attachmentPicture : OkouControl.attachmentCoverWidth
    ) {
      TemplateArtwork(
        url: cover, icon: template?.symbol ?? "layout-grid",
        isPrivate: template?.isWorkspace == true
      ) { state in
        OkouCover(
          state: template == nil && isLoading ? .loading : state,
          aspect: square ? 1 : OkouControl.coverAspect, radius: OkouRadius.thumbnail)
      }
    }
  }
}

extension MessageJSON {
  fileprivate var templateTitle: String {
    self["titleSnapshot"]?.string ?? String(localized: "Template", table: "Templates")
  }

  /// A built-in deck or website keeps its width before the catalogue arrives.
  fileprivate var hasWideCover: Bool {
    ["presentation", "website"].contains(self["template"]?["type"]?.string ?? "")
  }
}
