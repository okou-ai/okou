import SwiftUI

/// Reserve the whole stack before thumbnails arrive. Only the front three tiles are mounted.
struct OkouImageStack<Tile: View>: View {
  let count: Int
  @ViewBuilder let tile: (Int) -> Tile

  var body: some View {
    ZStack(alignment: .bottomLeading) {
      ForEach((0..<min(count, 3)).reversed(), id: \.self) { index in
        tile(index)
          .background(OkouColor.background, in: RoundedRectangle(cornerRadius: OkouRadius.chat))
          .overlay(alignment: .bottomTrailing) {
            if index == 0 {
              HStack(spacing: OkouSpace.xs) {
                OkouIcon("layers", size: OkouIconSize.accessory)
                Text(count, format: .number).font(.okou(.caption).weight(.semibold))
              }
              .foregroundStyle(OkouMediaColor.foreground)
              .padding(.horizontal, OkouSpace.sm)
              .padding(.vertical, OkouSpace.xs)
              .background(OkouMediaColor.scrim.opacity(0.75), in: Capsule())
              .padding(OkouSpace.sm)
            }
          }
          .padding([.leading, .bottom], CGFloat(index) * OkouSpace.six)
      }
    }
    .accessibilityElement(children: .ignore)
  }
}
