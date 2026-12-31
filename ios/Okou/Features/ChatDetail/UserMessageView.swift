import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// User-authored text stays literal; structured parts retain their order and identity.
struct UserMessageView<SendingIndicator: View>: View {
  let message: ChatMessage
  let webURL: URL
  let viewer: MessageAttachmentStore
  let loadsAttachments: Bool
  let voicePlayback: VoiceClipPlayback
  var followingImages: [ChatMessageAttachment] = []
  var sendTransition: ConversationSendTransition?
  @ViewBuilder let sendingIndicator: () -> SendingIndicator

  private var document: ChatUserMessage {
    message.userMessage ?? ChatUserMessage(parts: [.init(type: "text", text: message.text)])
  }

  var body: some View {
    let files = message.attachments.filter { !$0.isVoiceRecording }
    let parts = document.transcriptBodyParts
    let voiceIDs = message.attachments.filter(\.isVoiceRecording).map(\.id)
    let hasBody = !parts.isEmpty
    let playback = loadsAttachments ? voicePlayback : nil
    let bubbleInset: CGFloat = 14
    VStack(alignment: .trailing, spacing: OkouSpace.sm) {
      if let annotation = document.annotation {
        UserMessageAnnotation(part: annotation, webURL: webURL)
      }
      let templates = document.leadingTemplates.compactMap(\.templateReference)
      if !files.isEmpty || !voiceIDs.isEmpty || !templates.isEmpty {
        UserMessageBubbleLayout {
          VStack(alignment: .trailing, spacing: OkouSpace.sm) {
            ForEach(Array(templates.enumerated()), id: \.offset) { _, part in
              SentTemplateCard(part: part)
            }
            if !files.isEmpty {
              MessageAttachmentsView(
                attachments: message.attachments + followingImages, viewer: viewer,
                loadsThumbnail: loadsAttachments,
                omitsVoiceRecordings: true)
            }
            if !voiceIDs.isEmpty {
              let style: VoiceClipControl.Style = files.isEmpty && !hasBody ? .full : .compact
              MessageVoicePlayer(fileIDs: voiceIDs, style: style, playback: playback)
                .id(voiceIDs).id(style)
            }
          }
          if !hasBody { sendingIndicator() }
        }
      }
      if hasBody {
        UserMessageBubbleLayout {
          UserMessageBody(
            parts: parts, webURL: webURL,
            sourceTitle: document.annotation?.isForwardedChat == true
              ? document.annotation?.titleSnapshot : nil
          )
          .padding(bubbleInset)
          .background(OkouColor.gray200, in: RoundedRectangle(cornerRadius: OkouRadius.chat))
          .background {
            SendMotionBubbleAnchor(messageID: message.id, transition: sendTransition)
          }
          .opacity(sendTransition?.hidesBubbleID == message.id ? 0 : 1)
          sendingIndicator().padding(.top, bubbleInset)
        }
      }
    }
    .frame(maxWidth: .infinity, alignment: .trailing)
  }

}

struct UserMessageSendingIndicator: View {
  let sentAt: Date
  @ScaledMetric(relativeTo: .body) private var lineHeight: CGFloat = 20
  @State private var isVisible = false

  var body: some View {
    ProgressView()
      .controlSize(.mini)
      .tint(OkouColor.mutedForeground)
      .frame(height: lineHeight)
      .opacity(isVisible ? 1 : 0)
      .accessibilityLabel("Sending…")
      .accessibilityHidden(!isVisible)
      .task {
        let remaining = sentAt.addingTimeInterval(2).timeIntervalSinceNow
        if remaining > 0 { try? await Task.sleep(for: .seconds(remaining)) }
        if !Task.isCancelled { isVisible = true }
      }
  }
}

/// The mounted indicator observes confirmation even while scrolling defers a new row snapshot.
struct ConversationSendingIndicator: View {
  let messageID: String
  let conversation: ConversationStore
  @ResolvedValue private var pending: [ConversationStore.PendingMessage]?

  init(messageID: String, conversation: ConversationStore) {
    self.messageID = messageID
    self.conversation = conversation
    _pending = ResolvedValue(conversation.pendingMessages)
  }

