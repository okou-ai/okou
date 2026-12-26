import SwiftUI
import UIKit

extension View {
  /// Apply the effect to each button, including when a whole bar inherits the style.
  @ViewBuilder func okouPlainButtonStyle(
    _ shape: some Shape = RoundedRectangle(cornerRadius: OkouRadius.control)
  ) -> some View {
    if UIDevice.current.userInterfaceIdiom == .pad {
      buttonStyle(OkouPointerButtonStyle(shape: shape))
    } else {
      buttonStyle(.plain)
    }
  }

  /// For controls with their own style, use the finished label's outline. Keep hit testing
  /// and the pressed, selected and keyboard focus states independent of the pointer.
  func okouHoverEffect(
    _ shape: some Shape = RoundedRectangle(cornerRadius: OkouRadius.control)
  ) -> some View {
    modifier(OkouPointerHighlight(shape: shape))
  }
}

private struct OkouPointerButtonStyle<Outline: Shape>: PrimitiveButtonStyle {
  let shape: Outline

  func makeBody(configuration: Configuration) -> some View {
    PlainButtonStyle().makeBody(configuration: configuration)
      .okouHoverEffect(shape)
  }
}

private struct OkouPointerHighlight<Outline: Shape>: ViewModifier {
  let shape: Outline
  @Environment(\.isEnabled) private var isEnabled

  func body(content: Content) -> some View {
    if UIDevice.current.userInterfaceIdiom == .pad {
      content
        .contentShape(.hoverEffect, shape)
        .hoverEffect(.highlight, isEnabled: isEnabled)
    } else {
      content
    }
  }
}

extension UIButton {
  func enableOkouPointerInteraction() {
    if UIDevice.current.userInterfaceIdiom == .pad {
      isPointerInteractionEnabled = true
    }
  }
}
