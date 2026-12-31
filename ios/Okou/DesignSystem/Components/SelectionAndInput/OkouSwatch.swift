import SwiftUI

/// One colour theme in a sideways row: a 28 pt dot in a 44 pt target, ringed in amber when
/// chosen. The row's heading names the chosen theme.
struct OkouSwatch: View {
  let name: String
  let color: Color
  let isSelected: Bool
  let action: () -> Void

  var body: some View {
    Button(action: action) {
      Circle()
        .fill(color)
        .overlay { Circle().strokeBorder(OkouColor.border, lineWidth: OkouSpace.hairline) }
        .frame(width: OkouControl.swatch, height: OkouControl.swatch)
        .padding(OkouSpace.three)
        .overlay {
          if isSelected {
            Circle().strokeBorder(OkouColor.primary, lineWidth: OkouSpace.two)
          }
        }
        .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
        .contentShape(Rectangle())
    }
    .okouPlainButtonStyle(.circle)
    .accessibilityLabel(Text(verbatim: name))
    .accessibilityAddTraits(isSelected ? .isSelected : [])
  }
}
