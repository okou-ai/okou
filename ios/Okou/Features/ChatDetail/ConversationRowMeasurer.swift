import ChatDomain
import SwiftUI
import Textual

struct ConversationMeasurementInput<Content: View> {
  let controller: UIViewController
  let source: ConversationCollectionView<Content>
  let defersHostedMeasurement: Bool
}

struct ConversationMeasurementLayout {
  let width: CGFloat
  let category: UIContentSizeCategory
  let environment: ConversationHeightDiskCache.Layout
}

@MainActor
final class ConversationRowMeasurer<Content: View> {
  func prepareMissingRows(
    _ missing: [ConversationCollectionRow], source: ConversationCollectionView<Content>,
    layout: ConversationMeasurementLayout,
    preparedMeasurements initial: [String: ConversationMeasurementCache.Measurement],
    isCurrent: @escaping @MainActor () -> Bool
  ) async -> (
    measurements: [String: ConversationMeasurementCache.Measurement],
    settledHeights: [ConversationHeightDiskCache.Key: Double]
  )? {
    typealias Measurement = ConversationMeasurementCache.Measurement
    typealias Measurer = ConversationRowMeasurer<Content>
    let width = layout.width
    let category = layout.category
    let environment = layout.environment
    guard let traits = input()?.controller.traitCollection else { return nil }
    var preparedMeasurements = initial
    let disk = ConversationHeightDiskCache.shared
    var keys: [String: ConversationHeightDiskCache.Key] = [:]
    var warmed = Set<String>()
    #if DEBUG || STAGING
      let probeStart = CACurrentMediaTime()
      var probeWarmEnd = probeStart
    #endif
    if let namespace = source.measurements.namespace, missing.count <= 64 {
      let layout = Measurer.diskLayout(width: width, traits: traits)
      for row in missing {
        guard let message = row.message, message.role == .assistant else { continue }
        await prepareMarkdown(row)
        guard !Task.isCancelled, isCurrent() else { return nil }
        warmed.insert(row.id)
      }
      #if DEBUG || STAGING
        probeWarmEnd = CACurrentMediaTime()
      #endif
      for row in missing {
        keys[row.id] = Measurer.diskKey(
          for: row, namespace: namespace, layout: layout, source: source)
      }
      if !keys.isEmpty {
        let heights = await disk.heights(for: keys)
        guard !Task.isCancelled, isCurrent() else { return nil }
        for row in missing {
          if let height = heights[row.id] {
            preparedMeasurements[row.id] = Measurement(
              row: row, width: width, category: category, environment: environment,
              height: height, diskKey: keys[row.id])
          }
        }
      }
    }
    let unmeasured = missing.filter { preparedMeasurements[$0.id] == nil }
    #if DEBUG || STAGING
      let probeDiskEnd = CACurrentMediaTime()
      PerfTrace.note(
        "measure_prep rows=\(missing.count) cached=\(missing.count - unmeasured.count) warm_ms=\(String(format: "%.2f", (probeWarmEnd - probeStart) * 1000)) disk_ms=\(String(format: "%.2f", (probeDiskEnd - probeWarmEnd) * 1000))"
      )
    #endif
    guard
      let hosted = await measureHosted(
        unmeasured, width: width, warmed: warmed, isCurrent: isCurrent)
    else { return nil }
    var settledHeights: [ConversationHeightDiskCache.Key: Double] = [:]
    for result in hosted {
      let key = result.settled ? keys[result.row.id] : nil
      if let key { settledHeights[key] = result.height }
      preparedMeasurements[result.row.id] = Measurement(
        row: result.row, width: width, category: category, environment: environment,
        height: result.height, diskKey: key)
    }
    guard !Task.isCancelled, isCurrent() else { return nil }
    return (preparedMeasurements, settledHeights)
  }

  private var markdownLookahead: Task<Void, Never>?
  private let input: @MainActor () -> ConversationMeasurementInput<Content>?

  init(input: @escaping @MainActor () -> ConversationMeasurementInput<Content>?) {
    self.input = input
  }

  static func diskLayout(width: CGFloat, traits: UITraitCollection)
    -> ConversationHeightDiskCache.Layout
  {
    ConversationHeightDiskCache.Layout(
      width: width, scale: traits.displayScale,
      category: traits.preferredContentSizeCategory.rawValue,
      direction: traits.layoutDirection.rawValue,
      legibility: traits.legibilityWeight.rawValue,
      style: traits.userInterfaceStyle.rawValue, locale: Locale.current.identifier,
      renderer: Self.rendererVersion)
  }

