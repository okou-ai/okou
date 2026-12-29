import ChatData
import ChatDomain
import SwiftUI
import Textual

/// A temporary body or deliverable placeholder must not replace a settled row height.
struct MessagePreparationPending: PreferenceKey {
  static let defaultValue = false

  static func reduce(value: inout Bool, nextValue: () -> Bool) {
    value = value || nextValue()
  }
}

struct MessageActionContext: Hashable, Sendable {

  let threadID: String
  let isStreaming: Bool
  let mediaGalleryEnabled: Bool
  let attachmentEventID: String?
  let separatesQuestions: Bool

  init(
    threadID: String, isStreaming: Bool = false, mediaGalleryEnabled: Bool = false,
    attachmentEventID: String? = nil, separatesQuestions: Bool = false
  ) {
    self.threadID = threadID
    self.isStreaming = isStreaming
    self.mediaGalleryEnabled = mediaGalleryEnabled
    self.attachmentEventID = attachmentEventID
    self.separatesQuestions = separatesQuestions
  }
}

struct MessageBodyView: View, Equatable {
  let text: String
  let baseURL: URL
  let markdown: MessageMarkdownCache
  let actionContext: MessageActionContext?
  let connectorActions: ConnectorActionStore?
  let permissionActions: PermissionActionRegistry?
  let approvals: ApprovalCardRegistry?
  let artifacts: MessageArtifactStore?
  let artifactGroup: MessageArtifactGroup?
  let loadsActions: Bool
  let loadsDiagrams: Bool
  let leadingProseInset: CGFloat
  @Environment(\.openURL) private var openURL
  @Environment(\.messageUnitMeasurement) private var unitMeasurement
  private struct Request: Hashable {
    let source: String
    let context: MessageRenderPlan.Context
  }

  private let request: Request
  private let cachedPlan: MessageRenderPlan?
  @State private var prepared: (request: Request, plan: MessageRenderPlan)?

  init(
    text: String, baseURL: URL, markdown: MessageMarkdownCache,
    actionContext: MessageActionContext? = nil, connectorActions: ConnectorActionStore? = nil,
    permissionActions: PermissionActionRegistry? = nil, approvals: ApprovalCardRegistry? = nil,
    artifacts: MessageArtifactStore? = nil, artifactGroup: MessageArtifactGroup? = nil,
    loadsActions: Bool = false, loadsDiagrams: Bool = true, leadingProseInset: CGFloat = 0
  ) {
    self.text = text
    self.baseURL = baseURL
    self.markdown = markdown
    self.actionContext = actionContext
    self.connectorActions = connectorActions
    self.permissionActions = permissionActions
    self.approvals = approvals
    self.artifacts = artifacts
    self.artifactGroup = artifactGroup
    self.loadsActions = loadsActions
    self.loadsDiagrams = loadsDiagrams
    self.leadingProseInset = leadingProseInset
    let context = MessageRenderPlan.Context(
      webURL: baseURL, action: connectorActions == nil ? nil : actionContext,
      permissionMember: permissionActions?.member, artifacts: artifacts)
    let request = Request(source: text, context: context)
    self.request = request
    // A reconfigured host can keep its old State. Supply this request's plan as input too.
    let cached = markdown.cachedPlan(for: text, context: context)
    cachedPlan = cached
    _prepared = State(initialValue: cached.map { (request, $0) })
  }

  nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
    lhs.text == rhs.text && lhs.baseURL == rhs.baseURL && lhs.markdown === rhs.markdown
      && lhs.actionContext == rhs.actionContext && lhs.connectorActions === rhs.connectorActions
      && lhs.permissionActions === rhs.permissionActions && lhs.approvals === rhs.approvals
      && lhs.artifacts === rhs.artifacts && lhs.artifactGroup == rhs.artifactGroup
      && lhs.loadsActions == rhs.loadsActions
      && lhs.loadsDiagrams == rhs.loadsDiagrams
      && lhs.leadingProseInset == rhs.leadingProseInset
      && (lhs.cachedPlan != nil) == (rhs.cachedPlan != nil)
  }

  private var currentPlan: MessageRenderPlan? {
    if let cachedPlan { return cachedPlan }
    guard let prepared else { return nil }
    if prepared.request == request { return prepared.plan }
    // Only an append to this same streaming reply can keep the previous display.
    guard request.context.action?.isStreaming == true,
      prepared.request.context == request.context, text.hasPrefix(prepared.request.source)
    else { return nil }
    return prepared.plan
  }

  var body: some View {
    let plan = currentPlan
    let preparing = cachedPlan == nil && prepared?.request != request
    Group {
      if let plan {
        MessageRenderUnitView(
          unit: plan.root, message: self, resources: plan.resources,
          measurement: plan.hasIndependentUnits ? unitMeasurement : nil)
      } else if request.context.action != nil && text.contains("html-preview") {
        MessageHTMLPlaceholder()
      } else if request.context.action?.isStreaming == true {
        OkouThinkingMark().padding(.leading, leadingProseInset)
      } else {
        ProgressView().controlSize(.small).padding(.leading, leadingProseInset)
      }
    }
    .transformPreference(MessagePreparationPending.self) { pending in
      pending = pending || preparing
    }
    // Keep overrides closest to the content; the bundled style sets the same environment keys.
    .textual.tableStyle(.overflow)
    .modifier(OkouMarkdownStyle())
    .textual.imageAttachmentLoader(
      MessageImageLoader(baseURL: baseURL, artifacts: artifacts, loadsContent: loadsActions)
    )
    .textual.textSelection(.enabled)
    .frame(maxWidth: .infinity, alignment: .leading)
    .environment(
      \.openURL,
      OpenURLAction { url in
        guard ["https", "http", "mailto"].contains(url.scheme?.lowercased() ?? "") else {
          return .discarded
        }
        if let artifacts, let resource = artifacts.resource(url.absoluteString) {
          artifacts.open(
            resource, images: plan?.resources ?? [], group: artifactGroup)
        } else {
          // Markdown links can retain a base URL. System dispatch needs the
          // resolved standalone destination, even when absoluteString is valid.
          openURL(url.absoluteURL)
        }
        return .handled
      }
    )
    .task(id: request) {
      guard prepared?.request != request else { return }
      if let cachedPlan {
        prepared = (request, cachedPlan)
        return
      }
      // A memory warning can invalidate the cache generation while this view is still mounted.
      while !Task.isCancelled {
        guard let plan = await markdown.renderPlan(for: request.source, context: request.context)
        else { continue }
        guard !Task.isCancelled else { return }
        prepared = (request, plan)
        return
      }
    }
  }
}

