import SwiftUI

/// The new-chat greeting as the web draws it: the Okou avatar and a rotating tagline laid out as
/// one native text paragraph whose locale-segmented words arrive one by one (opacity, an 8 pt blur
/// and a 14 pt rise over 720 ms, 70 ms apart with total stagger capped at 560 ms).
struct NewChatGreeting: View {
  let text: String
  @State private var revealed = false
  @State private var elapsed: Double = 0
  @State private var finished = false
  @State private var animationGeneration = 0
  @State private var entranceStartedAt: ContinuousClock.Instant?
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.workspaceChatPresentation) private var presentation

  private var canReveal: Bool {
    presentation.map { $0.allowsFocus && !$0.isTransitioning } ?? true
  }

  private var settled: Bool {
    finished && revealed
  }

  var body: some View {
    let shouldAnimate = !reduceMotion && !settled
    let segments = shouldAnimate ? NewChatGreetingSegments.ranges(in: text) : []
    let step = NewChatGreetingSegments.stepDuration(segmentCount: segments.count)
    // Stacked on one centre line: it stays tidy at every width and greeting length.
    VStack(spacing: OkouSpace.md) {
      OkouAvatar(size: OkouAvatarSize.greeting, label: "Okou")
        .modifier(
          GreetingAvatarEntrance(
            revealed: revealed, settled: settled, reduceMotion: reduceMotion))
      greetingText(shouldAnimate: shouldAnimate, segments: segments, stepDuration: step)
    }
    .onChange(of: canReveal, initial: true) { _, ready in
      guard ready, !revealed else { return }
      startEntrance(segmentCount: segments.count)
    }
    .onChange(of: text) { _, newText in
      guard revealed, !finished, !reduceMotion else { return }
      advanceEntrance(segmentCount: NewChatGreetingSegments.ranges(in: newText).count)
    }
    .onChange(of: reduceMotion) { _, reduced in
      guard reduced, revealed else { return }
      finished = true
    }
  }

  @ViewBuilder
  private func greetingText(
    shouldAnimate: Bool, segments: [Range<String.Index>], stepDuration: Double
  ) -> some View {
    let content = shouldAnimate ? attributedText(segments: segments) : Text(verbatim: text)
    let base =
      content
      .font(.okou(.title2).weight(.semibold))
      .foregroundStyle(OkouColor.foreground)
      .multilineTextAlignment(.center)
      .fixedSize(horizontal: false, vertical: true)
    if shouldAnimate {
      base
        .textRenderer(GreetingTextRenderer(elapsed: elapsed, stepDuration: stepDuration))
        .accessibilityLabel(Text(verbatim: text))
    } else {
      base.opacity(revealed ? 1 : 0)
    }
  }

  private func attributedText(segments: [Range<String.Index>]) -> Text {
    guard let first = segments.first else { return Text(verbatim: text) }
    var combined = Text(verbatim: String(text[first]))
      .customAttribute(GreetingSegmentIndex(index: 0))
    for offset in 1..<segments.count {
      let piece = Text(verbatim: String(text[segments[offset]]))
        .customAttribute(GreetingSegmentIndex(index: offset))
      combined = Text("\(combined)\(piece)")
    }
    return combined
  }

  private func startEntrance(segmentCount: Int) {
    revealed = true
    if reduceMotion {
      finished = true
      return
    }
    advanceEntrance(segmentCount: segmentCount)
  }

  private func advanceEntrance(segmentCount: Int) {
    let step = NewChatGreetingSegments.stepDuration(segmentCount: segmentCount)
    let totalDuration = OkouMotion.greetingWordDuration + Double(segmentCount) * step
    if entranceStartedAt != nil, abs(totalDuration - elapsed) < 0.0001 {
      return
    }
    let now = ContinuousClock.now
    let startedAt = entranceStartedAt ?? now
    entranceStartedAt = startedAt
    let delta = now - startedAt
    let currentElapsed = max(
      0,
      Double(delta.components.seconds) + Double(delta.components.attoseconds) * 1e-18)
    let remaining = max(0, totalDuration - currentElapsed)
    guard remaining > 0 else {
      elapsed = totalDuration
      finished = true
      return
    }
    animationGeneration += 1
    let generation = animationGeneration
    withAnimation(.linear(duration: remaining)) {
      elapsed = totalDuration
    } completion: {
      if animationGeneration == generation {
        finished = true
      }
    }
  }
}

/// Lossless word-level segmentation for greeting entrance timing using Foundation word boundaries
/// (no extra framework dependency). Trailing punctuation and whitespace bind to the preceding word,
/// opening punctuation binds to the next word, and hyphenated compounds stay intact.
enum NewChatGreetingSegments {
  static let maxStaggerSpan: Double = 0.56

  static func stepDuration(segmentCount: Int) -> Double {
    guard segmentCount > 0 else { return OkouMotion.greetingWordStep }
    let defaultSpan = Double(segmentCount) * OkouMotion.greetingWordStep
    return defaultSpan <= maxStaggerSpan
      ? OkouMotion.greetingWordStep
      : maxStaggerSpan / Double(segmentCount)
  }

