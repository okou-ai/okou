import ChatDomain
import Foundation
import Textual

/// A workspace owns this disposable presentation cache; durable chat data stays in ChatCache.
@MainActor
final class MessageMarkdownCache {
  private(set) var diagrams = MessageMermaidRenderer()
  let unitMeasurements = MessageUnitMeasurements()
  private struct Entry {
    let content: AttributedString
    let cost: Int
    var lastUse: UInt64
    var plan: (context: MessageRenderPlan.Context, value: MessageRenderPlan)?
  }

  private struct PlanKey: Hashable {
    let text: String
    let context: MessageRenderPlan.Context
  }

  private var worker: MarkdownWorker
  private let baseURL: URL
  private let costLimit: Int
  private let entryLimit: Int
  private var entries: [String: Entry] = [:]
  private var inFlight: [String: Task<AttributedString, Never>] = [:]
  private var planTasks: [PlanKey: Task<MessageRenderPlan, Never>] = [:]
  private var totalCost = 0
  private var clock: UInt64 = 0
  private var generation = UUID()

  init(baseURL: URL, costLimit: Int = 8 * 1024 * 1024, entryLimit: Int = 256) {
    self.baseURL = baseURL
    worker = MarkdownWorker(baseURL: baseURL)
    self.costLimit = costLimit
    self.entryLimit = entryLimit
  }

  func cached(_ text: String) -> AttributedString? {
    guard var entry = entries[text] else { return nil }
    clock &+= 1
    entry.lastUse = clock
    entries[text] = entry
    return entry.content
  }

  func content(for text: String) async -> AttributedString {
    guard !Task.isCancelled else { return AttributedString(text) }
    if let content = cached(text) { return content }
    if let task = inFlight[text] { return await task.value }
    let currentGeneration = generation
    let task = Task { [worker] in await worker.parse(text) }
    inFlight[text] = task
    let content = await task.value
    guard generation == currentGeneration else { return content }
    inFlight[text] = nil

    // This bounds retained source and attributed runs, rather than the number of conversations.
    let cost = text.utf8.count * 8 + content.runs.count * 192
    guard cost <= costLimit, entryLimit > 0 else { return content }
    while !entries.isEmpty && (totalCost + cost > costLimit || entries.count >= entryLimit) {
      guard let oldest = entries.min(by: { $0.value.lastUse < $1.value.lastUse }) else { break }
      totalCost -= oldest.value.cost
      entries[oldest.key] = nil
    }
    clock &+= 1
    entries[text] = Entry(content: content, cost: cost, lastUse: clock)
    totalCost += cost
    return content
  }

  func cachedPlan(for text: String, context: MessageRenderPlan.Context) -> MessageRenderPlan? {
    guard let plan = entries[text]?.plan, plan.context == context else { return nil }
    _ = cached(text)
    return plan.value
  }

  func renderPlan(
    for text: String, context: MessageRenderPlan.Context
  ) async -> MessageRenderPlan? {
    guard !Task.isCancelled else { return nil }
    if let plan = cachedPlan(for: text, context: context) { return plan }
    let currentGeneration = generation
    let content = await content(for: text)
    guard generation == currentGeneration, !Task.isCancelled else { return nil }
    if let plan = cachedPlan(for: text, context: context) { return plan }
    let key = PlanKey(text: text, context: context)
    if let task = planTasks[key] {
      let plan = await task.value
      return generation == currentGeneration && !Task.isCancelled ? plan : nil
    }
    let task = Task { [worker] in await worker.renderPlan(content, source: text, context: context) }
    planTasks[key] = task
    let plan = await task.value
    guard generation == currentGeneration else { return nil }
    planTasks[key] = nil
    entries[text]?.plan = (context, plan)
    return Task.isCancelled ? nil : plan
  }

  func prepareTranscript(
    _ history: ChatHistory, threadID: String, previous: ChatHistory? = nil,
    questions: ConversationQuestions = .init()
  ) async -> ConversationQuestions {
    await prepareLatest(history.messages)
    guard !Task.isCancelled else { return .init() }
    return await worker.questions(
      in: history, threadID: threadID, previous: previous, questions: questions)
  }