private struct MessageRenderUnitView: View {
  let unit: MessageRenderPlan.Unit
  let message: MessageBodyView
  let resources: [ChatArtifact]
  let measurement: MessageUnitMeasurements.Session?
  /// VoiceOver reads inline code as text; the drawn chips are for sighted reading.
  @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
  @Environment(\.locale) private var locale
  @Environment(\.timeZone) private var timeZone

  var body: some View {
    if let measurement, let key = unit.sizeKey {
      if let size = measurement.size(for: key) {
        Color.clear.frame(width: size.width, height: size.height)
      } else {
        content.onGeometryChange(for: CGSize.self) {
          $0.size
        } action: { size in
          measurement.observe(size, for: key)
        }
      }
    } else {
      content
    }
  }

  @ViewBuilder private var content: some View {
    switch unit {
    case .group(let units, let spacing):
      VStack(alignment: .leading, spacing: spacing) {
        ForEach(units.indices, id: \.self) { index in
          MessageRenderUnitView(
            unit: units[index], message: message, resources: resources, measurement: measurement)
        }
      }
    case .markdown(let fragment, _):
      let timeFormat = MessageTime.format(locale: locale, timeZone: timeZone)
      StructuredText(
        message.text,
        parser: PreparedMessageParser(
          content: fragment, drawsInlineCode: !voiceOver, timeFormat: timeFormat)
      )
      .id(fragment)
      .id(voiceOver)
      .id(timeFormat)
      .padding(.leading, message.leadingProseInset)
      .environment(\.assistantProseLeadingInset, message.leadingProseInset)
    case .connector(.confirmation(let url, let attemptID)):
      Link(destination: url) {
        ChatCardSummary(
          title: String(localized: "Connect account"),
          icon: ConnectorConfirmationLogo(
            attemptID: attemptID, approvals: message.loadsActions ? message.approvals : nil),
          subtitle: nil,
          status: String(localized: "Open in browser"))
      }
      .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
      .accessibilityIdentifier("connector-action-card")
    case .connector(.action(let action)):
      if let store = message.connectorActions {
        ConnectorActionCard(action: action, store: store, loadsState: message.loadsActions)
      }
    case .permission(let action):
      if let store = message.permissionActions {
        PermissionActionCard(store: store.card(action), loadsState: message.loadsActions)
      }
    case .permissionBatch(let action):
      if let store = message.permissionActions {
        PermissionBatchCard(store: store.card(action), loadsState: message.loadsActions)
      }
    case .unavailablePermission:
      ChatCardHeader(
        title: String(localized: "Permission request unavailable"), icon: "shield-alert"
      ) {
        EmptyView()
      }
      .padding(.horizontal, OkouSpace.lg)
      .padding(.vertical, OkouSpace.md)
      .frame(maxWidth: .infinity, minHeight: 88, alignment: .leading)
      .modifier(ChatCardSurface())
    case .gmailAttachment(let request):
      if let approvals = message.approvals, let connectors = message.connectorActions,
        let store = approvals.gmailAttachment(request, connectors: connectors)
      {
        GmailAttachmentCard(store: store, loadsState: message.loadsActions)
          .id(ObjectIdentifier(store))
      }
    case .mailDraft(let id):
      if let approvals = message.approvals {
        MailDraftCard(
          store: approvals.mailDraft(id),
          loadsState: message.loadsActions)
      }
    case .mailDraftBatch(let action):
      if let approvals = message.approvals {
        MailDraftBatchEntry(
          action: action, approvals: approvals, loadsState: message.loadsActions
        )
        .id(action.batchID)
        .id(ObjectIdentifier(approvals))
      } else {
        MailDraftBatchWebLink(action: action)
      }
    case .computerAuthorization(let action):
      if let approvals = message.approvals {
        ComputerAuthorizationCard(
          store: approvals.computer(action), loadsState: message.loadsActions)
      }
    case .browserSession(let action):
      if let approvals = message.approvals {
        BrowserSessionCard(
          store: approvals.browserSession(action), loadsState: message.loadsActions)
      }
    case .browserUserAction(let action):
      if let approvals = message.approvals {
        BrowserUserActionCard(
          store: approvals.browserUserAction(action), loadsState: message.loadsActions)
      }
    case .elicitation(let form):
      if message.actionContext?.isStreaming == true {
        ChatCardSummary(
          title: String(localized: "Loading request…"), icon: "file-text",
          subtitle: nil, status: nil, showsDisclosure: false)
      } else if let form, let store = message.approvals?.elicitation(form) {
        ElicitationCard(store: store, loadsState: message.loadsActions)
          .id(ObjectIdentifier(store))
      } else {
        ElicitationUnavailableCard()
      }
    case .bankingAction(let action):
      if let approvals = message.approvals {
        BankingActionCard(store: approvals.banking(action), loadsState: message.loadsActions)
      }
    case .walletAction(let action):
      if let approvals = message.approvals {
        WalletActionCard(store: approvals.wallet(action), loadsState: message.loadsActions)
      }
    case .subscriptionReset(let action):
      if let approvals = message.approvals {
        SubscriptionResetCard(
          store: approvals.subscriptionReset(action), loadsState: message.loadsActions)
      }
    case .planUpgrade(let action):
      if let approvals = message.approvals {
        PlanUpgradeCard(store: approvals.planUpgrade(action), loadsState: message.loadsActions)
      }
    case .remoteDeviceApproval(let action):
      if let card = message.approvals?.remoteDevice(action) {
        RemoteDeviceApprovalCard(store: card, loadsState: message.loadsActions)
      }
    case .result(let card):
      if let viewer = message.artifacts {
        card.view(
          viewer: viewer, images: resources, group: message.artifactGroup,
          loadsContent: message.loadsActions)
      }
    case .table(let table):
      MessageTableView(table: table).equatable()
    case .htmlPreview(let code, let original, let size):
      if let code {
        MessageHTMLPreview(
          code: code, original: original, artifacts: message.artifacts,
          size: size, loadsContent: message.loadsDiagrams
        )
        .id(code)
      } else {
        MessageHTMLPlaceholder()
      }
    case .diagram(let code, let original):
      MessageMermaidView(
        code: code, original: original, renderer: message.markdown.diagrams,
        loadsContent: message.loadsDiagrams
      )
      .id(code)
    }
  }
}