  static func diskKey(
    for row: ConversationCollectionRow, namespace: [String],
    layout: ConversationHeightDiskCache.Layout, source: ConversationCollectionView<Content>
  ) -> ConversationHeightDiskCache.Key? {
    // Collapsed work only changes the row when it leaves deliverables beneath the answer.
    guard
      case .message(
        let message, let avatar, let spacing, nil, false, let work, let actions, let sources
      ) = row.content,
      source.addsNoDeliverables(sources, below: message),
      message.attachments.isEmpty, message.modelChange == nil, message.inputError == nil,
      !message.isError, message.role != .system
    else { return nil }
    var text = message.text
    if message.role == .user, let document = message.userMessage {
      let parts = document.bodyParts
      guard document.annotation == nil, parts.count == 1, let part = parts.first,
        part.type == "text"
      else { return nil }
      text = part.displayText
    } else if message.role == .assistant {
      guard
        source.markdown.cachedPlan(for: text, context: source.renderContext(message))?
          .hasStableHeight == true
      else { return nil }
    }
    var variant = namespace
    if row.stacksImages { variant.append("image-stacks") }
    // The message actions add a fixed-height bar, so rows that show them keep separate heights.
    if actions { variant.append("message-actions") }
    return ConversationHeightDiskCache.Key(
      namespace: variant, id: row.id,
      text: text, role: message.role.rawValue,
      showsAvatar: avatar, spacing: spacing, workHistory: work, layout: layout)
  }

