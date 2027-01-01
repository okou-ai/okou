import SwiftUI

extension GeometryProxy {
  // Measure outside the scroll view. Its content doesn't inherit the window's
  // corner insets, and a centered sign-in column may already clear the controls.
  var signInHeaderInset: CGFloat {
    let margin = max(OkouControl.pageInset, (size.width - OkouControl.readableWidth) / 2)
    return max(0, containerCornerInsets.topLeading.width - margin)
  }
}

struct SignInPage<Content: View>: View {
  let webURL: URL
  let alignment: Alignment
  @ViewBuilder let content: () -> Content

  var body: some View {
    GeometryReader { geometry in
      ScrollView {
        VStack(alignment: alignment.horizontal, spacing: OkouSpace.hero) {
          Link(destination: webURL) { OkouWordmark(width: 96) }
            .accessibilityLabel("Okou home")
            .frame(minHeight: OkouControl.minimumTarget)
            .padding(.leading, alignment == .leading ? geometry.signInHeaderInset : 0)
          Spacer(minLength: OkouSpace.xl)
          content()
          Spacer(minLength: OkouSpace.xl)
        }
        .frame(maxWidth: OkouControl.readableWidth, alignment: alignment)
        .padding(OkouControl.pageInset)
        .frame(maxWidth: .infinity, minHeight: geometry.size.height, alignment: .top)
      }
      .scrollBounceBehavior(.basedOnSize)
    }
    .background(OkouColor.background.ignoresSafeArea())
  }
}
