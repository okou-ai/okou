import SwiftUI

/// Something that goes with the next message: a file, or the template it follows. Every card in
/// the row above the composer has the same glass, corner and two lines of text; its picture
/// is 40 pt tall. The row must not clip (`scrollClipDisabled()`), or the glass loses its shadow.
struct OkouAttachmentCard<Content: View>: View {
  @ViewBuilder let content: Content

  var body: some View {
    content
      .font(.okou(.caption2))
      .padding(OkouSpace.ten)
      .glassEffect(.regular, in: RoundedRectangle(cornerRadius: OkouRadius.control))
  }
}

/// A card's picture beside its name and one line about it.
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

/// Takes the card's file or template out of the message.
struct OkouAttachmentRemoveButton: View {
  let name: String
  let action: () -> Void

  var body: some View {
    Button(action: action) {
      OkouToolbarIcon("circle-x").foregroundStyle(OkouColor.mutedForeground)
        .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
    }
    .okouPlainButtonStyle(.circle)
    // The target already keeps the mark clear of the card's edge.
    .padding(.trailing, -OkouSpace.ten)
    .accessibilityLabel("Remove \(name)")
  }
}
