import ChatData
import Foundation
import Textual

/// Small presentation seam: Markdown keeps its attributed structure around native card slots.
/// Further action families can add a slot without taking over the Markdown renderer or list.
enum MessageActionBody {
  enum Block: Equatable {
    case markdown(AttributedString)
    case chatAction(UUID, URL)
    case connector(ChatConnectorAction)
    case permission(ChatPermissionAction)
    case permissionBatch(ChatPermissionBatchAction)
    case unavailablePermission(String)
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
  }

  static func approvalBlock(_ value: String, webURL: URL) -> Block? {
    guard let link = ChatActionLink(value, webURL: webURL) else { return nil }
    return .chatAction(link.id, link.url)
  }

  static func blocks(
    _ content: AttributedString, webURL: URL, threadID: String,
    permissionMember: WorkspaceMemberID?, isStreaming: Bool = false,
    gmailAttachment: ChatGmailAttachmentRequest? = nil
  )
    -> [Block]
  {
    var blocks: [Block] = []
    var cursor = content.startIndex
    for run in content.runs {
      guard run.imageURL == nil, run.inlinePresentationIntent?.contains(.code) != true,
        run.presentationIntent?.components.contains(where: { component in
          switch component.kind {
          case .codeBlock, .table, .tableRow, .tableCell, .tableHeaderRow: true
          default: false
          }
        }) != true
      else { continue }
      let candidates: [(Range<AttributedString.Index>, String)]
      if let link = run.link {
        candidates = [(run.range, link.absoluteString)]
      } else {
        let text = String(content[run.range].characters)
        // Bare form links can end immediately before prose, including CJK punctuation.
        // Keep explicit Markdown destinations and other actions' queries intact.
        let matches = text.ranges(
          of:
            #/
            (?:https?://[^\s/?\#<>"`]+)?/elicitation/[^\s<>"`'()（）【】《》「」『』“”‘’，。；：！？、]+
            | (?:https?://|/actions/)[^\s<>"`\'()（）【】《》「」『』“”‘’，。；：！？、]+
            /#
        )
        candidates = matches.map { range in
          let raw = String(text[range])
          let value =
            raw.trimmingCharacters(in: CharacterSet(charactersIn: ".,;!"))
          let start = content.characters.index(
            run.range.lowerBound,
            offsetBy: text.distance(from: text.startIndex, to: range.lowerBound))
          let end = content.characters.index(start, offsetBy: value.count)
          return (start..<end, value)
        }
      }
      for (range, value) in candidates {
        guard range.lowerBound >= cursor else { continue }
        let block: Block
        if let approval = approvalBlock(value, webURL: webURL) {
          block = approval
        } else if ChatElicitation.trustedURL(value, webURL: webURL) != nil {
          guard !isStreaming,
            run.link != nil || standaloneActionURL(content, before: range.lowerBound),
            let form = ChatElicitation(value: value, webURL: webURL, threadID: threadID),
            form.isChatQuestion
          else { continue }
          block = .elicitation(form)
        } else if let action = otherAction(value, webURL: webURL, threadID: threadID) {
          block = action
        } else {
          continue
        }
        guard
          let (prose, end) = precedingProse(
            for: block, in: content, from: cursor, range: range, isStreaming: isStreaming)
        else { continue }
        if !prose.characters.isEmpty { blocks.append(.markdown(prose)) }
        if blocks.last != block { blocks.append(block) }
        cursor = end
      }
    }
    if cursor < content.endIndex { blocks.append(.markdown(AttributedString(content[cursor...]))) }
    return blocks
  }

  private static func precedingProse(
    for block: Block, in content: AttributedString, from cursor: AttributedString.Index,
    range: Range<AttributedString.Index>, isStreaming: Bool
  ) -> (AttributedString, AttributedString.Index)? {
    var prose = AttributedString(content[cursor..<range.lowerBound])
    guard case .chatAction = block else { return (prose, range.upperBound) }
    let end: AttributedString.Index
    if let (link, labelRange) = content[range.lowerBound...].runs[\.link].first, let link {
      // Only the written label identifies which account to choose. Preserve all styled runs.
      var label = AttributedString(content[labelRange])
      if String(label.characters) != link.absoluteString {
        label.link = nil
        prose += label
        return (prose, labelRange.upperBound)
      }
      end = labelRange.upperBound
    } else {
      guard standaloneActionURL(content, before: range.lowerBound) else { return nil }
      end = range.upperBound
    }
    // Foundation may already have linked a bare URL. A period at the stream
    // tail alone does not prove that the next chunk cannot extend its query.
    if isStreaming {
      let suffix = content[end...].characters.drop(while: { ".,;!".contains($0) })
      guard let next = suffix.first, next.isWhitespace || ")]}>）】》」』，。；：！？、".contains(next)
      else { return nil }
    }
    return (prose, end)
  }

  private static func otherAction(_ value: String, webURL: URL, threadID: String)
    -> Block?
  {
    if let action = ChatBrowserUserActionLink.parse(value, webURL: webURL, threadID: threadID) {
      return .browserUserAction(action)
    }
    if let action = ChatBrowserSessionAction.parse(value, webURL: webURL) {
      return .browserSession(action)
    }
    if let action = ChatPlanUpgradeAction.parse(value, webURL: webURL) {
      return .planUpgrade(action)
    }
    return nil
  }

  /// Bare action URLs must not be embedded in markup, identifiers, or another origin's path.
  private static func standaloneActionURL(
    _ content: AttributedString, before index: AttributedString.Index
  ) -> Bool {
    let prefix = content[..<index]
    guard !permissionURLIsInMarkup(String(prefix.characters)) else { return false }
    // Foundation joins paragraph characters without a separator; the previous paragraph's
    // trailing punctuation is not a prefix of this bare URL.
    if prefix.runs.last?.presentationIntent != content[index...].runs.first?.presentationIntent {
      return true
    }
    return prefix.characters.last.map({ $0.isWhitespace || permissionURLDelimiter($0) }) != false
  }

  private static func permissionURLDelimiter(_ character: Character) -> Bool {
    if character.unicodeScalars.last?.value == 0x20E3 { return true }
    guard !"-./\\_*;~=&%+@#?".contains(character),
      let scalar = character.unicodeScalars.first
    else { return false }
    switch scalar.properties.generalCategory {
    case .dashPunctuation, .closePunctuation, .finalPunctuation, .initialPunctuation,
      .otherPunctuation, .openPunctuation, .mathSymbol, .otherSymbol:
      return true
    default: return false
    }
  }

  private static func permissionURLIsInMarkup(_ prefix: String) -> Bool {
    var inTag = false
    var quote: Character?
    for index in prefix.indices {
      let character = prefix[index]
      if inTag {
        if let delimiter = quote {
          if character == delimiter { quote = nil }
        } else if character == "\"" || character == "'" {
          quote = character
        } else if character == ">" {
          inTag = false
        }
      } else if character == "<" {
        let next = prefix.index(after: index)
        if next < prefix.endIndex {
          let initial = prefix[next]
          inTag = initial.isLetter || initial == "!" || initial == "/"
        }
      }
    }
    return inTag
  }
}
