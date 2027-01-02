import SwiftUI

/// Native status semantics have no matching Web semantic token yet.
/// Keep them centralized rather than inventing a second brand palette.
enum OkouStatusColor {
  /// The system green as Increase Contrast draws it: a deep green (#248A3D) in light mode,
  /// where the standard one reads as fluorescent and fails as text, and the usual green on dark.
  static let success = Color(
    uiColor: UIColor { traits in
      UIColor.systemGreen.resolvedColor(
        with: traits.modifyingTraits { $0.accessibilityContrast = .high })
    })
  static let warning = Color(uiColor: .systemOrange)
  /// Tailwind `sky-600` (#0084D1), which Web's `RunningIndicator` uses in both appearances.
  /// It is a palette stop, not an exported role, so it lives here until Web publishes one.
  static let running = Color(.sRGB, red: 0.0, green: 0.518, blue: 0.820)
}

/// System-owned grouped list colours, used where native List/Form rows keep their own fill.
enum OkouGroupedColor {
  /// The neutral background behind grouped rows in sheets. The product grey ramp is warm
  /// and read as pink behind the system's white rows.
  static let background = Color(uiColor: .systemGroupedBackground)
}

/// Media controls must retain contrast over arbitrary imagery in both appearances.
enum OkouMediaColor {
  static let voiceProgress = Color(uiColor: .systemPurple)
  static let foreground = Color.white
  static let scrim = Color.black
  /// The scrim inside an open pick mark, so its white ring reads on a white photo.
  static let markScrimOpacity = 0.2
}

extension OkouColor {
  /// Placeholder text and the hint glyph beside it (the composer's "Message Okou", the sidebar's
  /// "Search chats"): gray-600, lighter than supporting text, so a hint never reads as content.
  static let placeholder = gray600
  /// A grouped row's current value at its trailing edge (a picker's value and chevron, a value
  /// row's "On" or "English"): gray-700, a clear step lighter than the row's `foreground`
  /// label and than supporting text, as Settings draws its secondary label, yet still AA
  /// contrast on white — unlike gray-600, the placeholder grey, which a value must not look like.
  static let trailingValue = gray700
  /// A chat row's quiet marks (the status column's chat glyph, the draft pencil, a section's
  /// fold chevron): gray-500, so the marks sit well behind the titles as the web's faded sidebar
  /// glyphs (35–70 % opacity) do. That is under 3:1 on the sidebar, so a mark never carries
  /// meaning alone: the draft pencil has its VoiceOver label and the fold its heading's value.
  static let quietMark = gray500
  /// Translucent fill for inline references in both the composer and sent user bubbles:
  /// `state-selected-hover` in light so the chip clears the `gray-200` user bubble, and
  /// `state-selected` in dark so it clears every dark surface without blending into `gray-200`.
  static let inlineReferenceBackground = Color(
    uiColor: UIColor { traits in
      let color =
        traits.userInterfaceStyle == .dark ? OkouColor.stateSelected : OkouColor.stateSelectedHover
      return UIColor(color).resolvedColor(with: traits)
    })
}

/// Swipe-action fills. The system always draws a swipe action's icon in white, so a fill must
/// carry a white glyph in both appearances, and it says what kind of change it is: a quiet dark
/// neutral for moving a chat (Archive, Unarchive), the unread dot's sky blue for read state and
/// the system's own destructive red for Delete, as Messages draws it. Web `destructive` turns
/// light coral in dark appearance, where a white glyph would not read. Amber stays for a
/// primary commit and orange for warnings.
enum OkouSwipeTint {
  static let neutral = OkouColor.brandDarkGray
  static let readState = OkouStatusColor.running
  static let destructive = Color(uiColor: .systemRed)
}
