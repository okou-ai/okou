import ChatData
import ChatDomain
import SwiftUI

/// The chosen task's settings: its template, how its result comes out, and the way to another
/// task. Every row changes the draft at once.
struct ComposerTaskSettings: View {
  let creation: ChatCreationOptions
  let part: MessageJSON?
  let catalog: ComposerTemplateCatalog
  let draft: ComposerDraftStore
  let showLibrary: (ChatCreationOptions.Mode) -> Void
  let close: () -> Void

  private var mode: ChatCreationOptions.Mode { creation.mode ?? .presentation }
  private var template: ChatTemplate? { part.flatMap(catalog.template) }

  var body: some View {
    List {
      Section {
        Button {
          showLibrary(mode)
        } label: {
          HStack(spacing: OkouSpace.sm) {
            OkouValueRow(value: templateName) {
              rowLabel("Template", icon: "layout-grid")
            }
            OkouIcon("chevron-right", size: OkouIconSize.inline)
              .foregroundStyle(OkouColor.quietMark)
          }
          .contentShape(Rectangle())
        }
        .foregroundStyle(OkouColor.foreground)
        if mode == .presentation { slideCount }
        if mode == .image { imageSize }
      }
      if let template, let format, !template.formats.isEmpty { outputFormat(template, format) }
      Section {
        Picker(selection: Binding(get: { mode }, set: { draft.choose($0) })) {
          ForEach(ChatCreationOptions.Mode.allCases, id: \.self) { mode in
            Label(String(localized: mode.label), okouSymbol: mode.symbol).tag(mode)
          }
        } label: {
          rowLabel("Switch task", icon: "refresh-cw")
        } currentValueLabel: {
          Text(mode.label)
        }
        .okouValuePicker()
      }
    }
    .okouGroupedBackground()
    .listSectionSpacing(OkouSpace.lg)
    .navigationTitle(Text(mode.settingsTitle))
    .navigationBarTitleDisplayMode(.inline)
    .toolbar { OkouCloseToolbarItem(action: close) }
  }

  private func rowLabel(_ title: LocalizedStringKey, icon: String) -> some View {
    OkouRowLabel(Text(title, tableName: "Templates")) {
      OkouIcon(icon, size: OkouIconSize.standard)
    }
  }

  private var templateName: Text {
    guard let part else { return Text("Okou chooses", tableName: "Templates") }
    return Text(verbatim: template?.title ?? part["titleSnapshot"]?.string ?? "")
  }

  private var slideCount: some View {
    Picker(
      selection: Binding(
        get: { creation.length ?? .auto },
        set: { value in update { $0.choose(length: value) } })
    ) {
      ForEach(ChatCreationOptions.Length.allCases, id: \.self) { length in
        Group {
          if length == .auto {
            Text("Auto", tableName: "Templates")
          } else {
            Text(
              "\(length.rawValue.replacingOccurrences(of: "-", with: "–")) slides",
              tableName: "Templates")
          }
        }
        .tag(length)
      }
    } label: {
      rowLabel("Slide count", icon: "layers")
    }
    .okouValuePicker()
  }

  private var imageSize: some View {
    Menu {
      Toggle(isOn: isChosen(nil)) { Text("Auto size", tableName: "Templates") }
      ForEach(ChatImageSize.platforms, id: \.name) { platform in
        Menu {
          ForEach(platform.sizes, id: \.self) { size in
            Toggle(isOn: isChosen(size)) {
              Text(size.placement.label)
              Text(verbatim: size.dimensions)
            }
          }
        } label: {
          Text(verbatim: platform.name)
        }
      }
    } label: {
      HStack(spacing: OkouSpace.xs) {
        OkouValueRow(value: imageSizeName) {
          rowLabel("Image size", icon: "maximize-2")
        }
        OkouIcon("chevrons-up-down", size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.trailingValue)
      }
      .contentShape(Rectangle())
    }
    .foregroundStyle(OkouColor.foreground)
  }

