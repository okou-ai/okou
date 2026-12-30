import ChatData
import ChatDomain
import SwiftUI

/// One template, full screen: a deck's or document's pages and a style's pictures run edge to
/// edge under one another, and a website runs as it will on a phone. A small panel floats over
/// them with the deck's colours and the way to use it.
struct TemplatePreview: View {
  let template: ChatTemplate
  /// The draft's reference to this template, when it is the one the message follows.
  let chosen: MessageJSON?
  let allowsThemes: Bool
  let use: (String?) -> Void
  let changeTheme: (String?) -> Void
  let change: () -> Void
  let close: () -> Void
  /// Until the template is used, a theme tried here belongs to the preview alone.
  @State private var triedTheme: String?
  /// Using it closes the preview, which keeps its look on the way out.
  @State private var isUsed = false
  @State private var room: CGFloat = 0
  @State private var pageCount = 0
  @State private var visiblePages: Set<Int> = []

  private var isInMessage: Bool { chosen != nil && !isUsed }
  private var themes: [ChatTemplate.Theme] { allowsThemes ? template.themes : [] }
  private var defaultTheme: ChatTemplate.Theme? { template.themes.first }
  private var theme: ChatTemplate.Theme? {
    if let chosen { return template.selectedTheme(for: chosen) ?? defaultTheme }
    return themes.first { $0.id == triedTheme } ?? defaultTheme
  }

  var body: some View {
    Group {
      if template.kind == .website, let url = template.preview {
        TemplateWebsite(template: template, url: url)
      } else {
        pages
      }
    }
    .safeAreaInset(edge: .bottom, spacing: OkouSpace.sm) { panel }
    .background(OkouGroupedColor.background)
    .toolbar { OkouCloseToolbarItem(action: close) }
  }

  private var pages: some View {
    ScrollView {
      Group {
        if template.kind == .presentation, let url = template.preview {
          TemplateDeck(
            template: template, url: url, theme: theme, startsAt: currentPage,
            showedPage: showedPage, countChanged: countedPages)
        } else {
          LazyVStack(spacing: OkouSpace.three) {
            ForEach(Array(template.pages.enumerated()), id: \.offset) { index, url in
              TemplatePicture(
                template: template, url: url, standIn: index == 0 ? template.cover : nil
              )
              .modifier(TemplatePage(index: index, count: pageCount, showed: showedPage))
            }
          }
          .onAppear { pageCount = template.pages.count }
        }
      }
      .frame(maxWidth: OkouControl.templatePageWidth)
      // A single picture sits in the middle of the room between the controls.
      .frame(maxWidth: .infinity, minHeight: room)
    }
    .onGeometryChange(for: CGFloat.self, of: \.size.height, action: gotRoom)
  }

  /// The page at the top, or the last one once the end is reached.
  private var currentPage: Int {
    visiblePages.contains(pageCount - 1) ? pageCount - 1 : visiblePages.min() ?? 0
  }

  private func countedPages(_ count: Int) { pageCount = count }

  private func gotRoom(_ height: CGFloat) { room = height }

  private func showedPage(_ index: Int, _ isVisible: Bool) {
    if isVisible { visiblePages.insert(index) } else { visiblePages.remove(index) }
  }

  private var detail: Text {
    let name =
      if isInMessage {
        String(localized: "In your message", table: "Templates")
      } else if !themes.isEmpty, let theme {
        theme.displayName
      } else if template.kind == .website {
        String(localized: "Website template", table: "Templates")
      } else {
        template.mode.map { String(localized: $0.label) } ?? ""
      }
    guard pageCount > 1 else { return Text(verbatim: name) }
    return Text(verbatim: "\(name) · \(currentPage + 1) / \(pageCount)")
  }

