import SwiftUI

struct ForYouLetter: View {
  let text: String
  @Environment(\.dynamicTypeSize) private var typeSize

  var body: some View {
    GeometryReader { room in
      let compact = room.size.height < 260 || typeSize.isAccessibilitySize
      let fold: CGFloat = compact ? 36 : 84
      let paper = RoundedRectangle(cornerRadius: OkouRadius.card, style: .continuous)
      VStack(alignment: .leading, spacing: OkouSpace.md) {
        if !compact { heading }
        ScrollView {
          VStack(alignment: .leading, spacing: OkouSpace.md) {
            if compact { heading }
            Text(verbatim: text)
              .font(.okou(.body))
              .lineSpacing(OkouSpace.two)
              .fixedSize(horizontal: false, vertical: true)
              .accessibilityIdentifier("for-you-letter-body")
          }
          .frame(maxWidth: .infinity, alignment: .leading)
        }
      }
      .foregroundStyle(OkouColor.foreground)
      .padding(.horizontal, OkouSpace.lg)
      .padding(.top, compact ? OkouSpace.sm : OkouSpace.lg)
      .padding(.bottom, fold * 0.7)
      .background(OkouColor.card, in: paper)
      .overlay { paper.strokeBorder(OkouColor.border, lineWidth: OkouSpace.hairline) }
      .padding(.horizontal, OkouSpace.sm)
      .padding(.bottom, fold * 0.3)
      .overlay(alignment: .bottom) {
        LetterFold().frame(height: fold).allowsHitTesting(false).accessibilityHidden(true)
      }
    }
  }

  private var heading: some View {
    HStack(spacing: OkouSpace.sm) {
      Text("How Okou sees you")
        .font(.okou(.body).weight(.semibold))
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityAddTraits(.isHeader)
      if !typeSize.isAccessibilitySize {
        LetterStamp().accessibilityHidden(true)
      }
    }
  }
}

private struct LetterStamp: View {
  var body: some View {
    Image("ForYouStamp").resizable().scaledToFit()
      .frame(width: 46, height: 34)
      .background(OkouBrand.color(0xFFF4DF))
      .padding(OkouSpace.xs)
      .background(OkouBrand.color(0xFFDAA1))
      .overlay {
        Rectangle().stroke(OkouColor.card, style: StrokeStyle(lineWidth: 3, dash: [2, 4]))
      }
      .rotationEffect(.degrees(7))
      .overlay(alignment: .leading) {
        Canvas { context, _ in
          var waves = Path()
          for y in stride(from: CGFloat(2), through: 17, by: 5) {
            waves.move(to: CGPoint(x: 0, y: y))
            for x in [CGFloat(0), 20] {
              waves.addCurve(
                to: CGPoint(x: x + 20, y: y),
                control1: CGPoint(x: x + 8, y: y - 6),
                control2: CGPoint(x: x + 12, y: y + 6))
            }
          }
          context.stroke(waves, with: .color(OkouColor.mutedForeground.opacity(0.6)), lineWidth: 1)
        }
        .frame(width: 40, height: 20).offset(x: -30, y: 4)
      }
      .padding(.leading, 30)
  }
}

private struct LetterFold: View {
  @Environment(\.colorScheme) private var scheme

  var body: some View {
    let night = scheme == .dark
    GeometryReader { frame in
      Canvas { context, size in
        context.scaleBy(x: size.width / 500, y: size.height / 100)
        var sides = Path()
        sides.addLines([
          CGPoint(x: 0, y: 0),
          CGPoint(x: 250, y: 56), CGPoint(x: 500, y: 0),
          CGPoint(x: 500, y: 100), CGPoint(x: 0, y: 100)
        ])
        sides.closeSubpath()
        context.fill(sides, with: .color(OkouBrand.color(night ? 0x91622B : 0xFFD498)))
        var front = Path()
        front.addLines([
          CGPoint(x: 0, y: 100),
          CGPoint(x: 169, y: 38), CGPoint(x: 250, y: 56),
          CGPoint(x: 331, y: 38), CGPoint(x: 500, y: 100)
        ])
        context.fill(front, with: .color(OkouBrand.color(night ? 0xAF7636 : 0xFFEAC9)))
      }
      .clipShape(
        UnevenRoundedRectangle(
          bottomLeadingRadius: OkouRadius.card,
          bottomTrailingRadius: OkouRadius.card)
      )
      .overlay(alignment: .bottom) {
        Image(OkouBrand.symbol).renderingMode(.template).resizable().scaledToFit()
          .foregroundStyle(OkouBrand.color(night ? 0xFFE0AF : 0xAE711D))
          .frame(height: frame.size.height * 0.3).padding(.bottom, frame.size.height * 0.07)
      }
    }
  }
}