  /// Measures rows in offscreen hosts until each height repeats on two consecutive passes.
  ///
  /// A pass mounts a few new hosts while earlier hosts keep settling, so later rows start
  /// without waiting for a whole group of earlier rows to settle.
  private func measureHosted(
    _ rows: [ConversationCollectionRow], width: CGFloat, warmed: Set<String>,
    isCurrent: @escaping @MainActor () -> Bool
  ) async -> [ConversationHostedHeight]? {
    var queue = rows[...]
    var live: [ConversationMeasurementHost] = []
    var results: [ConversationHostedHeight] = []
    defer { for host in live { host.unmount() } }
    #if DEBUG || STAGING
      let probe = HostedMeasureProbe(rows: rows.count, label: "pipelined")
      var probeOutcome = "cancelled"
      defer {
        probe.finish(unsettled: results.filter { !$0.settled }.count, outcome: probeOutcome)
      }
    #endif
    measuring: while !queue.isEmpty || !live.isEmpty {
      #if DEBUG || STAGING
        probe.passStarted()
        let probeLiveBefore = live.count
      #endif
      if !queue.isEmpty, live.count < HostedMeasurementLimits.liveHosts {
        // Scrolling defers mounting new hosts as well as measuring them.
        if input()?.defersHostedMeasurement == true {
          guard await waitForMeasurementFrame(), isCurrent() else { return nil }
        }
        var mounted = 0
        while mounted < HostedMeasurementLimits.newHostsPerPass,
          live.count < HostedMeasurementLimits.liveHosts, let row = queue.popFirst()
        {
          if !warmed.contains(row.id) {
            await prepareMarkdown(row)
            guard !Task.isCancelled, isCurrent() else { return nil }
          }
          guard let host = mount(row, width: width) else { break measuring }
          live.append(host)
          mounted += 1
        }
      }
      // Textual populates its initial state and nested overflow geometry after mounting.
      // Later asynchronous attachment growth is measured separately by visible cells.
      #if DEBUG || STAGING
        let probeLive = live.count
        probe.waitStarted(live: probeLive, mounted: probeLive - probeLiveBefore)
      #endif
      guard await waitForMeasurementFrame(), isCurrent() else { return nil }
      #if DEBUG || STAGING
        probe.sizeStarted()
      #endif
      guard let scale = input()?.controller.traitCollection.displayScale else { break }
      var settling: [ConversationMeasurementHost] = []
      for host in live {
        let size = host.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude))
        host.record(Self.pixelHeight(size.height, scale: scale))
        if host.isSettled || host.passes >= HostedMeasurementLimits.passLimit {
          results.append(host.retire())
        } else {
          settling.append(host)
        }
      }
      live = settling
      #if DEBUG || STAGING
        probe.passEnded(retired: probeLive - live.count, queued: queue.count)
      #endif
    }
    #if DEBUG || STAGING
      probeOutcome = "done"
    #endif
    return results
  }

  private func mount(
    _ row: ConversationCollectionRow, width: CGFloat
  ) -> ConversationMeasurementHost? {
    guard let input = input() else { return nil }
    let parent = input.controller
    let source = input.source
    let unitSession: MessageUnitMeasurements.Session?
    if case .message(let answer, _, _, _, _, false, _, _) = row.content,
      answer.role == .assistant
    {
      unitSession = MessageUnitMeasurements.Session(
        cache: source.markdown.unitMeasurements,
        layout: Self.diskLayout(width: width, traits: parent.traitCollection))
    } else {
      unitSession = nil
    }
    let host = UIHostingController(
      rootView: source.content(row, nil)
        .environment(\.messageUnitMeasurement, unitSession)
        .fixedSize(horizontal: false, vertical: true))
    // System bars must not contribute to intrinsic row sizes in the offscreen measurement host.
    host.safeAreaRegions = []
    parent.addChild(host)
    host.view.isUserInteractionEnabled = false
    host.view.accessibilityElementsHidden = true
    host.view.frame = CGRect(x: -width * 2, y: 0, width: width, height: 1)
    parent.view.addSubview(host.view)
    host.didMove(toParent: parent)
    return ConversationMeasurementHost(
      row: row, controller: host, unitSession: unitSession,
      fittingSize: { host.sizeThatFits(in: $0) })
  }

  func waitForMeasurementFrame() async -> Bool {
    repeat {
      await conversationLayoutFrame()
      guard !Task.isCancelled else { return false }
    } while input()?.defersHostedMeasurement == true
    return true
  }

  /// Measures outgoing plain text and its footer without mounting temporary SwiftUI trees.
  func immediateMeasurements(
    for missing: [ConversationCollectionRow], layout: ConversationMeasurementLayout
  ) -> [String: ConversationMeasurementCache.Measurement]? {
    guard let input = input(), let transition = input.source.sendTransition,
      transition.hidesBubbleID != nil,
      missing.allSatisfy({
        Self.supportsImmediateMeasurement($0, sendMessageID: transition.messageID)
      })
    else { return nil }
    var result: [String: ConversationMeasurementCache.Measurement] = [:]
    for (row, height) in zip(missing, measureImmediately(missing, width: layout.width)) {
      result[row.id] = ConversationMeasurementCache.Measurement(
        row: row, width: layout.width, category: layout.category, environment: layout.environment,
        height: height)
    }
    return result
  }

  private static func supportsImmediateMeasurement(
    _ row: ConversationCollectionRow, sendMessageID: String?
  ) -> Bool {
    switch row.content {
    case .message(let message, _, _, let pendingRetry, _, _, _, let sources):
      message.id == sendMessageID && sources.isEmpty
        && pendingRetry != true && message.role == .user && message.attachments.isEmpty
        && message.modelChange == nil && message.inputError == nil
        && message.userMessage?.parts.allSatisfy { $0.type == "text" } == true
    case .footer: true
    default: false
    }
  }

  private func measureImmediately(
    _ rows: [ConversationCollectionRow], width: CGFloat
  ) -> [CGFloat] {
    guard let input = input() else { return [] }
    let traitCollection = input.controller.traitCollection
    let contentWidth = ConversationCollectionRow.contentWidth(for: width)
    return rows.map { row in
      switch row.content {
      case .message(let message, _, let topSpacing, _, _, _, _, _):
        let font = OkouTypography.font(forTextStyle: .body, compatibleWith: traitCollection)
        let text = NSAttributedString(string: message.text, attributes: [.font: font])
        let size = text.boundingRect(
          with: CGSize(width: (contentWidth - 40) * 0.85 - 28, height: .greatestFiniteMagnitude),
          options: [.usesLineFragmentOrigin, .usesFontLeading], context: nil)
        return Self.pixelHeight(
          size.height + 28 + topSpacing, scale: traitCollection.displayScale)
      case .footer(let state, let showsAvatar):
        return Self.footerHeight(state: state, showsAvatar: showsAvatar, traits: traitCollection)
      default:
        preconditionFailure("Only outgoing plain text and its footer use immediate metrics")
      }
    }
  }

  static func footerHeight(
    state: ChatExecutionState, showsAvatar: Bool, traits: UITraitCollection
  ) -> CGFloat {
    Self.pixelHeight(
      ConversationFooterView.measuredHeight(for: state, showsAvatar: showsAvatar, traits: traits),
      scale: traits.displayScale)
  }

  static func pixelHeight(_ height: CGFloat, scale: CGFloat) -> CGFloat {
    max(1, ceil(height * scale) / scale)
  }

  func prepareMarkdown(_ row: ConversationCollectionRow) async {
    guard let input = input() else { return }
    let source = input.source
    guard let message = row.message,
      message.role == .assistant || (message.role == .user && message.userMessage == nil)
    else { return }
    _ = await source.markdown.renderPlan(
      for: message.text, context: source.renderContext(message))
    guard !Task.isCancelled else { return }
    if case .message(_, _, _, _, _, _, _, let collapsedWorkSources) = row.content {
      for hiddenSource in collapsedWorkSources {
        _ = await source.markdown.content(for: hiddenSource)
        guard !Task.isCancelled else { return }
      }
    }
  }

  private static var rendererVersion: String {
    let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? ""
    return build + "/upstream-render-units-2/"
      + ProcessInfo.processInfo.operatingSystemVersionString
  }

  func prepareEarlierMarkdown() {
    guard let input = input() else { return }
    let source = input.source
    markdownLookahead?.cancel()
    markdownLookahead = nil
    let messages = source.earlierMessages().lazy.filter { $0.role == .assistant }.suffix(10)
    guard !messages.isEmpty else { return }
    let requests = Array(messages.reversed()).map { ($0.text, source.renderContext($0)) }
    let markdown = source.markdown
    markdownLookahead = Task(priority: .utility) {
      for (text, context) in requests {
        guard !Task.isCancelled else { return }
        _ = await markdown.renderPlan(for: text, context: context)
      }
    }
  }

  func close() {
    markdownLookahead?.cancel()
    markdownLookahead = nil
  }
}