  private var panel: some View {
    OkouFloatingPanel(title: Text(verbatim: template.title), detail: detail) {
      if !themes.isEmpty { themePicker }
      if isInMessage {
        HStack(spacing: OkouSpace.sm) {
          Button(String(localized: "Change template", table: "Templates"), action: change)
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
          Button("Done", action: close)
            .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
        }
      } else {
        Button(String(localized: "Use this template", table: "Templates")) {
          guard !isUsed else { return }
          isUsed = true
          use(theme?.id == defaultTheme?.id ? nil : theme?.id)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
        .accessibilityIdentifier("use-template")
      }
    }
  }

  private var themePicker: some View {
    ScrollViewReader { row in
      ScrollView(.horizontal) {
        HStack(spacing: 0) {
          ForEach(themes) { item in
            OkouSwatch(
              name: item.displayName, color: item.color, isSelected: item.id == theme?.id
            ) { choose(item) }
          }
        }
        .padding(.horizontal, OkouSpace.xs)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text("Color theme", tableName: "Templates"))
      }
      .scrollIndicators(.hidden)
      .onAppear { row.scrollTo(theme?.id) }
    }
    .padding(.horizontal, -OkouSpace.md)
    .sensoryFeedback(.selection, trigger: theme?.id)
  }

  /// The deck's own colours are its template without a theme, as on the web.
  private func choose(_ item: ChatTemplate.Theme) {
    let id = item.id == defaultTheme?.id ? nil : item.id
    if chosen == nil { triedTheme = id } else { changeTheme(id) }
  }
}

/// What every page tells the preview: which one it is, and when it is on screen.
private struct TemplatePage: ViewModifier {
  let index: Int
  let count: Int
  let showed: (Int, Bool) -> Void

  func body(content: Content) -> some View {
    content
      .accessibilityElement()
      .accessibilityLabel(Text("Page \(index + 1) of \(count)", tableName: "Templates"))
      .accessibilityAddTraits(.isImage)
      .onScrollVisibilityChange(threshold: 0.6) { showed(index, $0) }
  }
}

/// A page's picture across the screen. It keeps the proportion of its kind until the picture
/// says otherwise.
private struct TemplatePicture: View {
  let template: ChatTemplate
  let url: URL?
  var standIn: URL?

  var body: some View {
    TemplateArtwork(
      url: url, standIn: standIn, icon: template.symbol, size: .page,
      isPrivate: template.isWorkspace
    ) { TemplateFrame(state: $0, aspect: template.coverAspect) }
  }
}

private struct TemplateFrame: View {
  let state: OkouPreviewState
  let aspect: CGFloat

  private var pictureAspect: CGFloat {
    guard case .image(let image) = state, image.size.height > 0 else { return aspect }
    return image.size.width / image.size.height
  }

  var body: some View {
    OkouCover(state: state, aspect: pictureAspect, isEdgeToEdge: true)
  }
}

/// A deck's slides under one another. The ones the catalogue has pictures of show at once; the
/// deck draws the others, and all of them again in another colour theme, from the slide in view.
private struct TemplateDeck: View {
  let template: ChatTemplate
  let url: URL
  let theme: ChatTemplate.Theme?
  let startsAt: Int
  let showedPage: (Int, Bool) -> Void
  let countChanged: (Int) -> Void
  @State private var drawn: [Int: Slide] = [:]
  @State private var end: Int?
  @State private var failed = false
  @State private var attempt = 0
  @State private var renderer: TemplateSlideRenderer?
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  private struct Slide {
    let theme: String?
    let picture: UIImage
  }

  private struct Request: Hashable {
    let theme: String?
    let attempt: Int
  }

  private var defaultTheme: ChatTemplate.Theme? { template.themes.first }
  private var isThemed: Bool { theme?.id != defaultTheme?.id }
  /// A deck that cannot be drawn shows the pictures it has.
  private var count: Int {
    if failed { return template.pages.count }
    return end ?? max(template.slideCount ?? 0, template.pages.count)
  }