  /// A menu marks its current choice, and choosing it again keeps it.
  private func isChosen(_ size: ChatImageSize?) -> Binding<Bool> {
    Binding(
      get: { creation.imageSize == size },
      set: { _ in update { $0.choose(imageSize: size) } })
  }

  private var imageSizeName: Text {
    guard let size = creation.imageSize else { return Text("Auto size", tableName: "Templates") }
    // The platform does not fit beside a long label; the menu and VoiceOver name it.
    return Text(verbatim: size.dimensions)
      .accessibilityLabel(Text(verbatim: "\(size.platform) \(size.dimensions)"))
  }

  private var format: ChatTemplate.Format? {
    part?["template"]?["selection"]?["outputFormat"]?.string.flatMap(ChatTemplate.Format.init)
  }

  private func outputFormat(_ template: ChatTemplate, _ format: ChatTemplate.Format) -> some View {
    Section {
      Picker(
        selection: Binding(
          get: { format },
          set: { value in
            let theme = part.flatMap(template.selectedTheme)
            draft.choose(template, format: value, themeID: theme?.id)
          })
      ) {
        ForEach(template.formats, id: \.self) { format in
          Text(format == .html ? "Web slides" : "PowerPoint", tableName: "Templates").tag(format)
        }
      } label: {
        rowLabel("Output format", icon: "file")
      }
      .okouValuePicker()
      .disabled(template.formats.count < 2)
    } footer: {
      Group {
        if template.formats == [.html] {
          Text("This template only supports Web slides.", tableName: "Templates")
        } else if format == .html {
          Text("Fast, flexible web slides.", tableName: "Templates")
        } else {
          Text("Native slides your team can edit and reuse.", tableName: "Templates")
        }
      }
      .okouSectionNote()
    }
  }

  private func update(_ change: (inout ChatCreationOptions) -> Void) {
    var options = creation
    change(&options)
    draft.setCreation(options)
  }
}

extension ChatImageSize {
  var dimensions: String { "\(width)×\(height)" }
}

extension ChatImageSize.Placement {
  var label: LocalizedStringResource {
    switch self {
    case .portraitPost: LocalizedStringResource("Portrait post", table: "Templates")
    case .squarePost: LocalizedStringResource("Square post", table: "Templates")
    case .storyReel: LocalizedStringResource("Story / Reel cover", table: "Templates")
    case .landscapePost: LocalizedStringResource("Landscape post", table: "Templates")
    case .portraitPhoto: LocalizedStringResource("Portrait photo", table: "Templates")
    case .story: LocalizedStringResource("Story", table: "Templates")
    case .portraitAd: LocalizedStringResource("Portrait ad", table: "Templates")
    case .squareAd: LocalizedStringResource("Square ad", table: "Templates")
    case .cover: LocalizedStringResource("Page cover", table: "Templates")
    case .eventCover: LocalizedStringResource("Event cover", table: "Templates")
    case .linkPreview: LocalizedStringResource("Link preview", table: "Templates")
    case .singleAd: LocalizedStringResource("Single image ad", table: "Templates")
    case .tallAd: LocalizedStringResource("Tall ad", table: "Templates")
    case .profileCover: LocalizedStringResource("Profile cover", table: "Templates")
    case .articleCover: LocalizedStringResource("Article cover", table: "Templates")
    case .landscapePhoto: LocalizedStringResource("Landscape photo", table: "Templates")
    case .header: LocalizedStringResource("Header", table: "Templates")
    case .portraitCarousel: LocalizedStringResource("Portrait carousel", table: "Templates")
    case .landscapeCarousel: LocalizedStringResource("Landscape carousel", table: "Templates")
    case .squareCarousel: LocalizedStringResource("Square carousel", table: "Templates")
    case .pin: LocalizedStringResource("Standard Pin", table: "Templates")
    case .squarePin: LocalizedStringResource("Square Pin", table: "Templates")
    case .thumbnail: LocalizedStringResource("Video thumbnail", table: "Templates")
    case .hdThumbnail: LocalizedStringResource("HD thumbnail", table: "Templates")
    case .podcastCover: LocalizedStringResource("Podcast cover", table: "Templates")
    }
  }
}