  var body: some View {
    if let message = (pending ?? conversation.pending).first(where: { $0.id == messageID }),
      !message.needsRetry
    {
      UserMessageSendingIndicator(sentAt: message.createdAt)
    }
  }
}

private struct UserMessageBody: View {
  let parts: [ChatUserMessage.Part]
  let webURL: URL
  let sourceTitle: String?

  private struct Group: Identifiable {
    let id: Int
    var parts: [ChatUserMessage.Part]
    var isFeedback: Bool { parts.first?.type == "feedback" }
  }

  private var groups: [Group] {
    var groups: [Group] = []
    for (index, part) in parts.enumerated() {
      if let previous = groups.last,
        previous.isFeedback == (part.type == "feedback"),
        !previous.isFeedback || previous.parts.first?.source == part.source
      {
        groups[groups.count - 1].parts.append(part)
      } else {
        groups.append(Group(id: index, parts: [part]))
      }
    }
    return groups
  }

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.md) {
      ForEach(groups) { group in
        if group.isFeedback {
          VStack(alignment: .leading, spacing: OkouSpace.ten) {
            Text(feedbackHeading(group.parts)).font(.okou(.caption)).foregroundStyle(
              OkouColor.mutedForeground)
            ForEach(Array(group.parts.enumerated()), id: \.offset) { index, part in
              if index > 0 { Divider() }
              Text(part.quote ?? "")
                .textSelection(.enabled).foregroundStyle(OkouColor.mutedForeground)
                .padding(.leading, OkouSpace.md)
                .overlay(alignment: .leading) {
                  Rectangle().fill(OkouColor.borderOnFill).frame(width: 2)
                }
              UserMessageInlineText(parts: part.note ?? [], webURL: webURL)
            }
          }
        } else {
          UserMessageInlineText(parts: group.parts, webURL: webURL)
        }
      }
    }
  }

  private func feedbackHeading(_ parts: [ChatUserMessage.Part]) -> String {
    if let sourceTitle { return "Quoted from \(sourceTitle)" }
    if case .mail(_, let status, _)? = parts.first?.source {
      return status == .draft ? "Feedback on email draft" : "Feedback on sent email"
    }
    return parts.count == 1 ? "Quoted passage" : "Quoted passages"
  }
}

@MainActor
struct UserMessageInlineText: View {
  let parts: [ChatUserMessage.Part]
  let webURL: URL
  private static let links = try? NSDataDetector(
    types: NSTextCheckingResult.CheckingType.link.rawValue)

  var body: some View {
    Text(content).textSelection(.enabled)
  }

  var content: AttributedString {
    parts.reduce(into: AttributedString()) { result, part in
      var text = Self.linkedText(for: part, webURL: webURL)
      if part.isInlineReference {
        text.foregroundColor = OkouColor.foreground
        text.font = .okou(.body).weight(.medium)
        text.backgroundColor = OkouColor.muted
      }
      result.append(text)
    }
  }

  static func linkedText(for part: ChatUserMessage.Part, webURL: URL) -> AttributedString {
    var text = AttributedString(part.displayText)
    switch part.type {
    case "text":
      for match in Self.links?.matches(
        in: part.displayText, range: NSRange(part.displayText.startIndex..., in: part.displayText)
      ) ?? [] {
        if let url = match.url, ["http", "https"].contains(url.scheme?.lowercased() ?? ""),
          !ChatComputerAuthorizationAction.isRetiredLink(url, webURL: webURL),
          let range = Range(match.range, in: part.displayText),
          let start = AttributedString.Index(range.lowerBound, within: text),
          let end = AttributedString.Index(range.upperBound, within: text)
        {
          let literal = part.displayText[range].lowercased()
          guard literal.hasPrefix("https://") || literal.hasPrefix("http://") else { continue }
          if let previous = part.displayText[..<range.lowerBound].unicodeScalars.last,
            previous.isASCII && CharacterSet.alphanumerics.contains(previous)
          {
            continue
          }
          text[start..<end].link = url
        }
      }
    case "chat_thread", "project", "template":
      let path: String?
      if part.type == "chat_thread", let id = part.threadId, UUID(uuidString: id) != nil {
        path = "chats/\(id)"
      } else if part.type == "project", let id = part.projectId, UUID(uuidString: id) != nil {
        path = "projects/\(id)"
      } else {
        path = nil
      }
      if let path { text.link = webURL.appending(path: path) }
    default: break
    }
    return text
  }
}