  static func ranges(in text: String) -> [Range<String.Index>] {
    guard !text.isEmpty else { return [] }
    var wordRanges: [Range<String.Index>] = []
    text.enumerateSubstrings(
      in: text.startIndex..<text.endIndex,
      options: [.byWords, .substringNotRequired]
    ) { _, substringRange, _, _ in
      wordRanges.append(substringRange)
    }
    guard !wordRanges.isEmpty else { return [text.startIndex..<text.endIndex] }

    var segments: [Range<String.Index>] = []
    segments.reserveCapacity(wordRanges.count)
    var segmentStart = text.startIndex
    for index in wordRanges.indices {
      if index == wordRanges.count - 1 {
        segments.append(segmentStart..<text.endIndex)
      } else {
        let gapStart = wordRanges[index].upperBound
        let gapEnd = wordRanges[index + 1].lowerBound
        if isCompoundHyphenGap(in: text, from: gapStart, to: gapEnd) {
          continue
        }
        let split = splitIndex(in: text, from: gapStart, to: gapEnd)
        segments.append(segmentStart..<split)
        segmentStart = split
      }
    }
    return segments
  }

  private static func isCompoundHyphenGap(
    in text: String, from start: String.Index, to end: String.Index
  ) -> Bool {
    guard start < end, text.index(after: start) == end else { return false }
    switch text[start] {
    case "-", "\u{2010}", "\u{2011}":
      return true
    default:
      return false
    }
  }

  private static func splitIndex(
    in text: String, from gapStart: String.Index, to gapEnd: String.Index
  ) -> String.Index {
    var split = gapEnd
    while split > gapStart {
      let previous = text.index(before: split)
      if isOpeningPunctuation(text[previous]) {
        split = previous
      } else {
        break
      }
    }
    return split
  }

  private static func isOpeningPunctuation(_ character: Character) -> Bool {
    if character == "¿" || character == "¡" { return true }
    guard let scalar = character.unicodeScalars.first else { return false }
    switch scalar.properties.generalCategory {
    case .openPunctuation, .initialPunctuation:
      return true
    default:
      return false
    }
  }
}

private struct GreetingSegmentIndex: TextAttribute {
  let index: Int
}

private struct GreetingTextRenderer: TextRenderer {
  var elapsed: Double
  let stepDuration: Double

  var animatableData: Double {
    get { elapsed }
    set { elapsed = newValue }
  }

  var displayPadding: EdgeInsets {
    let halo = OkouMotion.greetingWordBlur * 2
    return EdgeInsets(
      top: halo,
      leading: halo,
      bottom: halo + OkouMotion.greetingWordRise,
      trailing: halo)
  }

  func draw(layout: Text.Layout, in ctx: inout GraphicsContext) {
    for line in layout {
      for run in line {
        let index = run[GreetingSegmentIndex.self]?.index ?? 0
        let delay = Double(index + 1) * stepDuration
        let raw = min(max((elapsed - delay) / OkouMotion.greetingWordDuration, 0), 1)
        let entered = OkouMotion.greetingWordCurve.value(at: raw)
        guard entered > 0 else { continue }
        var copy = ctx
        copy.opacity *= entered
        let remaining = 1 - entered
        let rise = remaining * OkouMotion.greetingWordRise
        if rise > 0 {
          copy.translateBy(x: 0, y: rise)
        }
        let blur = remaining * OkouMotion.greetingWordBlur
        if blur >= OkouMotion.greetingWordBlurFloor {
          copy.addFilter(.blur(radius: blur))
        }
        copy.draw(run)
      }
    }
  }
}

private struct GreetingAvatarEntrance: ViewModifier {
  let revealed: Bool
  let settled: Bool
  let reduceMotion: Bool

  func body(content: Content) -> some View {
    let staticAppearance = settled || reduceMotion
    content
      .opacity(revealed ? 1 : 0)
      .blur(radius: revealed || staticAppearance ? 0 : OkouMotion.greetingWordBlur)
      .offset(y: revealed || staticAppearance ? 0 : OkouMotion.greetingWordRise)
      .animation(staticAppearance ? nil : OkouMotion.greetingWord, value: revealed)
  }
}

/// The web's rotating new-chat taglines, in display order.
enum NewChatTagline {
  static func text(index: Int, name: String?) -> String {
    guard let name, !name.isEmpty else {
      let taglines = [
        String(localized: "Welcome back."), String(localized: "What's the move?"),
        String(localized: "Good to see you."), String(localized: "What's on your mind?"),
        String(localized: "Ready to roll?"), String(localized: "Ready to build something?"),
        String(localized: "What are we working on?")
      ]
      return taglines[abs(index) % taglines.count]
    }
    let taglines = [
      String(localized: "Welcome back, \(name)."),
      String(localized: "What's the move, \(name)?"),
      String(localized: "Good to see you, \(name)."),
      String(localized: "What's on your mind, \(name)?"),
      String(localized: "Another win today, \(name)?"),
      String(localized: "Ready to build, \(name)?"),
      String(localized: "\(name) has entered the chat."),
      String(localized: "Saved your seat, \(name)."),
      String(localized: "Let's make today count, \(name)."),
      String(localized: "Coffee's ready, \(name)."),
      String(localized: "Knew you'd come back, \(name)."),
      String(localized: "What's cooking, \(name)?"),
      String(localized: "New ideas today, \(name)?"),
      String(localized: "Right on time, \(name)."),
      String(localized: "What are we working on, \(name)?"),
      String(localized: "The usual, \(name)?")
    ]
    return taglines[abs(index) % taglines.count]
  }
}
