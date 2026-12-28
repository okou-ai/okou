import SwiftUI

/// A filled primary action or the web's outline button (background fill, gray-400 edge).
/// `isCompact` is for two actions side by side on a card (a connector's Connect and
/// Permissions): 15 pt text, 44 pt tall, one line.
/// `isCapsule` uses a full capsule shape concentric with iOS 26 sheet corners.
struct OkouButtonStyle: ButtonStyle {
  let isPrimary: Bool
  var isCompact = false
  var isCapsule = false
  @Environment(\.isEnabled) private var isEnabled
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  func makeBody(configuration: Configuration) -> some View {
    configuration.label
      .font(isCompact ? .okou(.subheadline).weight(.semibold) : .okou(.body).weight(.semibold))
      .lineLimit(isCompact ? 1 : nil)
      .foregroundStyle(labelColor(role: configuration.role))
      .padding(.horizontal, isCompact ? OkouSpace.md : OkouSpace.xl)
      .padding(.vertical, isCompact ? OkouSpace.sm : OkouSpace.md)
      .frame(
        maxWidth: .infinity,
        minHeight: isCompact ? OkouControl.minimumTarget : OkouControl.largeHeight
      )
      .background {
        buttonFill(fill(pressed: configuration.isPressed))
      }
      .overlay {
        if !isPrimary && configuration.isPressed {
          buttonFill(OkouColor.statePressed)
            .allowsHitTesting(false)
        }
      }
      .overlay {
        if !isPrimary {
          buttonBorder(isCapsule ? OkouColor.border : OkouColor.gray400)
            .allowsHitTesting(false)
        }
      }
      .clipShape(buttonClipShape)
      .contentShape(buttonClipShape)
      .okouHoverEffect(buttonClipShape)
      .opacity(isEnabled ? 1 : 0.5)
      .animation(reduceMotion ? nil : OkouMotion.press, value: configuration.isPressed)
  }

  private var buttonClipShape: AnyShape {
    isCapsule
      ? AnyShape(Capsule())
      : AnyShape(RoundedRectangle(cornerRadius: OkouRadius.control, style: .continuous))
  }

  @ViewBuilder private func buttonFill(_ color: Color) -> some View {
    if isCapsule {
      Capsule().fill(color)
    } else {
      RoundedRectangle(cornerRadius: OkouRadius.control, style: .continuous).fill(color)
    }
  }

  @ViewBuilder private func buttonBorder(_ color: Color) -> some View {
    if isCapsule {
      Capsule().strokeBorder(color, lineWidth: OkouSpace.hairline)
    } else {
      RoundedRectangle(cornerRadius: OkouRadius.control, style: .continuous)
        .strokeBorder(color, lineWidth: OkouSpace.hairline)
    }
  }

  /// A destructive action keeps the outline and turns its label red (Remove, Delete).
  private func labelColor(role: ButtonRole?) -> Color {
    if isPrimary {
      return OkouColor.primaryForeground
    }
    if role == .destructive {
      return OkouColor.destructive
    }
    return OkouColor.foreground
  }

  private func fill(pressed: Bool) -> Color {
    if !isPrimary {
      return isCapsule ? OkouColor.card : OkouColor.background
    }
    if pressed {
      return OkouColor.primaryPressed
    }
    return OkouColor.primary
  }
}

/// The label of a compact button: a 16 pt glyph 6 pt before the title, so two side-by-side
/// actions keep their whole titles (a 20 pt glyph and the system Label gap cut them off).
struct OkouCompactButtonLabel: View {
  let title: LocalizedStringKey
  let icon: String
  let isBusy: Bool

  init(_ title: LocalizedStringKey, icon: String, isBusy: Bool = false) {
    self.title = title
    self.icon = icon
    self.isBusy = isBusy
  }

  var body: some View {
    HStack(spacing: OkouSpace.six) {
      OkouIcon(icon, size: OkouIconSize.inline)
        .opacity(isBusy ? 0 : 1)
        .overlay {
          if isBusy { ProgressView().controlSize(.mini) }
        }
        .accessibilityHidden(true)
      Text(title)
    }
  }
}
