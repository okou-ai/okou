import ChatData
import ChatDomain
import SwiftUI

@MainActor
struct ConversationRowProjection {
  let conversation: ConversationStore
  /// The conversation's graph value for this render; ChatDetailView resolves it.
  let transcript: ConversationProjection.Value
  /// The render window for this render, which ChatDetailView also resolves.
  let window: ConversationPresentation.Window
  /// Whether a send is in flight, from the delivery state ChatDetailView resolves.
  let isSending: Bool
  /// The model selection's graph value for this render, which ChatDetailView also resolves.
  let models: ChatModelSelectionStore.Presentation?
  var timeline = ConversationTimeline()
  private var history: ChatHistory { transcript.history ?? .empty }

  var rows: [ConversationCollectionRow] {
    let rows = timeline.rows(contents, items: window.items, latestRunID: history.latestRunID)
    var result: [ConversationCollectionRow] = []
    var previousImage: ChatMessage?
    let previews = models?.snapshot.switches?.isEnabled("markdownHtmlPreview") == true
    let galleries = models?.snapshot.switches?.isEnabled("chatMediaGallery") == true
    for var row in rows {
      if case .footer = row.content, window.readEventID == history.readBoundary?.eventID {
        row.readEventID = window.readEventID
      }
      if let message = row.message, message.role == .assistant {
        row.isStreaming = transcript.streamed.contains { $0.eventID == message.id }
        row.htmlPreviewEnabled = previews && message.text.contains("html-preview")
        row.mediaGalleryEnabled = galleries
        row.separatesQuestions =
          transcript.chatFormsEnabled && message.text.contains("/elicitation/")
      }
      let image = Self.imageOnlyMessage(in: row)
      if let image, let previousImage,
        timeline.calendar.isDate(image.createdAt, inSameDayAs: previousImage.createdAt)
      {
        result[result.count - 1].imageContinuations.append(image)
      } else {
        result.append(row)
      }
      previousImage = image
    }
    return result
  }

  private static func imageOnlyMessage(in row: ConversationCollectionRow) -> ChatMessage? {
    guard case .message(let message, _, _, nil, _, false, _, _) = row.content,
      message.role == .user, message.text.isEmpty, message.userMessage?.annotation == nil,
      message.modelChange == nil, !message.isError, message.inputError == nil,
      !message.attachments.isEmpty, message.attachments.allSatisfy(\.isStackImage)
    else { return nil }
    return message
  }

  private var contents: [ConversationCollectionRow.Content] {
    let items = window.items
    if conversation.sharing.isSelecting {
      let sharing = conversation.sharing
      let visibleIDs = Set(items.compactMap(\.message).map(\.id))
      var rows: [ConversationCollectionRow.Content] = window.hasEarlierMessages ? [.earlier] : []
      rows += sharing.groups.filter { !$0.eventIDs.allSatisfy { !visibleIDs.contains($0) } }
        .enumerated().map { index, group in
          // The preceding row already reserves the selection background's bottom inset.
          .share(group, topSpacing: index == 0 ? OkouSpace.xl : OkouSpace.xxl - OkouSpace.sm)
        }
      return rows
    }
    var result: [ConversationCollectionRow.Content] = []
    if window.hasEarlierMessages {
      result.append(.earlier)
    }
    var answerForUsage: ChatMessage?
    for (index, item) in items.enumerated() {
      let continuesGroup = index > 0 && continues(item, after: items[index - 1])
      let spacing: CGFloat = index == 0 ? 20 : (continuesGroup ? 8 : 24)
      switch item {
      case .work(let section, let expanded):
        result.append(
          .work(section, expanded: expanded, showsAvatar: true, topSpacing: spacing))
      case .message(let message, let isWorkHistory, let collapsedWorkSources):
        if let failure = message.failure {
          var showsAvatar = !continuesGroup
          var topSpacing = spacing
          if case .message(let previous, let previousAvatar, let previousSpacing, _, _, _, _, _) =
            result.last,
            duplicatesFailure(previous, status: message, in: items)
          {
            result.removeLast()
            showsAvatar = previousAvatar
            topSpacing = previousSpacing
          }
          result.append(
            .failure(
              message, conversation.failureState(failure, models: models),
              showsAvatar: showsAvatar, topSpacing: topSpacing))
          continue
        }
        let pendingRetry = transcript.pending.first { $0.id == message.id }?.needsRetry
        let showsActions = !isWorkHistory && pendingRetry == nil && endsTurn(at: index, in: items)
        if showsActions, let runID = message.runID,
          items.dropFirst(index + 1).first == .usage(runID: runID)
        {
          answerForUsage = message
        }
        result.append(
          .message(
            message, showsAvatar: !continuesGroup, topSpacing: spacing,
            pendingRetry: pendingRetry,
            isSending: pendingRetry == true && isSending, isWorkHistory: isWorkHistory,
            showsActions: showsActions && answerForUsage == nil,
            collapsedWorkSources: collapsedWorkSources)
        )
      case .usage(let runID):
        var insertion = result.endIndex
        if answerForUsage == nil {
          while insertion > 0 {
            switch result[insertion - 1] {
            case .failure(let status, _, _, _) where status.runID == runID:
              insertion -= 1
              continue
            case .message(let status, _, _, _, _, _, _, _)
            where status.isCancelled && status.runID == runID:
              insertion -= 1
              continue
            default: break
            }
            break
          }
          if insertion > 0, insertion < result.endIndex,
            case .message(
              let answer, let avatar, let spacing, let retry, let sending, false, true, let sources) =
              result[insertion - 1], answer.runID == runID
          {
            answerForUsage = answer
            result[insertion - 1] = .message(
              answer, showsAvatar: avatar, topSpacing: spacing, pendingRetry: retry,
              isSending: sending, isWorkHistory: false, showsActions: false,
              collapsedWorkSources: sources)
          } else {
            insertion = result.endIndex
          }
        }
        result.insert(.usage(runID: runID, actionsFor: answerForUsage), at: insertion)
        answerForUsage = nil
      }
    }
    // Text still streaming from the running run, until its durable event takes the same id.
    var previousItem = items.last
    for output in transcript.streamed {
      let message = ChatMessage(
        id: output.eventID, role: .assistant, text: output.text, createdAt: output.createdAt,
        runID: output.runID, isQueued: false, isError: false)
      let item = ConversationItem.message(message)
      let continuesGroup = previousItem.map { continues(item, after: $0) } == true
      result.append(
        .message(
          message, showsAvatar: !continuesGroup, topSpacing: continuesGroup ? 8 : 24,
          pendingRetry: nil,
          isSending: false))
      previousItem = item
    }
    result.append(contentsOf: trailingRows(after: items))
    return result
  }

