import ChatData
import ChatDomain
import SwiftUI

/// Every template of one kind at a time: the workspace's own first, then Okou's. A cover opens
/// the template, where it is chosen.
struct TemplateLibrary: View {
  let catalog: ComposerTemplateCatalog
  let chosen: MessageJSON?
  /// A template grows out of its cover here.
  let covers: Namespace.ID
  let retry: () -> Void
  let open: (ChatTemplate) -> Void
  let describe: (ChatCreationOptions.Mode) -> Void
  let close: () -> Void
  @State private var mode: ChatCreationOptions.Mode
  @State private var query = ""
  @Environment(\.dynamicTypeSize) private var typeSize
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  init(
    catalog: ComposerTemplateCatalog, chosen: MessageJSON?, covers: Namespace.ID,
    startsWith mode: ChatCreationOptions.Mode, retry: @escaping () -> Void,
    open: @escaping (ChatTemplate) -> Void,
    describe: @escaping (ChatCreationOptions.Mode) -> Void, close: @escaping () -> Void
  ) {
    self.catalog = catalog
    self.chosen = chosen
    self.covers = covers
    self.retry = retry
    self.open = open
    self.describe = describe
    self.close = close
    _mode = State(initialValue: mode)
  }

  private struct Group: Identifiable {
    let title: LocalizedStringResource
    let items: [ChatTemplate]
    var id: String { title.key }
  }

  /// Okou's pictures come in four families; every other kind is one list.
  private var groups: [Group] {
    let own = Group(
      title: LocalizedStringResource("Your templates", table: "Templates"),
      items: catalog.own(mode).filter(matchesQuery))
    let official = catalog.official(mode).filter(matchesQuery)
    let families: [Group]
    if mode == .image, official.contains(where: \.requiresImageCategories) {
      families = [
        Group(
          title: LocalizedStringResource("Illustration", table: "Templates"),
          items: official.filter { !$0.requiresImageCategories }),
        Group(
          title: LocalizedStringResource("Poster", table: "Templates"),
          items: official.filter { $0.category == "poster" }),
        Group(
          title: LocalizedStringResource("3D & Technical", table: "Templates"),
          items: official.filter { $0.category == "technical" }),
        Group(
          title: LocalizedStringResource("Product & Material", table: "Templates"),
          items: official.filter { $0.category == "product" })
      ]
    } else {
      families = [Group(title: mode.libraryTitle, items: official)]
    }
    return ([own] + families).filter { !$0.items.isEmpty }
  }

  private func matchesQuery(_ item: ChatTemplate) -> Bool {
    let text = [
      item.title, item.owner, item.slug?.replacingOccurrences(of: "-", with: " "), item.summary
    ].compactMap { $0 }.joined(separator: " ")
    return query.split(whereSeparator: \.isWhitespace)
      .allSatisfy { text.localizedStandardContains($0) }
  }

  private var columns: [GridItem] {
    // Two to a phone for every kind, so a cover can be judged; a wide sheet adds columns
    // instead of stretching the covers.
    let minimum: CGFloat = typeSize.isAccessibilitySize ? 280 : 150
    return [
      GridItem(
        .adaptive(minimum: minimum, maximum: minimum * 2), spacing: OkouSpace.ten, alignment: .top)
    ]
  }

  var body: some View {
    let groups = groups
    ScrollView {
      LazyVStack(alignment: .leading, spacing: OkouSpace.xl) {
        if catalog.isLoading {
          skeleton
        } else {
          if catalog.hasFailed || catalog.workspace.error != nil {
            OkouLoadErrorRow(
              message: String(localized: "Some templates couldn’t load.", table: "Templates")
            ) {
              retry()
            }
          }
          ForEach(groups) { group in section(group) }
          if groups.isEmpty, !catalog.hasFailed { empty }
        }
      }
      .padding(.horizontal, OkouSpace.lg)
      .padding(.bottom, OkouSpace.xxl)
    }
    .scrollDismissesKeyboard(.immediately)
    .safeAreaInset(edge: .top, spacing: OkouSpace.md) {
      VStack(spacing: OkouSpace.md) {
        OkouSearchBar {
          OkouSearchField(
            text: $query, prompt: LocalizedStringResource("Search templates", table: "Templates"),
            placement: .inline)
        }
        .padding(.horizontal, OkouSpace.lg)
        kinds
      }
      .padding(.top, OkouSpace.xs)
      .padding(.bottom, OkouSpace.sm)
      .background(OkouColor.background)
      .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }
    .background(OkouColor.background)
    .navigationTitle(Text("Templates", tableName: "Templates"))
    .navigationBarTitleDisplayMode(.inline)
    .toolbar { OkouCloseToolbarItem(action: close) }
  }

  /// The Search page's filter row: each name keeps its own width, and the row scrolls when a
  /// language or a small phone needs more than fits.
  private var kinds: some View {
    ScrollViewReader { row in
      OkouChipRail(inset: OkouSpace.lg) {
        ForEach(ChatCreationOptions.Mode.allCases, id: \.self) { item in
          OkouChip(title: Text(item.label), isSelected: mode == item) { choose(item) }
            .id(item)
            .accessibilityIdentifier("templates-\(item.rawValue)")
        }
      }
      .onAppear { row.scrollTo(mode) }
      .onChange(of: mode) { _, kind in
        withAnimation(reduceMotion ? nil : OkouMotion.transition) { row.scrollTo(kind) }
      }
    }
  }

  private func choose(_ kind: ChatCreationOptions.Mode) { mode = kind }

  private func section(_ group: Group) -> some View {
    VStack(alignment: .leading, spacing: OkouSpace.ten) {
      HStack {
        Text(group.title)
          .foregroundStyle(OkouColor.foreground)
          .accessibilityAddTraits(.isHeader)
        Spacer(minLength: OkouSpace.sm)
        Text(group.items.count, format: .number)
          .foregroundStyle(OkouColor.trailingValue)
          .monospacedDigit()
      }
      .font(.okou(.subheadline).weight(.medium))
      LazyVGrid(columns: columns, alignment: .leading, spacing: OkouSpace.lg) {
        ForEach(group.items) { item in
          let isChosen = chosen.map(item.matches) == true
          Button {
            // Left up, the search keyboard would return under the template as it closes.
            UIApplication.shared.sendAction(
              #selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
            open(item)
          } label: {
            TemplateTile(template: item, isSelected: isChosen)
          }
          .okouPlainButtonStyle()
          .matchedTransitionSource(id: item.id, in: covers)
          .accessibilityLabel(Text(verbatim: item.title))
          .accessibilityAddTraits(isChosen ? .isSelected : [])
          .accessibilityIdentifier("template-\(item.id)")
        }
      }
    }
  }

  private var skeleton: some View {
    LazyVGrid(columns: columns, alignment: .leading, spacing: OkouSpace.lg) {
      ForEach(0..<8, id: \.self) { _ in
        OkouSkeletonBlock(radius: OkouRadius.control)
          .aspectRatio(mode.coverAspect, contentMode: .fit)
      }
    }
    .okouShimmer()
    .accessibilityElement()
    .accessibilityLabel(Text("Loading templates", tableName: "Templates"))
  }

  private var empty: some View {
    OkouEmptyState(
      verbatim: query.isEmpty
        ? String(localized: "No templates available", table: "Templates")
        : String(localized: "No matching templates", table: "Templates"),
      icon: "search",
      description: Text(
        "Describe the look in your message and Okou will design to it.", tableName: "Templates")
    ) {
      Button(String(localized: "Describe it instead", table: "Templates")) { describe(mode) }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
    }
  }
}
