import SwiftUI

/// A catalog item chosen by its look (a template): the cover over its name. The cover's edge is
/// a hairline until it is chosen, then a 2 pt amber frame with the check mark a picked photo
/// has. The frame is drawn inside the cover, so choosing never moves the tiles around it.
struct OkouCoverTile: View {
  let title: String
  let cover: OkouPreviewState
  let aspect: CGFloat
  var isSelected = false

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.six) {
      OkouCover(state: cover, aspect: aspect, isSelected: isSelected)
      Text(verbatim: title)
        .font(.okou(.footnote).weight(.medium))
        .foregroundStyle(OkouColor.foreground)
        .lineLimit(1)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
    .contentShape(Rectangle())
  }
}

/// A cover or a page at one proportion, so nothing moves when its picture arrives.
struct OkouCover: View {
  let state: OkouPreviewState
  let aspect: CGFloat
  var isSelected = false
  var radius: CGFloat = OkouRadius.control
  /// A page running from one side of the screen to the other: whole, square and without an
  /// edge of its own. A cover fills its frame from the top.
  var isEdgeToEdge = false

  var body: some View {
    let shape = RoundedRectangle(cornerRadius: isEdgeToEdge ? 0 : radius, style: .continuous)
    OkouColor.stateHover
      .aspectRatio(aspect, contentMode: .fit)
      .overlay(alignment: .top) { picture }
      .clipShape(shape)
      .overlay {
        if !isEdgeToEdge {
          shape.strokeBorder(
            isSelected ? OkouColor.primary : OkouColor.border,
            lineWidth: isSelected ? OkouSpace.two : OkouSpace.hairline)
        }
      }
      .overlay(alignment: .topTrailing) {
        if isSelected { OkouSelectionMark(isSelected: true).padding(OkouSpace.sm) }
      }
  }

  @ViewBuilder
  private var picture: some View {
    switch state {
    case .loading:
      OkouPictureLoading()
    case .image(let image):
      if isEdgeToEdge {
        Image(uiImage: image).resizable().scaledToFit()
          .frame(maxWidth: .infinity, maxHeight: .infinity)
      } else {
        Image(uiImage: image).resizable().scaledToFill()
      }
    case .placeholder(let icon):
      OkouIcon(icon, size: OkouIconSize.large)
        .foregroundStyle(OkouColor.mutedForeground)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
  }
}