private struct MessageImageLoader: AttachmentLoader {
  let baseURL: URL
  let artifacts: MessageArtifactStore?
  let loadsContent: Bool

  private var loader: some AttachmentLoader { .image(relativeTo: baseURL) }

  func attachment(
    for url: URL, text: String, environment: ColorEnvironmentValues
  ) async throws -> some Textual.Attachment {
    let resolved = URL(string: url.absoluteString, relativeTo: baseURL)?.absoluteURL ?? url
    guard ["https", "http"].contains(resolved.scheme?.lowercased() ?? "") else {
      throw URLError(.unsupportedURL)
    }
    if let artifacts, let resource = await artifacts.resource(resolved.absoluteString) {
      guard loadsContent else { throw CancellationError() }
      let card = try await artifacts.card(resource, thumbnail: true)
      guard let data = card.thumbnail else { throw APIClientError.invalidResponse }
      let temporary = FileManager.default.temporaryDirectory.appendingPathComponent(
        UUID().uuidString + ".png")
      try data.write(to: temporary)
      defer { try? FileManager.default.removeItem(at: temporary) }
      let erase: (any Textual.Attachment) -> AnyAttachment = AnyAttachment.init
      return erase(
        try await loader.attachment(for: temporary, text: text, environment: environment))
    }
    let erase: (any Textual.Attachment) -> AnyAttachment = AnyAttachment.init
    return erase(try await loader.attachment(for: resolved, text: text, environment: environment))
  }
}

#Preview("Markdown message") {
  ScrollView {
    MessageBodyView(
      text: """
        # A complete answer

        A paragraph with **bold**, *italic*, `inline code`, and a [safe link](/chats).

        ## Next steps

        1. Review the result.
        2. Run the example:
           - Keep the input unchanged.
           - Compare the output.

        > A quoted explanation can contain **formatting** too.

        | Feature | Result |
        | --- | --- |
        | Headings and lists | Native layout |
        | Tables and code | Horizontal scrolling when needed |

        ```swift
        let answer = "Hello, Okou"
        print(answer)
        ```
        """,
      baseURL: URL(string: "https://app.okou.ai")!,
      markdown: MessageMarkdownCache(baseURL: URL(string: "https://app.okou.ai")!)
    )
    .padding(OkouSpace.xl)
  }
}
