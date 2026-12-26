import ChatData
import ChatDomain
import Foundation
import Textual

struct MessageRenderPlan: Sendable {
  struct Context: Hashable, Sendable {
    struct ArtifactOrigin: Hashable, Sendable {
      let webURL: URL
      let apiURL: URL

      func resource(_ value: String) -> ChatArtifact? {
        ChatArtifactReference.parse(value, webURL: webURL, apiURL: apiURL)
      }
    }

    let webURL: URL
    let action: MessageActionContext?
    let permissionMember: WorkspaceMemberID?
    let artifacts: ArtifactOrigin?

    @MainActor
    init(
      webURL: URL, action: MessageActionContext?, permissionMember: WorkspaceMemberID?,
      artifacts: MessageArtifactStore?
    ) {
      self.webURL = webURL
      self.action = action
      self.permissionMember = permissionMember
      self.artifacts = artifacts.map { .init(webURL: $0.webURL, apiURL: $0.apiURL) }
    }
  }

  indirect enum Unit: Sendable {
    case group([Unit], spacing: CGFloat)
    case markdown(AttributedString, stableHeight: Bool)
    case connector(ChatConnectorAction)
    case permission(ChatPermissionAction)
    case permissionBatch(ChatPermissionBatchAction)
    case unavailablePermission
    case gmailAttachment(ChatGmailAttachmentRequest)
    case mailDraft(String)
    case mailDraftBatch(ChatMailDraftBatchAction)
    case computerAuthorization(ChatComputerAuthorizationAction)
    case browserSession(ChatBrowserSessionAction)
    case browserUserAction(ChatBrowserUserActionLink)
    case elicitation(ChatElicitation?)
    case bankingAction(ChatBankingAction)
    case walletAction(ChatWalletAction)
    case subscriptionReset(ChatSubscriptionResetAction)
    case planUpgrade(ChatPlanUpgradeAction)
    case remoteDeviceApproval(ChatRemoteDeviceApprovalAction)
    case result(MessageArtifactBody.Card)
    case diagram(code: String, original: AttributedString)
    case htmlPreview(code: String?, original: AttributedString, size: MessageHTMLPreviewSize)
    case table(MessageTable)

    var hasStableHeight: Bool {
      switch self {
      case .group(let children, _):
        children.allSatisfy(\.hasStableHeight)
      case .markdown(_, let stableHeight): stableHeight
      case .result(let card):
        // The disk height key does not distinguish galleries from plain artifact tiles.
        card.gallery == nil
      case .table:
        // Only tables without attachments or local times are lifted out of Markdown.
        true
      case .connector, .permission, .permissionBatch, .unavailablePermission, .mailDraft,
        .mailDraftBatch, .gmailAttachment,
        .computerAuthorization, .browserSession,
        .browserUserAction, .elicitation, .bankingAction, .walletAction, .subscriptionReset,
        .planUpgrade,
        .remoteDeviceApproval, .diagram, .htmlPreview:
        false
      }
    }

    var hasIndependentUnits: Bool {
      guard case .group(let children, _) = self else { return false }
      return children.count > 1 || children.first?.hasIndependentUnits == true
    }

    var sizeKey: SizeKey? {
      switch self {
      case .markdown(let content, true) where content.characters.prefix(4_097).count <= 4_096:
        .markdown(content)
      case .result(let card) where card.stack == nil && card.gallery == nil:
        .artifact(card.resource, label: card.label)
      case .table(let table): .table(table)
      default: nil
      }
    }
  }

  enum SizeKey: Hashable {
    case markdown(AttributedString)
    case artifact(ChatArtifact, label: String)
    case table(MessageTable)
  }

  let root: Unit
  let resources: [ChatArtifact]
  let hasStableHeight: Bool
  let hasIndependentUnits: Bool