  func prepareLatest(_ messages: [ChatMessage]) async {
    // Prepare the landing viewport before publication; older rows are prepared on demand.
    let currentGeneration = generation
    for message in messages.suffix(4).reversed() {
      guard !Task.isCancelled, generation == currentGeneration else { return }
      _ = await content(for: message.text)
    }
  }

  func clear() {
    diagrams = MessageMermaidRenderer()
    unitMeasurements.clear()
    worker = MarkdownWorker(baseURL: baseURL)
    generation = UUID()
    for task in inFlight.values { task.cancel() }
    inFlight.removeAll()
    for task in planTasks.values { task.cancel() }
    planTasks.removeAll()
    entries.removeAll()
    totalCost = 0
  }
}

private actor MarkdownWorker {
  let baseURL: URL

  init(baseURL: URL) { self.baseURL = baseURL }

  func renderPlan(
    _ content: AttributedString, source: String, context: MessageRenderPlan.Context
  ) -> MessageRenderPlan {
    MessageRenderPlan(content: content, source: source, context: context)
  }

  func questions(
    in history: ChatHistory, threadID: String, previous: ChatHistory?,
    questions: ConversationQuestions
  ) -> ConversationQuestions {
    // Ordinary progress appends events. Rebuild on replacement or revocation.
    let old = previous?.messages ?? []
    let extending = history.messages.starts(with: old)
    var result = extending ? questions : ConversationQuestions()
    var runID = extending ? old.last?.runID : nil
    for message in history.messages.dropFirst(extending ? old.count : 0) {
      if Task.isCancelled { return .init() }
      if message.role != .assistant || message.runID != runID { result.retire() }
      runID = message.runID
      guard message.role == .assistant, message.text.contains("/elicitation/") else { continue }
      let blocks = MessageActionBody.blocks(
        parse(message.text), webURL: baseURL, threadID: threadID, permissionMember: nil)
      result.include(message, blocks: blocks)
    }
    return result
  }

  func parse(_ text: String) -> AttributedString {
    guard !Task.isCancelled else { return AttributedString(text) }
    // Foundation drops imageURL for an image inside a link. Source positions let us recover
    // that image node without scanning code/HTML or changing the authored outer destination.
    let tracksImages = text.contains("![")
    let tracksVisuals = text.contains("mermaid") || text.contains("html-preview")
    let tracksTimes = text.range(of: "<time", options: .caseInsensitive) != nil
    guard
      var content = try? AttributedString(
        markdown: text, including: \.textual,
        options: .init(
          appliesSourcePositionAttributes: tracksImages || tracksVisuals || tracksTimes),
        baseURL: baseURL)
    else {
      return AttributedString(text)
    }
    if tracksImages {
      for run in content.runs {
        guard run.imageURL != nil || run.link != nil,
          run.inlinePresentationIntent?.contains(.code) != true,
          let position = run.markdownSourcePosition, let range = Range(position, in: text),
          text[range].hasPrefix("![")
        else { continue }
        if run.imageURL == nil,
          let image = try? AttributedString(
            markdown: String(text[range]), including: \.textual, baseURL: baseURL),
          let url = image.runs.first?.imageURL
        {
          content[run.range].imageURL = url
        }
        if let size = text[range].firstMatch(of: #/\s"([1-9][0-9]{0,6})x([1-9][0-9]{0,6})"\s*\)$/#),
          let width = Double(size.1), let height = Double(size.2)
        {
          content[run.range][MessageImageRatio.self] = CGFloat(width / height)
        }
      }
    }
    if tracksTimes { content = MessageTime.recognizingElements(in: content, source: text) }
    if !tracksVisuals { content.markdownSourcePosition = nil }
    content = content.repairingEmphasizedAutolinks()
    shortenCommitHashes(in: &content)
    return content
  }

  /// A full commit hash in inline code is wider than a phone line and breaks mid-hash.
  /// Show the 7-character short form Git and GitHub use; Copy still yields the full source.
  private func shortenCommitHashes(in content: inout AttributedString) {
    var ranges: [Range<AttributedString.Index>] = []
    for run in content.runs where run.inlinePresentationIntent?.contains(.code) == true {
      let value = content[run.range].characters
      if value.count >= 20 && value.count <= 64
        && value.allSatisfy({ $0.isHexDigit && !$0.isUppercase })
      {
        ranges.append(run.range)
      }
    }
    for range in ranges.reversed() {
      let value = String(content[range].characters)
      let attributes = content[range].runs.first?.attributes ?? AttributeContainer()
      content.replaceSubrange(
        range, with: AttributedString(String(value.prefix(7)), attributes: attributes))
    }
  }
}

struct PreparedMessageParser: MarkupParser {
  let content: AttributedString
  /// Short inline code drawn as web-style chips. Off under VoiceOver, which would read the
  /// chip's attachment as an image instead of its code.
  var drawsInlineCode = false
  var timeFormat = MessageTime.format(locale: .current, timeZone: .current)

  func attributedString(for input: String) throws -> AttributedString {
    let localized = MessageTime.localized(content, format: timeFormat)
    return drawsInlineCode ? localized.withInlineCodeChips() : localized
  }
}

extension AttributedString {
  /// Foundation's bare-address links run to the next space, so in
  /// `**https://example.com/**（见下）` the link takes the closing `**` and the Chinese after
  /// it, and opens a page that does not exist. An address ends at the first non-ASCII
  /// character, and GFM leaves trailing `*`, `_` and `~` out of it; those markers go back to
  /// the emphasis they close, so the link opens the page and reads bold.
  func repairingEmphasizedAutolinks() -> AttributedString {
    struct Repair {
      let start: Int
      let length: Int
      let address: Int
      let markers: String
      let url: URL
      let opens: Bool
    }
    var repairs: [Repair] = []
    for run in runs {
      guard let url = run.link, run.inlinePresentationIntent?.contains(.code) != true else {
        continue
      }
      let text = String(self[run.range].characters)
      // Only a bare address: its text is the link itself.
      guard url.absoluteString.removingPercentEncoding == text else { continue }
      let ascii = String(text.prefix(while: \.isASCII))
      let markers = String(ascii.reversed().prefix(while: { "*_~".contains($0) }).reversed())
      let address = String(ascii.dropLast(markers.count))
      guard address.count < text.count, address.count > "https://".count,
        let target = URL(string: address)
      else { continue }
      let start = characters.distance(from: startIndex, to: run.range.lowerBound)
      var opens = false
      if !markers.isEmpty, start >= markers.count {
        let before = characters.index(run.range.lowerBound, offsetBy: -markers.count)
        opens = String(characters[before..<run.range.lowerBound]) == markers
      }
      repairs.append(
        Repair(
          start: start, length: text.count, address: address.count, markers: markers,
          url: target, opens: opens))
    }
    guard !repairs.isEmpty else { return self }
    var repaired = self
    // Last first, so the offsets of the earlier links still hold.
    for repair in repairs.reversed() {
      func index(_ offset: Int) -> AttributedString.Index {
        repaired.characters.index(repaired.startIndex, offsetBy: offset)
      }
      let addressEnd = repair.start + repair.address
      repaired[index(addressEnd)..<index(repair.start + repair.length)].link = nil
      if repair.opens {
        repaired.removeSubrange(index(addressEnd)..<index(addressEnd + repair.markers.count))
      }
      let link = index(repair.start)..<index(addressEnd)
      repaired[link].link = repair.url
      guard repair.opens else { continue }
      var intent = repaired[link].inlinePresentationIntent ?? []
      switch repair.markers {
      case "**", "__": intent.insert(.stronglyEmphasized)
      case "*", "_": intent.insert(.emphasized)
      default: intent.insert(.strikethrough)
      }
      repaired[link].inlinePresentationIntent = intent
      repaired.removeSubrange(index(repair.start - repair.markers.count)..<index(repair.start))
    }
    return repaired
  }
}
