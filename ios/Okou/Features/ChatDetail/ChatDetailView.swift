import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI
import Textual

struct ChatDetailView: View {
  let conversation: ConversationStore
  let workspaceName: String?
  var didSend: (@MainActor () async -> Void)?
  let topContentInset: CGFloat
  let mentionSource: ComposerMentionSource?
  let onFirstMessagePresented: (@MainActor (String) -> Void)?
  let fork: ((ChatFeedbackSelection) -> Void)?
  private var thread: ChatThread { conversation.thread }
  @Environment(\.scenePhase) private var scenePhase
  @Environment(\.locale) private var locale
  @Environment(\.calendar) private var calendar
  @Environment(\.timeZone) private var timeZone
  @State private var localDay = Date.now
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.openURL) private var openURL
  @Environment(\.chatFeedbackClearance) private var feedbackClearance
  @Environment(\.chatFold) private var fold
  @Environment(\.chatReadingHeight) private var readingHeight
  @Environment(\.workspaceDisplay) private var display
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  @State private var scrolling: ConversationScrollCoordinator
  @State private var composerHeight: CGFloat = 0
  @State private var activityOwner = UUID()
  @State private var usageDetails: UsageDetails?
  /// The transcript's graph value, kept in the workspace session's Store.
  @ResolvedValue private var resolvedTranscript: ConversationProjection.Value?
  /// Send and failure state, kept in the workspace session's Store.
  @ResolvedValue private var resolvedDelivery: ConversationStore.Delivery?
  /// Whether a failure recovery is running, kept in the workspace session's Store.
  @ResolvedValue private var resolvedRecovery: ConversationFailureRecovery.Recovery?
  /// The render window and the scroll target, kept in the workspace session's Store.
  @ResolvedValue private var resolvedWindow: ConversationPresentation.Window?
  @ResolvedValue private var resolvedNavigation: ConversationPresentation.Navigation?
  /// History and read-mark synchronization, kept in the workspace session's Store.
  @ResolvedValue private var resolvedSync: ConversationPresentation.SyncStatus?
  /// The model selection that failure cards and follow-ups read, kept in the same Store.
  @ResolvedValue private var resolvedModels: ChatModelSelectionStore.Presentation??
  /// The follow-up requested for the latest completed user input, kept in the same Store.
  @LoadableValue private var resolvedFollowup: Loadable<ChatRecommendedFollowupSource?>

  private struct UsageDetails: Identifiable { let id: String }

  init(
    conversation: ConversationStore, workspaceName: String? = nil,
    didSend: (@MainActor () async -> Void)? = nil,
    topContentInset: CGFloat = 0,
    mentionSource: ComposerMentionSource? = nil,
    onFirstMessagePresented: (@MainActor (String) -> Void)? = nil,
    fork: ((ChatFeedbackSelection) -> Void)? = nil
  ) {
    self.conversation = conversation
    self.workspaceName = workspaceName
    self.didSend = didSend
    self.topContentInset = topContentInset
    self.mentionSource = mentionSource
    self.onFirstMessagePresented = onFirstMessagePresented
    self.fork = fork
    _scrolling = State(initialValue: ConversationScrollCoordinator(conversation: conversation))
    _resolvedTranscript = ResolvedValue(conversation.transcript)
    _resolvedDelivery = ResolvedValue(conversation.delivery)
    _resolvedRecovery = ResolvedValue(conversation.failureRecoveryActions.recovery)
    _resolvedWindow = ResolvedValue(conversation.window)
    _resolvedNavigation = ResolvedValue(conversation.navigation)
    _resolvedSync = ResolvedValue(conversation.syncStatus)
    _resolvedModels = ResolvedValue(
      ChatModelSelectionStore.presentation(of: conversation.modelSelection))
    _resolvedFollowup = LoadableValue(task: conversation.recommendedFollowup.value)
  }

  /// This render's transcript. The synchronous read only covers a missing first resolution.
  private var transcript: ConversationProjection.Value {
    resolvedTranscript ?? conversation.currentTranscript
  }
  private var history: ChatHistory { transcript.history ?? .empty }
  /// This render's delivery state, with the same fallback as the transcript.
  private var delivery: ConversationStore.Delivery {
    resolvedDelivery ?? conversation.currentDelivery
  }
  private var isRecoveringFailure: Bool {
    (resolvedRecovery ?? conversation.failureRecoveryActions.currentRecovery).isRecovering
  }
  private var projection: ConversationRowProjection {
    var localCalendar = calendar
    localCalendar.timeZone = timeZone
    return ConversationRowProjection(
      conversation: conversation, transcript: transcript, window: window,
      isSending: delivery.isSending, models: models,
      timeline: ConversationTimeline(now: localDay, calendar: localCalendar, locale: locale)
    )
  }
  /// This render's follow-up, only for the key this render's transcript selects. A pending read
  /// for a newer key, or a newly sent message, hides an older key's follow-up.
  private var followup: ChatRecommendedFollowupSource? {
    guard case .hasData(let source) = resolvedFollowup else { return nil }
    return ConversationRecommendedFollowup.source(source, for: transcript.followupKey)
  }

  var body: some View {
    let displayedMessages = window.items.compactMap(\.message)
    // A half-open screen has little room for text. Keep the header outside the
    // scrolling area and let its safe area reserve the space exactly once.
    let separateHeader = display.division != nil
    let projection = self.projection
    ConversationCollectionView(
      rows: projection.rows, markdown: conversation.messageMarkdown, renderContext: renderContext,
      measurements: conversation.measurements,
      contentInsets: EdgeInsets(
        top: separateHeader ? 0 : topContentInset, leading: 0,
        bottom: readingHeight == nil ? composerHeight : OkouSpace.lg, trailing: 0),
      anchor: scrolling.anchor,
      scroll: scrolling.scroll,
      followsBottom: scrolling.followsBottom,
      sendTransition: scrolling.sendTransition,
      showsReplyAvatars: projection.showsReplyAvatars,
      isLoadingHistory: syncStatus.isLoading && transcript.history == nil,
      phaseChanged: scrolling.phaseChanged, metricsChanged: scrolling.metricsChanged,
      rowsPresented: { id in
        scrolling.rowsPresented(firstItemID: id)
        if let id { onFirstMessagePresented?(id) }
      },
      earlierMessages: conversation.earlierWindowMessages,
      quote: conversation.quote,
      fork: fork,
      refresh: {
        await conversation.refresh()
        await conversation.connectorActions.refreshKnown()
      },
      content: { row, anchor in
        rowContent(row, anchor: anchor)
          .frame(maxWidth: ConversationCollectionRow.readableWidth)
          .frame(maxWidth: .infinity)
          .environment(\.openURL, openURL)
          .environment(\.permissionWorkspaceName, workspaceName)
          .environment(\.aiDataSharingGate, requireAIDataSharing)
      }
    )
    .ignoresSafeArea(.container, edges: separateHeader ? .bottom : .vertical)
    .overlay {
      if transcript.history == nil && syncStatus.historyError != nil {
        OkouEmptyState(
          "Unable to load chat", icon: "message-circle-warning",
          description: Text("Check your connection and try again. Your draft is still here.")
        ) {
          Button("Try again") { Task { await conversation.refresh() } }
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
        }
      }
    }
    .onAppear {
      scrolling.activate(reduceMotion: reduceMotion)
      conversation.setDetailVisible(true, owner: activityOwner)
    }
    .onChange(of: reduceMotion) { _, value in scrolling.setReduceMotion(value) }
    .overlay(alignment: .bottom) {
      if fold?.hasRoomForControls != true {
        latestButton.padding(.bottom, feedbackClearance + OkouSpace.sm)
      }
    }
    .task(id: displayedMessages.last) { await scrolling.latestMessageChanged() }
    .onChange(of: gmailAttachmentReviews) { _, enabled in
      if !enabled { conversation.approvals.interruptGmailAttachments() }
    }
    .onChange(of: transcript.chatFormsEnabled, initial: true) { _, _ in
      conversation.reconcileQuestionLayout()
    }
    .onChange(of: window.items) { _, _ in scrolling.messagesChanged() }
    .onChange(of: navigation.readingMessageID) { previousID, id in
      scrolling.readingPositionChanged(previousID: previousID, currentID: id)
    }
    .onChange(of: navigation.request) { _, request in
      if let request { scrolling.reveal(request.position) }
    }
    .onDisappear {
      conversation.cancelSharing()
      scrolling.deactivate()
      conversation.connectorActions.cancel()
      conversation.setDetailVisible(false, owner: activityOwner)
    }
    .messageAttachmentPreview(viewer: conversation.attachmentViewer)
    .messageArtifactPreview(viewer: conversation.artifacts, markdown: conversation.messageMarkdown)
    .onChange(of: history.executionState) { _, _ in scrolling.executionStateChanged() }
    .sheet(isPresented: Bindable(conversation.sharing).showsCreatedLink) {
      ChatSharingCreatedView(sharing: conversation.sharing)
        .presentationDetents([.medium, .large])
    }
    .onChange(of: conversation.sharing.isSelecting) { _, _ in
      if let position = scrolling.scroll.captureReadingPosition() { scrolling.reveal(position) }
    }
    .sheet(item: $usageDetails) { selection in
      ConversationRunUsageDetails(
        usage: conversation.runUsage, runID: selection.id,
        retry: { conversation.runUsage.retry(selection.id) }
      )
      .presentationDetents([.medium, .large])
      .presentationDragIndicator(.visible)
      .okouSheetBackground()
    }
    .connectorAuthorization(
      store: conversation.connectorActions, failureTitle: "Unable to open connection"
    )
    .onReceive(
      NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)
    ) { _ in
      localDay = .now
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active {
        scrolling.confirmLatest()
        localDay = .now
        Task { await conversation.connectorActions.refreshKnown() }
      }
    }
    .modifier(ChatReadingPane())
    .safeAreaInset(edge: .bottom, spacing: 0) {
      VStack(alignment: .leading, spacing: 0) {
        if let issue = transcript.stopIssue {
          OkouBanner(Text(issue), icon: "circle-stop") {
            Button("Check status") { Task { await conversation.refresh() } }
              .disabled(syncStatus.isLoading)
            if syncStatus.historyError == nil && transcript.canRetryStop {
              Button("Stop again") { Task { await conversation.stop(retrying: true) } }
                .disabled(syncStatus.isLoading)
            }
          }
          .padding(.horizontal, OkouSpace.lg)
          .padding(.bottom, OkouSpace.xs)
          .chatFeedbackContentAnchor()
        }
        if conversation.sharing.isSelecting {
          ChatSharingFooter(sharing: conversation.sharing)
            .chatFeedbackContentAnchor()
        } else {
          ChatComposerView(
            isBusy: delivery.isSending || isRecoveringFailure,
            showsProgress: false, canStop: history.canStop,
            needsUpgrade: delivery.needsUpgrade,
            error: delivery.error,
            attachmentURL: conversation.webURL.appending(path: "chats/\(thread.id)"),
            draftState: conversation.composer,
            submit: {
              await scrolling.send()
              await didSend?()
            }, refresh: { await conversation.refresh() },
            stopRun: { await conversation.stop() },
            modelSelection: conversation.modelSelection,
            connectorSelection: conversation.modelSelection?.connectors,
            mentionSource: mentionSource,
            workflowSource: conversation.workflowSource,
            sendTransition: scrolling.sendTransition,
            placeholder: String(localized: "What can I help with?"),
            recommendedFollowup: followup?.followups.first?.prompt
          )
        }
      }
      .frame(maxWidth: ConversationCollectionRow.readableWidth)
      .frame(maxWidth: .infinity)
      .onGeometryChange(for: CGFloat.self) {
        $0.size.height
      } action: {
        composerHeight = $0
      }
      .chatFeedbackAnchor()
      .modifier(ChatWritingPane())
      .overlay(alignment: .top) {
        // The center of the lower navigation row stays clear of the last readable line.
        if fold?.hasRoomForControls == true {
          latestButton.padding(.top, OkouSpace.md)
        }
      }
    }
    .modifier(
      ComposerVoiceAnimation(
        voice: conversation.composer.voice,
        animation: reduceMotion ? nil : .easeInOut(duration: 0.22))
    )
    .task(id: thread.id) { await conversation.refresh() }
  }
}

