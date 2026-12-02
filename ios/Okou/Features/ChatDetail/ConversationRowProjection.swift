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
  /// The follow-up for this render's key, which ChatDetailView also resolves.
  var followup: ChatRecommendedFollowupSource?
  var stacksImages = false
  var timeline = ConversationTimeline()
  private var history: ChatHistory { transcript.history ?? .empty }

  var rows: [ConversationCollectionRow] {
    let rows = timeline.rows(contents, items: window.items, latestRunID: history.latestRunID)
    guard stacksImages else { return rows }
    var result: [ConversationCollectionRow] = []
    var previousImage: ChatMessage?
    for var row in rows {
      let image = Self.imageOnlyMessage(in: row)
      if let image, let previousImage,
        timeline.calendar.isDate(image.createdAt, inSameDayAs: previousImage.createdAt)
      {
        result[result.count - 1].imageContinuations.append(image)
        result[result.count - 1].stacksImages = true
      } else {
        row.stacksImages =
          (row.message?.attachments.count ?? 0) > 1
          || row.message?.role == .assistant || row.isShareSelection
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
          // A provider's own error line from the same short run belongs inside the failure
          // card, so the reader sees one explanation instead of two that may disagree.
          var showsAvatar = !continuesGroup
          var topSpacing = spacing
          var providerMessage: String?
          if case .message(let previous, let previousAvatar, let previousSpacing, _, _, _, _, _) =
            result.last,
            isProviderMessage(previous, failure: message, in: items)
          {
            result.removeLast()
            showsAvatar = previousAvatar
            providerMessage = previous.text
            topSpacing = previousSpacing
          }
          result.append(
            .failure(
              message, conversation.failureState(failure, models: models),
              showsAvatar: showsAvatar, topSpacing: topSpacing, providerMessage: providerMessage))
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
            case .failure(let status, _, _, _, _) where status.runID == runID:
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
    if let completion = transcript.completion {
      let source = models?.snapshot.usesFollowupPlaceholder == true ? nil : followup
      rows.append(
        .finished(
          label: timeline.finishedLabel(
            completion, followups: source, finishedAt: history.latestRunFinishAt),
          followups: source, showsAvatar: statusNeedsAvatar))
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

  /// The only output of a run that then failed, short and on one line, is the provider's error.
  private func isProviderMessage(
    _ message: ChatMessage, failure: ChatMessage, in items: [ConversationItem]
  ) -> Bool {
    guard message.role == .assistant, message.failure == nil, message.attachments.isEmpty,
      let runID = message.runID, runID == failure.runID,
      message.text.count <= 400, !message.text.contains("\n")
    else { return false }
    // Billing cards supply their own explanation. Keep an actual partial answer in the transcript.
    if failure.failure?.billingReason != nil,
      ChatFailure.BillingReason(diagnostic: message.text) == nil
    {
      return false
    }
    for item in items {
      if case .work(let section, _) = item, section.anchorMessageID == message.id {
        return section.stepCount == 0
      }
    }
    return true
  }
}