extension ChatUserMessage.Part {
  var isInlineReference: Bool {
    [
      "chat_thread", "project", "template", "remote_device", "artifact", "workspace_file",
      "workspace_skill"
    ].contains(
      type)
  }

  func sourceURL(webURL: URL) -> URL? {
    if type == "automation" {
      guard let id = workflowId, UUID(uuidString: id) != nil else { return nil }
      return webURL.appending(path: "workflows/\(id)/automations")
    }
    if isForwardedChat, let thread = threadId, let run = runId,
      UUID(uuidString: thread) != nil, UUID(uuidString: run) != nil
    {
      var url = URLComponents(
        url: webURL.appending(path: "chats/\(thread)"), resolvingAgainstBaseURL: false)
      url?.fragment = "run-\(run)"
      return url?.url
    }
    guard let href, let url = URL(string: href),
      ["http", "https", "sms"].contains(url.scheme?.lowercased() ?? ""),
      url.scheme?.lowercased() != "sms" || kind == "agentphone"
    else { return nil }
    if kind == "discord",
      href.range(
        of: #"^https://discord\.com/channels/(?:\d+|@me)/\d+/\d+$"#,
        options: .regularExpression) == nil
    {
      return nil
    }
    return url
  }
}

private struct UserMessageAnnotation: View {
  let part: ChatUserMessage.Part
  let webURL: URL

  private var kind: String {
    if part.isForwardedChat { return "chat" }
    if part.type == "automation" { return "automation" }
    if part.kind == "feishu", part.href?.hasPrefix("https://applink.larksuite.com/") == true {
      return "lark"
    }
    return part.kind ?? "source"
  }

  private var title: String? {
    switch kind {
    case "automation": part.workflowName
    case "chat": part.titleSnapshot
    case "mcp": part.clientName ?? "MCP"
    case "slack": "Slack"
    case "discord": "Discord"
    case "wechat": "WeChat"
    case "feishu": "Feishu"
    case "lark": "Lark"
    case "teams": "Microsoft Teams"
    case "telegram": "Telegram"
    case "github": "GitHub"
    case "agentphone": "iMessage"
    default: nil
    }
  }

  private var symbol: String {
    switch kind {
    case "automation": "workflow"
    case "chat": "circle-user-round"
    case "mcp": "puzzle"
    case "github": "code"
    default: "messages-square"
    }
  }

  var body: some View {
    Group {
      if let title {
        if let destination = part.sourceURL(webURL: webURL) {
          Link(destination: destination) {
            label(title, linked: true).accessibilityHint(
              kind == "chat" ? "Open chat" : "Open source")
          }
        } else {
          label(title, linked: false)
        }
      }
    }
    .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
    .accessibilityIdentifier("user-message-origin-\(kind)")
  }

  private var usesChevron: Bool { kind == "automation" || kind == "chat" }

  private func label(_ title: String, linked: Bool) -> some View {
    HStack(spacing: OkouSpace.six) {
      if [
        "slack", "discord", "wechat", "feishu", "lark", "teams", "telegram", "github", "agentphone"
      ].contains(kind) {
        Image("MessageSource-\(kind)")
          .renderingMode(kind == "github" || kind == "slack" ? .template : .original)
          .resizable().scaledToFit().frame(width: 15, height: 15)
      } else {
        OkouIcon(symbol, size: OkouIconSize.reference)
      }
      Text(title).lineLimit(1)
      if linked {
        OkouIcon(usesChevron ? "chevron-right" : "arrow-up-right", size: OkouIconSize.accessory)
      }
    }
    .padding(.horizontal, OkouSpace.six).padding(.vertical, OkouSpace.xs)
  }
}