extension ChatDetailView {
  private var gmailAttachmentReviews: Bool {
    models?.snapshot.switches?.isEnabled("_googleOAuthRemediation") == true
  }

  private func messageActionContext(_ message: ChatMessage) -> MessageActionContext {
    MessageActionContext(
      threadID: conversation.thread.id,
      isStreaming: transcript.streamed.contains { $0.eventID == message.id },
      htmlPreviewEnabled: models?.snapshot.switches?.isEnabled("markdownHtmlPreview") == true
        && message.text.contains("html-preview"),
      mediaGalleryEnabled: models?.snapshot.switches?.isEnabled("chatMediaGallery") == true,
      attachmentEventID: gmailAttachmentReviews
        && message.text.contains("#gmail-attachment?")
        && (history.persistedEventIDs.contains(message.id)
          || history.messages.contains { $0.id == message.id })
        ? message.id : nil,
      separatesQuestions: transcript.chatFormsEnabled && message.text.contains("/elicitation/"))
  }

  private func renderContext(_ message: ChatMessage) -> MessageRenderPlan.Context {
    let assistant = message.role == .assistant
    return .init(
      webURL: conversation.webURL,
      action: assistant ? messageActionContext(message) : nil,
      permissionMember: conversation.permissionActions.member,
      artifacts: assistant ? conversation.artifacts : nil)
  }

