import SwiftUI

/// Something that goes with the next message: a file, media thumbnail, voice draft, template, or
/// project target. Every item in the row above the composer shares one 36 pt single-row Liquid
/// Glass shell with an embedded trailing remove button. The row must not clip
/// (`scrollClipDisabled()`), or the glass loses its shadow.
struct OkouAttachmentCard<Content: View>: View {
  var isProblem = false
  @ViewBuilder let content: Content

  var body: some View {
    let shape = RoundedRectangle(cornerRadius: OkouRadius.chip)
    content
      .font(.okou(.footnote).weight(.medium))
      .padding(.leading, OkouSpace.six)
      .padding(.trailing, OkouSpace.xs)
      .frame(minHeight: OkouControl.composerItemHeight)
      .glassEffect(.regular, in: shape)
      .overlay {
        if isProblem {
          ZStack {
            shape.fill(OkouColor.destructive.opacity(0.08))
            shape.strokeBorder(OkouColor.destructive.opacity(0.36), lineWidth: OkouSpace.hairline)
          }
          .allowsHitTesting(false)
        }
      }
  }
}

/// A single-row composer chip label: a 24 pt leading picture or icon beside one truncated line and
/// an optional trailing detail (such as upload percent).
struct OkouComposerItemLabel<Picture: View>: View {
  let title: Text
  var detail: Text?
  var isProblem = false
  var pictureWidth: CGFloat = OkouControl.composerItemThumbnail
  @ViewBuilder let picture: Picture

  var body: some View {
    HStack(spacing: OkouSpace.six) {
      picture
        .frame(width: pictureWidth, height: OkouControl.composerItemThumbnail)
        .clipShape(RoundedRectangle(cornerRadius: OkouRadius.thumbnail))
        .accessibilityHidden(true)
      title
        .font(.okou(.footnote).weight(.medium))
        .foregroundStyle(isProblem ? OkouColor.destructive : OkouColor.foreground)
        .truncationMode(.middle)
        .lineLimit(1)
      if let detail {
        detail
          .font(.okou(.caption).monospacedDigit())
          .foregroundStyle(isProblem ? OkouColor.destructive : OkouColor.mutedForeground)
          .lineLimit(1)
      }
    }
    .frame(minHeight: OkouControl.composerItemHeight)
  }
}

/// A sent card's picture beside its name and one line about it (used by `SentTemplateCard`).
struct OkouAttachmentLabel<Picture: View>: View {
  let title: Text
  let detail: Text
  var isProblem = false
  /// 40 pt for a file or a square picture; 71 pt keeps a 16:9 cover whole.
  var pictureWidth: CGFloat = OkouControl.attachmentPicture
  @ViewBuilder let picture: Picture

  var body: some View {
    HStack(spacing: OkouSpace.sm) {
      picture
        .frame(width: pictureWidth, height: OkouControl.attachmentPicture)
        .clipShape(RoundedRectangle(cornerRadius: OkouRadius.thumbnail))
        .accessibilityHidden(true)
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        title.font(.okou(.subheadline).weight(.medium)).truncationMode(.middle)
        detail.foregroundStyle(isProblem ? OkouColor.destructive : OkouColor.mutedForeground)
      }
      .font(.okou(.footnote))
      .lineLimit(1)
    }
    .frame(minHeight: OkouControl.minimumTarget)
  }
}

/// Embedded trailing remove control inside a 36 pt composer item chip.
struct OkouAttachmentRemoveButton: View {
  let name: String
  var isProblem = false
  var accessibilityLabelOverride: String?
  let action: () -> Void

  var body: some View {
    Button(action: action) {
      OkouIcon("x", size: OkouIconSize.badge)
        .foregroundStyle(isProblem ? OkouColor.destructive : OkouColor.mutedForeground)
        .frame(width: 26, height: OkouControl.composerItemHeight)
        .contentShape(Rectangle().inset(by: -OkouSpace.xs))
    }
    .okouPlainButtonStyle(.circle)
    .accessibilityLabel(accessibilityLabelOverride ?? String(localized: "Remove \(name)"))
  }
}
