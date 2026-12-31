import Foundation

/// What the next message should make. The choice stays with the draft on this device and joins
/// the sent message as agent-only context, in the same words as the web composer.
public struct ChatCreationOptions: Codable, Equatable, Sendable {
  public enum Mode: String, Codable, CaseIterable, Sendable {
    case presentation, website, image, document
  }

  public enum Length: String, Codable, CaseIterable, Sendable {
    case auto
    case short = "4-8"
    case standard = "8-12"
    case extended = "12-16"
    case long = "16-20"
    case deep = "20-24"
  }

  public private(set) var mode: Mode?
  public private(set) var length: Length?
  public private(set) var imageSize: ChatImageSize?

  public init(mode: Mode? = nil) { self.mode = mode }

  /// Settings belong to the kind of result they were chosen for.
  public mutating func choose(_ mode: Mode?) {
    guard mode != self.mode else { return }
    self.mode = mode
    length = nil
    imageSize = nil
  }

  public mutating func choose(length: Length) {
    guard mode == .presentation else { return }
    self.length = length
  }

  public mutating func choose(imageSize: ChatImageSize?) {
    guard mode == .image else { return }
    self.imageSize = imageSize
  }

  private var context: String? {
    switch mode {
    case .presentation:
      // Mode is context, not a command: a question asked with a template chosen is answered.
      let count = length ?? .auto
      let slides =
        count == .auto
        ? "Auto (choose the number of slides based on the content)" : count.rawValue
      return """
        Presentation mode: produce new content as a presentation; handle questions and revision requests as asked.
        Slide count: \(slides)
        """
    case .image:
      return ["Create an image.", imageSize?.context].compactMap { $0 }.joined(separator: "\n\n")
    case .website: return "Create a website."
    case .document: return "Create a document."
    case nil: return nil
    }
  }

  /// The document to send. An empty draft stays empty: a mode alone is not a message.
  public func attaching(to document: ChatDraftDocument?) -> ChatDraftDocument? {
    guard var document, !document.parts.isEmpty, let context else { return document }
    document.parts.append(
      .object(["type": .string("additional_info"), "text": .string(context)]))
    return document
  }
}

/// An output size for a platform's placement, from the web composer's `SOCIAL_FORMATS`.
public struct ChatImageSize: Codable, Hashable, Sendable {
  public enum Placement: String, Codable, Sendable {
    case portraitPost, squarePost, storyReel, landscapePost, portraitPhoto, story, portraitAd,
      squareAd, cover, eventCover, linkPreview, singleAd, tallAd, profileCover, articleCover,
      landscapePhoto, header, portraitCarousel, landscapeCarousel, squareCarousel, pin, squarePin,
      thumbnail, hdThumbnail, podcastCover

    fileprivate var context: String {
      rawValue.replacing(/[A-Z]/) { " " + $0.output }.lowercased()
    }
  }

  public let platform: String
  public let placement: Placement
  public let width: Int
  public let height: Int

  private init(_ platform: String, _ placement: Placement, _ width: Int, _ height: Int) {
    self.platform = platform
    self.placement = placement
    self.width = width
    self.height = height
  }

  fileprivate var context: String {
    "User-selected output size: \(width)x\(height) px (\(platform) \(placement.context)). "
      + "Adapt the composition to this size regardless of the reference image. Use the closest "
      + "supported aspect ratio, then export and verify the exact dimensions without stretching."
  }

  /// Every size, grouped by platform in the web's order.
  public static let platforms: [(name: String, sizes: [ChatImageSize])] = [
    group(
      "Instagram",
      [
        size(.portraitPost, 1080, 1350), size(.squarePost, 1080, 1080),
        size(.storyReel, 1080, 1920),
        size(.landscapePost, 1080, 566), size(.portraitPhoto, 1080, 1440)
      ]),
    group(
      "Facebook",
      [
        size(.landscapePost, 1080, 566), size(.squarePost, 1080, 1080), size(.story, 1080, 1920),
        size(.portraitAd, 1440, 1800), size(.squareAd, 1440, 1440), size(.cover, 851, 315),
        size(.eventCover, 1920, 1005)
      ]),
    group(
      "LinkedIn",
      [
        size(.squarePost, 1200, 1200), size(.linkPreview, 1200, 627), size(.singleAd, 1200, 628),
        size(.portraitAd, 720, 900), size(.tallAd, 600, 900), size(.profileCover, 1584, 396),
        size(.articleCover, 1920, 1080)
      ]),
    group(
      "X",
      [
        size(.landscapePost, 1200, 675), size(.landscapePhoto, 1280, 720),
        size(.squarePost, 1080, 1080),
        size(.portraitPhoto, 720, 1280), size(.singleAd, 1200, 628), size(.header, 1500, 500)
      ]),
    group(
      "TikTok",
      [
        size(.portraitCarousel, 1080, 1920), size(.landscapeCarousel, 1200, 628),
        size(.squareCarousel, 640, 640)
      ]),
    group(
      "Pinterest",
      [size(.pin, 1000, 1500), size(.squarePin, 1000, 1000), size(.cover, 800, 450)]),
    group(
      "YouTube",
      [
        size(.thumbnail, 1280, 720), size(.hdThumbnail, 3840, 2160), size(.podcastCover, 1280, 1280)
      ]),
    group(
      "Threads",
      [
        size(.portraitPhoto, 1440, 1920), size(.squarePost, 1080, 1080),
        size(.portraitPost, 1080, 1350)
      ])
  ]

  private static func size(
    _ placement: Placement, _ width: Int, _ height: Int
  ) -> (String) -> ChatImageSize {
    { ChatImageSize($0, placement, width, height) }
  }

  private static func group(
    _ platform: String, _ sizes: [(String) -> ChatImageSize]
  ) -> (name: String, sizes: [ChatImageSize]) {
    (platform, sizes.map { $0(platform) })
  }
}