  var body: some View {
    LazyVStack(spacing: OkouSpace.three) {
      ForEach(0..<count, id: \.self) { index in
        slide(index)
          .modifier(TemplatePage(index: index, count: count, showed: showedPage))
      }
      if failed { problem }
    }
    .onChange(of: count, initial: true) { _, count in countChanged(count) }
    .task(id: Request(theme: theme?.id, attempt: attempt)) { await draw() }
    .onDisappear {
      renderer?.stop()
      renderer = nil
    }
  }

  @ViewBuilder
  private func slide(_ index: Int) -> some View {
    let slide = drawn[index]
    if let slide, needsDrawing(index), slide.theme == theme?.id {
      TemplateFrame(state: .image(slide.picture), aspect: template.coverAspect)
    } else if index == 0 {
      TemplatePicture(
        template: template, url: isThemed ? theme?.cover : template.pages.first,
        standIn: isThemed ? nil : template.cover)
    } else if template.pages.indices.contains(index) {
      TemplatePicture(template: template, url: template.pages[index])
        .opacity(needsDrawing(index) && !failed ? OkouControl.pendingOpacity : 1)
    } else if let slide {
      // The last theme's slide holds the place, faded, until this one's is drawn.
      TemplateFrame(state: .image(slide.picture), aspect: template.coverAspect)
        .opacity(OkouControl.pendingOpacity)
    } else {
      TemplateFrame(state: .loading, aspect: template.coverAspect)
    }
  }

  /// The catalogue has a sharp cover in the deck's own colours, and some decks' every slide.
  private func needsDrawing(_ index: Int) -> Bool {
    isThemed || !template.pages.indices.contains(index)
  }

  private var problem: some View {
    let message =
      if isThemed, template.pages.count > 1, let defaultTheme {
        String(
          localized: "The other slides are shown in \(defaultTheme.displayName).",
          table: "Templates")
      } else {
        String(localized: "The other slides couldn’t load.", table: "Templates")
      }
    return OkouLoadErrorRow(message: message) { attempt += 1 }
      .padding(.horizontal, OkouSpace.lg)
      .padding(.vertical, OkouSpace.md)
  }

  private func draw() async {
    failed = false
    let last = count
    let start = min(startsAt, max(last - 1, 0))
    let renderer = renderer ?? TemplateSlideRenderer(url: url, ownTheme: defaultTheme?.id)
    self.renderer = renderer
    var waiting = (Array(start..<last) + Array(0..<start)).filter(needsDrawing)
    do {
      while !waiting.isEmpty {
        // A slide drawn before all of the deck was in is drawn again after the others.
        var early: [Int] = []
        for index in waiting where index < end ?? last {
          guard let slide = try await renderer.picture(of: index, theme: theme?.id) else {
            end = min(end ?? index, index)
            continue
          }
          if !slide.isFinal { early.append(index) }
          withAnimation(reduceMotion ? nil : OkouMotion.press) {
            drawn[index] = Slide(theme: theme?.id, picture: slide.image)
          }
        }
        waiting = early
      }
    } catch {
      guard !Task.isCancelled else { return }
      withAnimation(reduceMotion ? nil : OkouMotion.transition) { failed = true }
      return
    }
    // Only another colour needs the deck again.
    if template.themes.isEmpty { renderer.stop() }
  }
}

/// A website template, live from edge to edge. It can be scrolled and tried; its cover stands in
/// when the page does not load.
private struct TemplateWebsite: View {
  let template: ChatTemplate
  let url: URL
  @State private var isLoading = true
  @State private var failed = false

  var body: some View {
    if failed {
      VStack(spacing: OkouSpace.md) {
        TemplatePicture(template: template, url: template.cover)
        Text("The live preview couldn’t load.", tableName: "Templates").okouSectionNote()
      }
      .frame(maxWidth: .infinity, maxHeight: .infinity)
    } else {
      GeometryReader { room in
        ArtifactWebView(
          url: url, covered: room.safeAreaInsets, didFail: { _, _ in failed = true },
          loadingChanged: { isLoading = $0 }
        )
        .overlay {
          if isLoading { OkouPictureLoading().background(OkouColor.background) }
        }
        .ignoresSafeArea()
      }
    }
  }
}