  @ViewBuilder
  private func rowContent(_ row: ConversationCollectionRow, anchor: ConversationScrollAnchor?)
    -> some View
  {
    let showsAvatar = row.showsAvatar
    let motion: OkouAvatar.Motion = row.animatesAvatar && anchor != nil ? .animated : .still
    switch row.content {
    case .dateDivider(_, let label):
      ConversationDivider(label: label, centered: true)
        .padding(.horizontal, ConversationCollectionRow.messageHorizontalInset)
        .padding(.top, OkouSpace.xl)
    case .share(let group, let topSpacing):
      sharingRow(
        group, interiorDates: row.interiorDates, motion: showsAvatar ? motion : nil,
        loadsAttachments: anchor != nil
      )
      .background {
        if let anchor { ConversationRowAnchor(messageID: group.id, anchor: anchor) }
      }
      .padding(.horizontal, ConversationCollectionRow.messageHorizontalInset)
      .padding(.top, topSpacing)
    case .failure(let message, let state, _, let topSpacing):
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        if showsAvatar { assistantAvatar(motion) }
        AssistantFailureRecoveryCard(failure: state.failure, conversation: conversation)
      }
      .background {
        if let anchor { ConversationRowAnchor(messageID: message.id, anchor: anchor) }
      }
      .padding(EdgeInsets(top: topSpacing, leading: 20, bottom: 0, trailing: 20))
    case .question(let form):
      questionCard(form, loadsState: anchor != nil)
        .padding(.horizontal, ConversationCollectionRow.messageHorizontalInset)
        .padding(.top, OkouSpace.lg)
    case .finished(let label, _):
      finishedRow(label: label, avatar: showsAvatar ? motion : nil)
    case .earlier:
      ConversationEarlierMessagesButton(conversation: conversation, scrolling: scrolling)
    case .work(let section, let expanded, let topSpacing):
      // The avatar shares the work summary's line instead of taking a line of its own.
      HStack(spacing: OkouSpace.sm) {
        if showsAvatar { assistantAvatar(motion) }
        ConversationWorkHeader(section: section, expanded: expanded) {
          scrolling.toggleWorkHistory(section.id)
        }
      }
      .padding(.leading, showsAvatar ? 0 : OkouSpace.six)
      .frame(maxWidth: .infinity, alignment: .leading)
      .background {
        if let anchor { ConversationRowAnchor(messageID: section.id, anchor: anchor) }
      }
      .padding(EdgeInsets(top: topSpacing, leading: 20, bottom: 0, trailing: 20))
    case .message(
      let message, _, let topSpacing, let pendingRetry, let isSending,
      let isWorkHistory, let actions, let collapsedWorkSources):
      messageRow(
        message, pendingRetry: pendingRetry, isSending: isSending,
        presentation: MessageRowPresentation(
          avatar: showsAvatar ? motion : nil, isWorkHistory: isWorkHistory,
          showsActions: actions == .inline,
          loadsAttachments: anchor != nil,
          collapsedWorkSources: collapsedWorkSources,
          followingImages: row.imageContinuations.flatMap(\.attachments))
      )
      .background {
        if let anchor {
          ConversationRowAnchor(
            messageID: message.id, anchor: anchor, aliases: row.imageContinuations.map(\.id))
        }
      }
      // Keep the gap above a separate action bar inside the clipped cell for the selection handle.
      .padding(
        EdgeInsets(
          top: topSpacing, leading: ConversationCollectionRow.messageHorizontalInset,
          bottom: actions == .usageRow ? OkouSpace.sm : 0,
          trailing: ConversationCollectionRow.messageHorizontalInset))
    case .footer(let executionState, _):
      ConversationFooterView(
        state: executionState, showsAvatar: showsAvatar, avatarMotion: motion,
        summary: conversation.activitySummary,
        sendTransition: anchor != nil ? scrolling.sendTransition : nil)
    case .usage(let runID, let answer):
      HStack(spacing: OkouSpace.sm) {
        if let answer { messageActions(for: answer) }
        ConversationRunUsageView(
          runID: runID, usage: conversation.runUsage,
          showDetails: { usageDetails = UsageDetails(id: runID) })
      }
      .frame(maxWidth: .infinity, alignment: .leading)
      .background {
        if let anchor { ConversationRowAnchor(messageID: "usage:\(runID)", anchor: anchor) }
      }
      .padding(.horizontal, ConversationCollectionRow.messageHorizontalInset + OkouSpace.six)
    }
  }

  private struct MessageRowPresentation {
    let avatar: OkouAvatar.Motion?
    let isWorkHistory: Bool
    let showsActions: Bool
    let loadsAttachments: Bool
    var collapsedWorkSources: [String] = []
    var followingImages: [ChatMessageAttachment] = []
  }

  private func messageRow(
    _ message: ChatMessage, pendingRetry: Bool?, isSending: Bool,
    presentation: MessageRowPresentation
  ) -> some View {
    Group {
      if message.role == .user {
        VStack(alignment: .trailing, spacing: OkouSpace.sm) {
          if let change = message.modelChange {
            ConversationModelChangeLabel(
              change: change, models: conversation.modelSelection?.models)
          }
          UserMessageView(
            message: message, webURL: conversation.webURL,
            viewer: conversation.attachmentViewer, loadsAttachments: presentation.loadsAttachments,
            voicePlayback: conversation.composer.voicePlayback,
            followingImages: presentation.followingImages,
            sendTransition: presentation.loadsAttachments ? scrolling.sendTransition : nil
          ) {
            if presentation.loadsAttachments, !conversation.sharing.isSelecting {
              StoreProvider(conversation.graph) {
                ConversationSendingIndicator(messageID: message.id, conversation: conversation)
              }
            }
          }
          if pendingRetry == true { deliveryFailure(message, isSending: isSending) }
        }
      } else {
        messageContent(message, presentation: presentation)
          .textual.fontScale(presentation.isWorkHistory ? 0.85 : 1)
          .foregroundStyle(
            presentation.isWorkHistory ? OkouColor.mutedForeground : OkouColor.foreground
          )
          .padding(.leading, presentation.isWorkHistory ? OkouAvatarSize.message : 0)
          .overlay(alignment: .leading) {
            if presentation.isWorkHistory {
              Rectangle()
                .fill(OkouColor.divider.opacity(0.8))
                .frame(width: OkouSpace.one)
                .padding(.leading, OkouAvatarSize.message / 2)
            }
          }
      }
    }
    .frame(maxWidth: .infinity, alignment: message.role == .user ? .trailing : .leading)
  }

  private func assistantAvatar(_ motion: OkouAvatar.Motion) -> some View {
    OkouAvatar(size: OkouAvatarSize.message, motion: motion, label: "Okou")
      .accessibilityIdentifier("assistant-avatar")
  }

  private func messageContent(_ message: ChatMessage, presentation: MessageRowPresentation)
    -> some View
  {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      if let motion = presentation.avatar {
        assistantAvatar(motion)
          .padding(
            .leading, conversation.sharing.isSelecting ? OkouAvatarSize.message + OkouSpace.sm : 0)
      }
      if message.isCancelled {
        ChatCardHeader(title: message.text, icon: "circle-pause") { EmptyView() }
          .padding(.horizontal, OkouSpace.lg)
          .padding(.vertical, OkouSpace.md)
          .frame(maxWidth: .infinity, alignment: .leading)
          .modifier(ChatCardSurface())
          .accessibilityIdentifier("run-paused-card")
      } else if message.role == .system {
        Label(message.text, okouSymbol: message.isError ? "circle-alert" : "circle-stop")
          .font(.okou(.subheadline))
          .foregroundStyle(OkouColor.mutedForeground)
          .textSelection(.enabled)
          .padding(.leading, OkouSpace.six)
      } else if !message.text.isEmpty {
        MessageBodyView(
          text: message.text, baseURL: conversation.webURL, markdown: conversation.messageMarkdown,
          actionContext: message.role == .assistant
            ? messageActionContext(message) : nil,
          connectorActions: conversation.connectorActions,
          permissionActions: conversation.permissionActions,
          approvals: message.role == .assistant ? conversation.approvals : nil,
          artifacts: message.role == .assistant ? conversation.artifacts : nil,
          artifactGroup: conversation.artifactGroup(for: message.id),
          loadsActions: presentation.loadsAttachments,
          loadsDiagrams: presentation.loadsAttachments,
          leadingProseInset: message.role == .assistant
            ? ConversationCollectionRow.assistantLeadingInset : 0
        )
        .equatable()
        .foregroundStyle(
          presentation.isWorkHistory ? OkouColor.mutedForeground : OkouColor.foreground
        )
      }
      if message.role == .assistant, !presentation.isWorkHistory,
        !presentation.collapsedWorkSources.isEmpty
      {
        MessageRemainingArtifactsView(
          hiddenSources: presentation.collapsedWorkSources, finalSource: message.text,
          markdown: conversation.messageMarkdown, viewer: conversation.artifacts,
          artifactGroup: conversation.artifactGroup(for: message.id),
          loadsContent: presentation.loadsAttachments
        )
        .equatable()
      }
      if !message.attachments.isEmpty {
        MessageAttachmentsView(
          attachments: message.attachments, viewer: conversation.attachmentViewer,
          loadsThumbnail: presentation.loadsAttachments)
      }
      if presentation.showsActions {
        messageActions(for: message)
          .padding(.leading, OkouSpace.six)
      }
    }
  }

  private func messageActions(for message: ChatMessage) -> some View {
    MessageActionBar(
      text: message.copyText,
      chatURL: conversation.webURL.appending(path: "chats/\(thread.id)"),
      shareLink: { audience in
        let id = try await conversation.shareAnswer(message.id, audience: audience)
        return conversation.webURL.appending(path: "share/threads/\(id)")
      })
  }
}