/// Bounds for pipelined offscreen row measurement.
private enum HostedMeasurementLimits {
  /// New hosts mounted per pass, which bounds the layout work a single pass starts.
  static let newHostsPerPass = 4
  /// Hosts alive at once, which bounds retained views even in an expanded history.
  static let liveHosts = 12
  /// Passes after which a row keeps its latest height without counting as settled.
  static let passLimit = 30
}

/// The latest height of one offscreen row and whether it repeated on consecutive passes.
private struct ConversationHostedHeight {
  let row: ConversationCollectionRow
  let height: CGFloat
  let settled: Bool
}

/// An offscreen measurement host that is sized on every pass until its height repeats.
@MainActor
private final class ConversationMeasurementHost {
  let row: ConversationCollectionRow
  private let controller: UIViewController
  private let unitSession: MessageUnitMeasurements.Session?
  private let fittingSize: @MainActor (CGSize) -> CGSize
  private(set) var passes = 0
  private var height: CGFloat = 0
  private var repeats = 0
  private var isMounted = true

  /// A height settles after it repeats on two consecutive passes.
  var isSettled: Bool { repeats >= 2 }

  init(
    row: ConversationCollectionRow, controller: UIViewController,
    unitSession: MessageUnitMeasurements.Session?,
    fittingSize: @escaping @MainActor (CGSize) -> CGSize
  ) {
    self.row = row
    self.controller = controller
    self.unitSession = unitSession
    self.fittingSize = fittingSize
  }

  func sizeThatFits(_ size: CGSize) -> CGSize { fittingSize(size) }

  func record(_ next: CGFloat) {
    repeats = passes > 0 && next == height ? repeats + 1 : 0
    height = next
    passes += 1
    controller.view.frame.size.height = next
    controller.view.layoutIfNeeded()
  }

  /// Releases the host; settled unit sizes become reusable by later hosts.
  func retire() -> ConversationHostedHeight {
    if isSettled { unitSession?.commit() }
    unmount()
    return ConversationHostedHeight(row: row, height: height, settled: isSettled)
  }

  func unmount() {
    guard isMounted else { return }
    isMounted = false
    controller.willMove(toParent: nil)
    controller.view.removeFromSuperview()
    controller.removeFromParent()
  }
}