  private func trailingRows(after items: [ConversationItem])
    -> [ConversationCollectionRow.Content]
  {
    var rows: [ConversationCollectionRow.Content] = []
    let lastRunMessage = items.last { item in
      guard let message = item.message else { return false }
      return history.latestRunID == nil || message.runID == nil
        || message.runID == history.latestRunID
    }
    let statusNeedsAvatar = transcript.streamed.isEmpty && lastRunMessage?.role != .assistant
    if let question = transcript.pendingQuestion {
      rows.append(.question(question))
    }
    if let completion = transcript.completion {
      rows.append(
        .finished(label: timeline.finishedLabel(completion), showsAvatar: statusNeedsAvatar))
    }
    let hasOptimisticInput = transcript.pending.contains {
      !$0.needsRetry && !history.persistedEventIDs.contains($0.id)
    }
    let footerState = Self.footerState(
      executionState: history.executionState, hasOptimisticInput: hasOptimisticInput)
    let showsActivity = ConversationFooterView.showsActivity(for: footerState)
    rows.append(.footer(footerState, showsAvatar: showsActivity && statusNeedsAvatar))
    return rows
  }

  /// A pending prompt without a delivery failure starts an optimistic running footer.
  private static func footerState(
    executionState: ChatExecutionState, hasOptimisticInput: Bool
  ) -> ChatExecutionState {
    if ConversationFooterView.showsActivity(for: executionState) {
      return executionState
    }
    return hasOptimisticInput ? .running : executionState
  }

  private func continues(_ item: ConversationItem, after previous: ConversationItem) -> Bool {
    guard previous.role == item.role, !item.beginsWorkSection,
      item.message?.modelChange == nil,
      item.message?.userMessage?.annotation?.type != "automation",
      previous.message?.userMessage?.annotation?.type != "automation"
    else { return false }
    guard let message = item.message else { return true }
    switch previous {
    case .message(let before, _, _) where message.role == .user:
      return timeline.calendar.isDate(message.createdAt, inSameDayAs: before.createdAt)
    case .message(let before, _, _):
      return before.runID == message.runID || before.runID == nil || message.runID == nil
    case .usage(let runID):
      return runID == message.runID || message.runID == nil
    case .work:
      return true
    }
  }

  /// The last assistant answer of a turn gets the copy / share / open actions.
  private func endsTurn(at index: Int, in items: [ConversationItem]) -> Bool {
    guard let message = items[index].message, message.role == .assistant, !message.isError,
      !message.text.isEmpty
    else { return false }
    var next = index + 1
    while next < items.count {
      switch items[next] {
      case .usage:
        next += 1
      case .work:
        return true
      case .message(let following, let isWorkHistory, _):
        if isWorkHistory {
          next += 1
          continue
        }
        return following.role != .assistant
      }
    }
    return !history.executionState.isActive
  }

  /// An assistant message is a partial answer unless it repeats the same run's diagnostic.
  private func duplicatesFailure(
    _ message: ChatMessage, status: ChatMessage, in items: [ConversationItem]
  ) -> Bool {
    guard message.role == .assistant, message.failure == nil, message.attachments.isEmpty,
      let runID = message.runID, runID == status.runID, let failure = status.failure
    else { return false }
    if let billing = failure.billingReason {
      // The legacy billing parser reads only the headline. Preserve any additional prose.
      guard !message.text.contains(where: \.isNewline),
        ChatFailure.BillingReason(diagnostic: message.text) == billing
      else { return false }
    } else {
      guard message.text == failure.outputError else { return false }
    }
    for item in items {
      if case .work(let section, _) = item, section.anchorMessageID == message.id {
        return section.stepCount == 0
      }
    }
    return true
  }
}