extension ChatDetailView {
  @ViewBuilder
  private func questionCard(_ form: ChatElicitation, loadsState: Bool) -> some View {
    if let store = conversation.approvals.elicitation(form) {
      ElicitationCard(store: store, loadsState: loadsState, isQuestion: true)
        .id(ObjectIdentifier(store))
    } else {
      ElicitationUnavailableCard()
    }
  }

  private func deliveryFailure(_ message: ChatMessage, isSending: Bool) -> some View {
    HStack {
      Text(conversation.deliveryFailureText(message.id))
        .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
      Button("Check and retry") {
        guard let pending = conversation.pending.first(where: { $0.id == message.id }) else {
          return
        }
        requireAIDataSharing { Task { await conversation.retry(pending) } }
      }
      .font(.okou(.caption))
      .okouHoverEffect()
      .disabled(isSending)
    }
  }

  private func sharingRow(
    _ group: ChatShareGroup, interiorDates: [String: String], motion: OkouAvatar.Motion?,
    loadsAttachments: Bool
  ) -> some View {
    ChatSharingRow(group: group, sharing: conversation.sharing) {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        ForEach(Array(group.messages.enumerated()), id: \.element.id) { index, message in
          if let label = interiorDates[message.id] {
            ConversationDivider(label: label, centered: true)
          }
          messageRow(
            message, pendingRetry: nil, isSending: false,
            presentation: MessageRowPresentation(
              avatar: index == 0 ? motion : nil, isWorkHistory: false, showsActions: false,
              loadsAttachments: loadsAttachments))
        }
      }
      .padding(
        .leading,
        motion == nil && group.messages.first?.role == .assistant
          ? OkouAvatarSize.message + OkouSpace.sm : 0)
    }
  }

  private func finishedRow(label: String, avatar: OkouAvatar.Motion?) -> some View {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      if let avatar {
        assistantAvatar(avatar).padding(
          .leading, ConversationCollectionRow.messageHorizontalInset)
      }
      ConversationDivider(label: label)
        .padding(.leading, ConversationCollectionRow.messageHorizontalInset + OkouSpace.six)
        .padding(.trailing, ConversationCollectionRow.messageHorizontalInset)
    }
    .padding(.top, avatar == nil ? OkouSpace.md : OkouSpace.xxl)
  }

  /// This render's window and scroll target, with the same fallback as the transcript.
  private var window: ConversationPresentation.Window {
    resolvedWindow ?? conversation.currentWindow
  }
  private var navigation: ConversationPresentation.Navigation {
    resolvedNavigation ?? conversation.currentNavigation
  }
  private var syncStatus: ConversationPresentation.SyncStatus {
    resolvedSync ?? conversation.currentSyncStatus
  }
  private var models: ChatModelSelectionStore.Presentation? {
    resolvedModels ?? conversation.modelSelection?.presentation
  }

  private var latestButton: some View {
    ZStack {
      if showsBottomButton {
        Button {
          scrolling.jumpToLatest()
        } label: {
          // The same 44 pt glass circle as the header's controls.
          OkouToolbarIcon("arrow-down").modifier(OkouGlassControl(shape: .circle))
        }
        .okouPlainButtonStyle(.circle)
        .accessibilityLabel("Scroll to bottom")
        .accessibilityIdentifier("scroll-to-bottom")
        .transition(
          reduceMotion ? .opacity : .scale(scale: 0.8).combined(with: .opacity))
      }
    }
    .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
    .animation(reduceMotion ? nil : OkouMotion.press, value: showsBottomButton)
    .allowsHitTesting(showsBottomButton)
  }

  /// The jump-to-latest control needs a displayed message as well as the reader's position.
  private var showsBottomButton: Bool {
    scrolling.isAwayFromLatest && window.items.contains { $0.message != nil }
  }
}

