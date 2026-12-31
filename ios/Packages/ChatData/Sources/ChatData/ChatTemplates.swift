import ChatDomain
import Foundation

/// A reference for the composer. Preview images (including signed workspace URLs)
/// live only in this catalog, never in the saved draft or in the sent message.
public struct ChatTemplate: Identifiable, Equatable, Sendable {
  public enum Kind: String, Decodable, Sendable, CaseIterable {
    case presentation, illustration, document, website, workflow

    fileprivate var key: String {
      switch self {
      case .presentation: "templateId"
      case .illustration: "illustrationStyleId"
      case .document: "documentTemplateId"
      case .website: "websiteTemplateId"
      case .workflow: "workflowTemplateId"
      }
    }
  }

  public enum Format: String, Decodable, Sendable { case html, pptx }

  public struct Theme: Equatable, Identifiable, Sendable {
    public let id: String
    public let cover: URL
  }

  public var id: String { (isWorkspace ? "custom" : kind.rawValue) + ":" + key }
  public let kind: Kind
  private let key: String
  public let slug: String?
  public let title: String
  public let summary: String?
  public let category: String?
  public let cover: URL?
  public let pages: [URL]
  /// How many slides a deck has; a single picture can stand for all of them.
  public let slideCount: Int?
  public let preview: URL?
  public let formats: [Format]
  public let themes: [Theme]
  public let isWorkspace: Bool
  public let owner: String?
  public let requiresImageCategories: Bool

  /// Resolve a saved selection against this account's current catalog. Never use
  /// arbitrary attachment URLs from the message as a thumbnail source.
  public func matches(_ part: MessageJSON) -> Bool {
    guard part["type"]?.string == "template", let value = part["template"],
      value["type"]?.string == (isWorkspace ? "custom" : kind.rawValue)
    else { return false }
    return value["selection"]?[isWorkspace ? "userTemplateId" : kind.key]?.string == key
  }

  public func selectedTheme(for part: MessageJSON) -> Theme? {
    guard matches(part), let color = part["template"]?["selection"]?["colorSystemId"]?.string else {
      return nil
    }
    return themes.first { "color-system:" + $0.id == color }
  }

  /// Construct the same strict, discriminated selection used by the web composer.
  public func reference(format: Format? = nil, themeID: String? = nil) -> MessageJSON? {
    var selection: [String: MessageJSON] = [
      isWorkspace ? "userTemplateId" : kind.key: .string(key)
    ]
    if kind == .presentation && !isWorkspace {
      guard let preview, let chosen = format ?? formats.first, formats.contains(chosen) else {
        return nil
      }
      selection["previewUrl"] = .string(preview.absoluteString)
      selection["outputFormat"] = .string(chosen.rawValue)
      if let themeID {
        guard themes.contains(where: { $0.id == themeID }) else { return nil }
        selection["colorSystemId"] = .string("color-system:" + themeID)
      }
    } else if format != nil || themeID != nil {
      return nil
    }
    return .object([
      "type": .string("template"), "titleSnapshot": .string(title),
      "template": .object([
        "type": .string(isWorkspace ? "custom" : kind.rawValue),
        "selection": .object(selection)
      ])
    ])
  }

  fileprivate init?(_ item: CatalogEntry, kind: Kind, group: String? = nil, custom: Bool = false) {
    let identifier: String?
    switch kind {
    case .presentation where !custom: identifier = item.templateId
    case .illustration where !custom: identifier = item.illustrationStyleId
    default: identifier = item.id
    }
    guard let identifier, !identifier.isEmpty,
      !item.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    else { return nil }
    if custom {
      guard UUID(uuidString: identifier) != nil,
        [.presentation, .document, .illustration].contains(kind)
      else { return nil }
    }
    self.kind = kind
    key = identifier
    slug = item.slug
    title = item.title
    summary = item.shortDescription ?? item.description
    category = group ?? item.category
    requiresImageCategories = group != nil
    isWorkspace = custom
    owner = custom ? item.ownerDisplayName : nil
    let candidate =
      custom ? item.coverUrl : (item.cardPreviewImage ?? item.previewImageUrl ?? item.previewImage)
    cover = Self.https(candidate)
    let images = custom ? item.previewAssets?.map(\.url) : (item.previewPages ?? item.previewImages)
    let valid = (images ?? []).compactMap(Self.https)
    pages = valid.isEmpty ? [cover].compactMap { $0 } : valid
    slideCount = kind == .presentation ? item.slideCount : nil
    preview = custom ? nil : Self.https(item.embedUrl ?? item.previewUrl)
    if kind == .presentation && !custom {
      let allowed = item.supportedFormats ?? ["html", "pptx"]
      formats = [Format.html, .pptx].filter { allowed.contains($0.rawValue) }
      guard preview != nil, !formats.isEmpty else { return nil }
      let palette = item.cardPreviewImagesByTheme ?? [:]
      let initial = item.colorSystemId?.replacingOccurrences(of: "color-system:", with: "")
      themes = palette.keys.sorted().compactMap { name in
        guard !name.isEmpty, let url = Self.https(palette[name]) else { return nil }
        return Theme(id: name, cover: url)
      }.sorted { $0.id == initial && $1.id != initial }
    } else {
      formats = []
      themes = []
    }
  }

  private static func https(_ raw: String?) -> URL? {
    guard let raw, let url = URL(string: raw), url.scheme == "https", url.host != nil,
      url.user == nil, url.password == nil
    else { return nil }
    return url
  }
}

private struct CatalogEntry: Decodable {
  struct Asset: Decodable { let url: String }
  let title: String
  let slug, id, templateId, illustrationStyleId, kind: String?
  let description, shortDescription, category, ownerDisplayName: String?
  let embedUrl, previewUrl, previewImage, previewImageUrl, cardPreviewImage, coverUrl: String?
  let previewPages, previewImages, supportedFormats: [String]?
  let previewAssets: [Asset]?
  let slideCount: Int?
  let colorSystemId: String?
  let cardPreviewImagesByTheme: [String: String]?
}

private struct TemplateCatalog: Decodable {
  let presentations, illustrations, documents, websites, workflows: [CatalogEntry]
  let posters, technicalImages, productMaterialImages: [CatalogEntry]?
}

extension ChatCommands {
  public func builtinTemplates() async throws -> [ChatTemplate] {
    let catalog: TemplateCatalog = try await client.request("/api/builtin-templates")
    var items = catalog.presentations.compactMap { ChatTemplate($0, kind: .presentation) }
    items += catalog.illustrations.compactMap { ChatTemplate($0, kind: .illustration) }
    items += catalog.documents.compactMap { ChatTemplate($0, kind: .document) }
    items += catalog.websites.compactMap { ChatTemplate($0, kind: .website) }
    items += catalog.workflows.compactMap { ChatTemplate($0, kind: .workflow) }
    for (group, entries) in [
      ("poster", catalog.posters), ("technical", catalog.technicalImages),
      ("product", catalog.productMaterialImages)
    ] {
      items += (entries ?? []).compactMap { ChatTemplate($0, kind: .illustration, group: group) }
    }
    var seen = Set<String>()
    return items.filter { seen.insert($0.id).inserted }
  }

  public func workspaceTemplates() async throws -> [ChatTemplate] {
    let items: [CatalogEntry] = try await client.request("/api/user-templates")
    var seen = Set<String>()
    return items.compactMap { entry in
      guard let raw = entry.kind, let kind = ChatTemplate.Kind(rawValue: raw),
        let item = ChatTemplate(entry, kind: kind, custom: true),
        seen.insert(item.id).inserted
      else { return nil }
      return item
    }
  }
}
