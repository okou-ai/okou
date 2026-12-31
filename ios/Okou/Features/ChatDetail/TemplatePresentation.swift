import ChatData
import ChatDomain
import SwiftUI

extension ChatCreationOptions.Mode {
  var label: LocalizedStringResource {
    switch self {
    case .presentation: "Slides"
    case .website: "Website"
    case .image: "Image"
    case .document: "Document"
    }
  }

  var symbol: String {
    switch self {
    case .presentation: "presentation"
    case .website: "globe"
    case .image: "image"
    case .document: "file-text"
    }
  }

  var placeholder: String {
    switch self {
    case .presentation: String(localized: "What’s the deck about?", table: "Templates")
    case .website: String(localized: "What’s the site for?", table: "Templates")
    case .image: String(localized: "What should I draw?", table: "Templates")
    case .document: String(localized: "What’s the document about?", table: "Templates")
    }
  }

  var trayTitle: LocalizedStringResource {
    switch self {
    case .presentation: LocalizedStringResource("Presentation templates", table: "Templates")
    case .website: LocalizedStringResource("Website templates", table: "Templates")
    case .image: LocalizedStringResource("Image styles", table: "Templates")
    case .document: LocalizedStringResource("Document templates", table: "Templates")
    }
  }

  var libraryTitle: LocalizedStringResource {
    switch self {
    case .presentation: LocalizedStringResource("All slides", table: "Templates")
    case .website: LocalizedStringResource("All websites", table: "Templates")
    case .image: LocalizedStringResource("All images", table: "Templates")
    case .document: LocalizedStringResource("All documents", table: "Templates")
    }
  }

  var settingsTitle: LocalizedStringResource {
    switch self {
    case .presentation: LocalizedStringResource("Slides settings", table: "Templates")
    case .website: LocalizedStringResource("Website settings", table: "Templates")
    case .image: LocalizedStringResource("Image settings", table: "Templates")
    case .document: LocalizedStringResource("Document settings", table: "Templates")
    }
  }

  var removeTitle: LocalizedStringResource {
    switch self {
    case .presentation: LocalizedStringResource("Remove Slides", table: "Templates")
    case .website: LocalizedStringResource("Remove Website", table: "Templates")
    case .image: LocalizedStringResource("Remove Image", table: "Templates")
    case .document: LocalizedStringResource("Remove Document", table: "Templates")
    }
  }

  var coverAspect: CGFloat {
    switch self {
    case .presentation, .website: OkouControl.coverAspect
    case .image: 1
    case .document: OkouControl.pageAspect
    }
  }
}

extension ChatTemplate {
  /// The task that uses this template. A workflow template names an automation, not a result.
  var mode: ChatCreationOptions.Mode? {
    switch kind {
    case .presentation: .presentation
    case .website: .website
    case .illustration: .image
    case .document: .document
    case .workflow: nil
    }
  }

  var symbol: String { mode?.symbol ?? "workflow" }
  var coverAspect: CGFloat { mode?.coverAspect ?? 1 }

  /// The one line under the name: the deck's colour theme, or what kind of template it is.
  func detail(for part: MessageJSON, asSkills: Bool) -> String {
    switch kind {
    case .presentation:
      guard let theme = selectedTheme(for: part) ?? themes.first else {
        return String(localized: "Presentation template", table: "Templates")
      }
      return String(localized: "Template · \(theme.displayName)", table: "Templates")
    case .website: return String(localized: "Website template", table: "Templates")
    case .illustration: return String(localized: "Image style", table: "Templates")
    case .document: return String(localized: "Document template", table: "Templates")
    case .workflow:
      return asSkills
        ? String(localized: "Skill template", table: "ComposerSkills")
        : String(localized: "Workflow template", table: "Templates")
    }
  }
}

// Names and leading accents from the web composer's PRESENTATION_TEMPLATE_THEME_OPTIONS.
// The catalog decides which themes a deck has.
extension ChatTemplate.Theme {
  static func displayName(_ id: String) -> String {
    switch id {
    case "prism": String(localized: "Candy party", table: "Templates")
    case "carnival": String(localized: "Funfair", table: "Templates")
    case "pop-art": String(localized: "Neon arcade", table: "Templates")
    case "warm-sand": String(localized: "Morning paper", table: "Templates")
    case "bauhaus-primary": String(localized: "Toy bricks", table: "Templates")
    case "nordic-frost": String(localized: "Ice lake", table: "Templates")
    case "forest-editorial": String(localized: "Moss library", table: "Templates")
    case "coral-studio": String(localized: "Peach studio", table: "Templates")
    case "slate-corporate": String(localized: "Boardroom blue", table: "Templates")
    case "terracotta-clay": String(localized: "Clay pot", table: "Templates")
    case "berry-pop": String(localized: "Raspberry soda", table: "Templates")
    case "citrus-fresh": String(localized: "Orange juice", table: "Templates")
    case "mauve-dusk": String(localized: "Lavender dusk", table: "Templates")
    case "mono-ink": String(localized: "Newsprint red", table: "Templates")
    case "sunset-maroon": String(localized: "Sunset glow", table: "Templates")
    case "mint-tech": String(localized: "Mint lab", table: "Templates")
    case "midnight-mono": String(localized: "Night run", table: "Templates")
    case "ocean-deep": String(localized: "Deep dive", table: "Templates")
    case "gold-luxe": String(localized: "Award night", table: "Templates")
    default: id.replacingOccurrences(of: "-", with: " ").capitalized
    }
  }

  var displayName: String { Self.displayName(id) }

  /// The theme's leading accent, which stands for it in the picker.
  var color: Color {
    switch id {
    case "prism": OkouBrand.color(0x7257E6)
    case "carnival": OkouBrand.color(0xFF7A1A)
    case "pop-art": OkouBrand.color(0x3D7BFF)
    case "warm-sand": OkouBrand.color(0xF19B3A)
    case "bauhaus-primary": OkouBrand.color(0xE63327)
    case "nordic-frost": OkouBrand.color(0x3E8EDE)
    case "forest-editorial": OkouBrand.color(0x5B7553)
    case "coral-studio": OkouBrand.color(0xFF6F5E)
    case "slate-corporate": OkouBrand.color(0x2F5BD0)
    case "terracotta-clay": OkouBrand.color(0xC36A3F)
    case "berry-pop": OkouBrand.color(0xD63A8E)
    case "citrus-fresh": OkouBrand.color(0xFF8A1E)
    case "mauve-dusk": OkouBrand.color(0x9C7BB8)
    case "mono-ink": OkouBrand.color(0xE5392E)
    case "sunset-maroon": OkouBrand.color(0xF26B3A)
    case "mint-tech": OkouBrand.color(0x16B981)
    case "midnight-mono": OkouBrand.color(0xC6FF4A)
    case "ocean-deep": OkouBrand.color(0x38C7B4)
    case "gold-luxe": OkouBrand.color(0xC9A24B)
    default: OkouColor.mutedForeground
    }
  }
}