private struct ConversationEarlierMessagesButton: View {
  let conversation: ConversationStore
  let scrolling: ConversationScrollCoordinator

  var body: some View {
    // Transcript cells host this row outside the workspace root, so it provides the session
    // Store that keeps the render window.
    StoreProvider(conversation.graph) {
      ConversationEarlierMessagesControl(conversation: conversation, scrolling: scrolling)
    }
  }
}

private struct ConversationEarlierMessagesControl: View {
  let conversation: ConversationStore
  let scrolling: ConversationScrollCoordinator
  @ResolvedValue private var loadsEarlier: Bool?

  init(conversation: ConversationStore, scrolling: ConversationScrollCoordinator) {
    self.conversation = conversation
    self.scrolling = scrolling
    _loadsEarlier = ResolvedValue(conversation.loadsEarlier)
  }

  var body: some View {
    // Update the mounted indicator without waiting for the next measured snapshot.
    let isLoading = scrolling.isLoadingEarlier || (loadsEarlier ?? conversation.isLoadingEarlier)
    Button {
      scrolling.loadEarlierMessages()
    } label: {
      ProgressView()
        .controlSize(.small)
        .opacity(isLoading ? 1 : 0)
        .frame(maxWidth: .infinity)
        .frame(height: 44)
        .contentShape(Rectangle())
    }
    .okouPlainButtonStyle()
    .disabled(isLoading)
    .accessibilityLabel(isLoading ? "Loading earlier messages" : "Load earlier messages")
    .accessibilityIdentifier("load-earlier-messages")
    .padding(.horizontal, OkouSpace.xl)
  }
}

