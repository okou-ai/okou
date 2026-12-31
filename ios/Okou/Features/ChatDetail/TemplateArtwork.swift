import ImageIO
import SwiftUI
import UIKit

/// Template covers and pages, decoded no larger than they are drawn. The public catalogue's
/// pictures stay on disk between launches; a workspace's own only in memory.
@MainActor
final class TemplateArtworkLoader {
  enum Size: Int {
    /// A tile in the tray or the library, or the small picture on a card.
    case cover = 720
    /// A page across the screen.
    case page = 1440
  }

  static let shared = TemplateArtworkLoader()

  private let publicSession: URLSession
  private let privateSession = URLSession(configuration: .ephemeral)
  private let memory: NSCache<NSString, UIImage> = {
    let cache = NSCache<NSString, UIImage>()
    cache.totalCostLimit = 48 * 1024 * 1024
    return cache
  }()

  init(cacheDirectory: URL = .cachesDirectory.appending(path: "TemplateArtwork")) {
    let configuration = URLSessionConfiguration.default
    configuration.urlCache = URLCache(
      memoryCapacity: 0, diskCapacity: 64 * 1024 * 1024, directory: cacheDirectory)
    publicSession = URLSession(configuration: configuration)
  }

  func cached(_ url: URL, size: Size) -> UIImage? {
    memory.object(forKey: key(url, size))
  }

  func load(_ url: URL, size: Size, isPrivate: Bool) async throws -> UIImage {
    if let image = cached(url, size: size) { return image }
    let session = isPrivate ? privateSession : publicSession
    let (data, response) = try await session.data(from: url)
    guard (response as? HTTPURLResponse)?.statusCode == 200 else {
      throw URLError(.badServerResponse)
    }
    guard let image = await Self.decode(data, pixels: size.rawValue) else {
      throw CocoaError(.fileReadCorruptFile)
    }
    try Task.checkCancellation()
    let cost = Int(image.size.width * image.size.height) * 4
    memory.setObject(image, forKey: key(url, size), cost: cost)
    return image
  }

  private func key(_ url: URL, _ size: Size) -> NSString {
    "\(size.rawValue) \(url.absoluteString)" as NSString
  }

  nonisolated private static func decode(_ data: Data, pixels: Int) async -> UIImage? {
    let options = [kCGImageSourceShouldCache: false] as CFDictionary
    guard let source = CGImageSourceCreateWithData(data as CFData, options) else { return nil }
    let thumbnail =
      [
        kCGImageSourceCreateThumbnailFromImageAlways: true,
        kCGImageSourceCreateThumbnailWithTransform: true,
        kCGImageSourceShouldCacheImmediately: true,
        kCGImageSourceThumbnailMaxPixelSize: pixels
      ] as CFDictionary
    return CGImageSourceCreateThumbnailAtIndex(source, 0, thumbnail).map { UIImage(cgImage: $0) }
  }
}

/// Reads one picture for as long as it is on screen. When its address changes (another colour
/// theme) the previous picture stays until the next one is ready.
struct TemplateArtwork<Content: View>: View {
  let url: URL?
  /// A cover that is already on screen elsewhere holds the place while a sharper one loads.
  var standIn: URL?
  let icon: String
  var size: TemplateArtworkLoader.Size = .cover
  var isPrivate = false
  @ViewBuilder let content: (OkouPreviewState) -> Content
  @State private var picture: UIImage?
  @State private var failed = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  private var state: OkouPreviewState {
    guard let url else { return .placeholder(icon: icon) }
    if let image = TemplateArtworkLoader.shared.cached(url, size: size) ?? picture {
      return .image(image)
    }
    if let image = standIn.flatMap({ TemplateArtworkLoader.shared.cached($0, size: .cover) }) {
      return .image(image)
    }
    return failed ? .placeholder(icon: icon) : .loading
  }

  var body: some View {
    content(state)
      .task(id: url) {
        guard let url, TemplateArtworkLoader.shared.cached(url, size: size) == nil else {
          picture = nil
          return
        }
        do {
          let image = try await TemplateArtworkLoader.shared.load(
            url, size: size, isPrivate: isPrivate)
          withAnimation(reduceMotion ? nil : OkouMotion.press) { picture = image }
        } catch {
          guard !Task.isCancelled else { return }
          picture = nil
          failed = true
        }
      }
  }
}