  init(content parsed: AttributedString, source: String, context: Context) {
    let streaming = context.action?.isStreaming == true
    let content = streaming ? Self.streamingPrefix(parsed) : parsed
    if let artifacts = context.artifacts {
      resources = MessageArtifactBody.resources(content, resolve: artifacts.resource)
    } else {
      resources = []
    }
    if let action = context.action {
      let attachment = action.attachmentEventID.flatMap {
        ChatGmailAttachmentRequest(source: source, threadID: action.threadID, eventID: $0)
      }
      let units = MessageActionBody.blocks(
        content, webURL: context.webURL, threadID: action.threadID,
        permissionMember: context.permissionMember, isStreaming: action.isStreaming,
        gmailAttachment: attachment
      ).compactMap { block -> Unit? in
        switch block {
        case .markdown(let fragment):
          guard Self.hasText(fragment) else { return nil }
          return Self.artifactUnits(fragment, source: source, context: context)
        case .connector(let action): return .connector(action)
        case .permission(let action): return .permission(action)
        case .permissionBatch(let action): return .permissionBatch(action)
        case .unavailablePermission: return .unavailablePermission
        case .gmailAttachment(let request): return .gmailAttachment(request)
        case .mailDraft(let id): return .mailDraft(id)
        case .mailDraftBatch(let action): return .mailDraftBatch(action)
        case .computerAuthorization(let action): return .computerAuthorization(action)
        case .browserSession(let action): return .browserSession(action)
        case .browserUserAction(let action): return .browserUserAction(action)
        case .elicitation(let form):
          return action.separatesQuestions && form?.isChatQuestion == true
            ? nil : .elicitation(form)
        case .bankingAction(let action): return .bankingAction(action)
        case .walletAction(let action): return .walletAction(action)
        case .subscriptionReset(let action): return .subscriptionReset(action)
        case .planUpgrade(let action): return .planUpgrade(action)
        case .remoteDeviceApproval(let action): return .remoteDeviceApproval(action)
        }
      }
      root = .group(units, spacing: 12)
    } else {
      root = Self.artifactUnits(content, source: source, context: context)
    }
    // A partial paragraph can be shorter than the durable message with the same source.
    hasStableHeight = !streaming && root.hasStableHeight
    hasIndependentUnits = root.hasIndependentUnits
  }

  /// Foundation treats an unfinished bold span or table header as literal prose. Hold only
  /// that suffix until the next parse, leaving completed blocks and code untouched.
  private static func streamingPrefix(_ content: AttributedString) -> AttributedString {
    guard let (intent, paragraph) = content.runs[\.presentationIntent].last,
      case .paragraph? = intent?.components.first?.kind
    else { return content }
    for run in content[paragraph].runs {
      guard run.link == nil, run.imageURL == nil,
        run.inlinePresentationIntent?.contains(.code) != true
      else { continue }
      let text = String(content[run.range].characters)
      if run.range.lowerBound == paragraph.lowerBound, text.first == "|" {
        return AttributedString(content[..<paragraph.lowerBound])
      }
      guard let marker = text.firstMatch(of: #/\*\*(?=\S|$)/#) else { continue }
      let start = content.characters.index(
        run.range.lowerBound,
        offsetBy: text.distance(from: text.startIndex, to: marker.range.lowerBound))
      return AttributedString(content[..<start])
    }
    return content
  }

  private static func artifactUnits(
    _ content: AttributedString, source: String, context: Context
  ) -> Unit {
    guard let origin = context.artifacts else {
      return visualUnits(content, source: source, action: context.action)
    }
    var units: [Unit] = []
    MessageArtifactBody.forEachReplyPart(
      in: content, resolve: origin.resource,
      galleryEnabled: context.action?.mediaGalleryEnabled == true,
      markdown: { units.append(visualUnits($0, source: source, action: context.action)) },
      card: { units.append(.result($0)) })
    return .group(units, spacing: 8)
  }

  private static func visualUnits(
    _ content: AttributedString, source: String, action: MessageActionContext?
  ) -> Unit {
    let blocks = MessageVisualBody.blocks(content, source: source, action: action)
    let units = blocks.map { block -> Unit in
      switch block {
      case .markdown(let fragment): tableUnits(fragment)
      case .htmlPreview(let code, let original):
        .htmlPreview(code: code, original: original, size: MessageHTMLPreviewSize())
      case .diagram(let code, let original): .diagram(code: code, original: original)
      }
    }
    return .group(units, spacing: 0)
  }

  /// Top-level tables become their own units; Textual's grid costs about 100 ms per row rebuild.
  private static func tableUnits(_ content: AttributedString) -> Unit {
    let blocks = MessageTableBody.blocks(content, liftable: stableMarkdownHeight)
    let units = blocks.compactMap { block -> Unit? in
      switch block {
      case .markdown(let fragment):
        guard blocks.count == 1 || hasText(fragment) else { return nil }
        return .markdown(fragment, stableHeight: stableMarkdownHeight(fragment))
      case .table(let table): return .table(table)
      }
    }
    // OkouSpace.lg: Web's 16 px block margin, which Textual applies only between its own blocks.
    return units.count == 1 ? units[0] : .group(units, spacing: 16)
  }

  private static func stableMarkdownHeight(_ content: AttributedString) -> Bool {
    content.runs.allSatisfy { run in
      // A timestamp can wrap differently when the phone's time zone or hour cycle changes.
      guard run[MessageTime.self] == nil, run.imageURL == nil, run.textual.emojiURL == nil,
        run.textual.attachment == nil
      else {
        return false
      }
      return run.presentationIntent?.components.allSatisfy { component in
        guard case .codeBlock(let language) = component.kind else { return true }
        return language?.lowercased() != "math" && language?.lowercased() != "mermaid"
      } != false
    }
  }

  private static func hasText(_ content: AttributedString) -> Bool {
    content.characters.contains { !$0.isWhitespace }
  }
}