/// Names a model change with the workspace's model names once they have loaded.
private struct ConversationModelChangeLabel: View {
  let change: ChatModelChange
  let models: ChatModelStore?

  var body: some View {
    if let models {
      // Transcript cells host this label outside the workspace root, so it provides the
      // session Store that keeps the model configuration.
      StoreProvider(models.stateStore) { NamedModelChangeLabel(change: change, models: models) }
    } else {
      Self.label(change, configuration: nil)
    }
  }

  static func label(
    _ change: ChatModelChange,
    configuration: ChatModelConfiguration?
  ) -> some View {
    let label: String
    switch change {
    case .model(let model):
      let name = configuration?.name(model.id) ?? model.id
      label = "Model: \(name)" + (model.isFast ? " · Fast" : "")
    case .fastMode(let enabled): label = enabled ? "Fast mode on" : "Fast mode off"
    }
    return Label(label, okouSymbol: "sliders-horizontal", iconSize: OkouIconSize.inline)
      .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground).lineLimit(1)
      .frame(maxWidth: .infinity, alignment: .trailing)
  }
}

private struct NamedModelChangeLabel: View {
  let change: ChatModelChange
  let models: ChatModelStore
  @ResolvedValue private var snapshot: ChatModelStore.Snapshot?

  init(change: ChatModelChange, models: ChatModelStore) {
    self.change = change
    self.models = models
    _snapshot = ResolvedValue(models.snapshotValue)
  }

  var body: some View {
    ConversationModelChangeLabel.label(
      change, configuration: (snapshot ?? models.snapshot).configuration)
  }
}
