import CCStateSwiftUI
import ChatData
import ChatDomain
import Foundation
import SwiftUI

@main
struct OkouApp: App {
  @UIApplicationDelegateAdaptor(NotificationAppDelegate.self) private var delegate
  @State private var authentication: AuthenticationService?
  @State private var lifecycle: AppLifecycle?
  private let configuration = Result { try AppConfiguration() }

  private static var isDesignPreview: Bool {
    if isChatCardsPreview || isForYouDeck { return true }
    #if DEBUG || STAGING
      if ComputerPicturePreview.enabled { return true }
    #endif
    #if DEBUG
      return ProcessInfo.processInfo.arguments.contains("--mobile-design-system") || isResultStyles
        || isChatSyncStatus || isComputerAuthorizationPreview
    #else
      return false
    #endif
  }

  /// The page of every result style in a chat (`ResultStylesGallery`), without signing in.
  private static var isResultStyles: Bool {
    #if DEBUG
      ProcessInfo.processInfo.arguments.contains("--result-styles")
    #else
      false
    #endif
  }

  private static var isChatSyncStatus: Bool {
    #if DEBUG
      ProcessInfo.processInfo.arguments.contains("--chat-sync-status")
    #else
      false
    #endif
  }

  private static var isComputerAuthorizationPreview: Bool {
    #if DEBUG
      ProcessInfo.processInfo.arguments.contains("--computer-access-cards")
    #else
      false
    #endif
  }

  /// The For you deck against a local fixture (`ForYouDeckGallery`), without signing in.
  private static var isForYouDeck: Bool {
    #if DEBUG || STAGING
      ProcessInfo.processInfo.arguments.contains("--for-you-deck")
    #else
      false
    #endif
  }

  private static var isChatCardsPreview: Bool {
    #if DEBUG || STAGING
      ProcessInfo.processInfo.arguments.contains("--chat-cards")
    #else
      false
    #endif
  }

  init() {
    #if DEBUG || STAGING
      if case .success(let configuration) = configuration {
        StagingPreviewAccess.configure(
          apiURL: configuration.apiURL,
          bypass: ProcessInfo.processInfo.environment["OKOU_PREVIEW_API_BYPASS"])
      }
    #endif
    if !Self.isDesignPreview { CrashReporting.start() }
    OkouNavigationBar.applyBackIndicator()
    OkouNavigationBar.applySearchField()
    // The XCTest host runs real services with isolated HTTP fixtures, never production auth.
    let isTestHost = NSClassFromString("XCTestCase") != nil
    let authentication = isTestHost || Self.isDesignPreview ? nil : AuthenticationService()
    _authentication = State(initialValue: authentication)
    if let authentication, case .success(let configuration) = configuration {
      delegate.notifications.configure(authentication: authentication, configuration: configuration)
      _lifecycle = State(
        initialValue: AppLifecycle(
          authentication: authentication, configuration: configuration,
          notifications: delegate.notifications))
    }
  }

  var body: some Scene {
    WindowGroup {
      Group {
        #if DEBUG || STAGING
          if Self.isChatCardsPreview {
            NavigationStack { ChatCardsGallery() }
          } else if ComputerPicturePreview.enabled {
            ComputerPicturePreview()
          } else if Self.isForYouDeck {
            ForYouDeckGallery()
          } else {
            #if DEBUG
              if Self.isComputerAuthorizationPreview {
                NavigationStack { ComputerAuthorizationGallery() }
              } else if Self.isChatSyncStatus {
                NavigationStack { ChatSyncStatusGallery() }
              } else if Self.isResultStyles {
                NavigationStack { ResultStylesPage() }
              } else if Self.isDesignPreview {
                NavigationStack { OkouDesignSystemCatalog() }
              } else {
                productRoot
              }
            #else
              productRoot
            #endif
          }
        #else
          productRoot
        #endif
      }
      .environment(\.computerOrientation, delegate.computerOrientation)
      .modifier(OkouAppearance())
      .task {
        if let lifecycle {
          await lifecycle.run()
        } else {
          await authentication?.start()
        }
      }
      .onOpenURL { url in
        if OkouWidgetLinks.shared.receive(url) { return }
        if ConnectorProviderAuthorization.returnAttemptID(url) != nil { return }
        if ConnectorProviderAuthorization.isProviderCallback(url) { return }
        Task { await authentication?.handleURL(url) }
      }
    }
  }

  private var productRoot: some View {
    Group {
      if authentication != nil {
        switch configuration {
        case .success:
          if let lifecycle { AccountMembershipRoot(lifecycle: lifecycle) }
        case .failure(let error):
          OkouEmptyState(
            "Unable to start Okou", icon: "triangle-alert",
            description: Text(error.localizedDescription))
        }
      } else {
        Color.clear
      }
    }
  }
}

struct AppRootView: View {
  let lifecycle: AppLifecycle
  let memberships: [WorkspacePresentation]?
  @State private var accountError: String?
  @Environment(\.scenePhase) private var scenePhase

  private var authentication: AuthenticationService { lifecycle.authentication }
  private var configuration: AppConfiguration { lifecycle.configuration }
  private var notifications: NotificationService { lifecycle.notifications }

  var body: some View {
    let scopeID = authentication.presentationScopeID(in: memberships)
    Group {
      if let scopeID,
        let workspaceID = authentication.presentationWorkspaceID(in: memberships),
        let userID = authentication.userID
      {
        if let workspace = lifecycle.workspace, workspace.data.scopeID == scopeID,
          scenePhase != .background || lifecycle.presentedScopeID == scopeID
        {
          WorkspaceRootView(
            authentication: authentication,
            workspaceID: workspaceID, userID: userID,
            accountError: $accountError, lifecycle: workspace, notifications: notifications
          )
          .modifier(WorkspaceDisplayReader())
          .id(scopeID)
        } else {
          OkouColor.background.ignoresSafeArea()
        }
      } else {
        SignInView(authentication: authentication, webURL: configuration.webURL)
      }
    }
    .environment(\.accountWorkspaces, memberships)
    .task(id: scopeID) { await lifecycle.updateScope() }
    .task(id: lifecycle.notificationIdentity) { await lifecycle.updateNotificationDemand() }
    .onChange(of: scenePhase, initial: true) { _, phase in lifecycle.setPhase(phase) }
    .onReceive(
      NotificationCenter.default.publisher(for: UIApplication.didReceiveMemoryWarningNotification)
    ) { _ in
      Task { await lifecycle.reduceMemory() }
    }
    .onChange(of: notifications.error) { _, error in accountError = error }
    .alert(
      "Unable to update account",
      isPresented: Binding(
        get: { accountError != nil }, set: { if !$0 { accountError = nil } }
      )
    ) {
      Button("OK") { accountError = nil }
    } message: {
      Text(accountError ?? "")
    }
  }
}

private struct WorkspaceRootView: View {
  @Environment(\.accountWorkspaces) private var memberships
  @Environment(\.scenePhase) private var scenePhase
  @State private var widgets = WorkspaceWidgets()
  let authentication: AuthenticationService
  let workspaceID: String
  let userID: String
  let notifications: NotificationService
  let lifecycle: WorkspaceLifecycle
  private var store: WorkspaceStore { lifecycle.store }
  private var sidebar: SidebarInteraction { store.sidebarInteraction }
  @State private var topContentHeight: CGFloat = 0
  @State private var localFold: ChatFold?
  @Environment(\.workspaceDisplay) private var display
  @State private var taglineIndex = Int.random(in: 0..<64)
  @Binding private var accountError: String?
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  private let headerHeight: CGFloat = 44

  init(
    authentication: AuthenticationService,
    workspaceID: String, userID: String,
    accountError: Binding<String?>, lifecycle: WorkspaceLifecycle,
    notifications: NotificationService
  ) {
    self.authentication = authentication
    self.workspaceID = workspaceID
    self.userID = userID
    _accountError = accountError
    self.notifications = notifications
    self.lifecycle = lifecycle
  }

  var body: some View {
    // Every workspace view reads the session's graph from this one provider.
    StoreProvider(store.graph) {
      workspace.modifier(WorkflowLabels(store: store))
    }
    .environment(\.aiDataSharingGate, AIDataSharingGate(consent: store.aiDataSharingConsent))
    .environment(\.composerTemplates, store.composerTemplates)
  }

  private var workspace: some View {
    ForYouNavigationReader(forYou: store.forYou) { state in
      workspaceNavigation(forYouState: state)
    }
    .sensoryFeedback(.selection, trigger: sidebar.isOpen)
    .task(id: sidebar.path.contains(.forYou)) {
      if sidebar.path.contains(.forYou) { await store.forYou.beginVisit() }
    }
    .modifier(WorkspaceFeedbackAnnouncement(store: store))
    .modifier(ChatLinkNavigation(store: store, didOpen: closeSidebar))
    .background { ChatThreadRenameDialog(list: store.list).frame(width: 0, height: 0) }
    .task { await lifecycle.start() }
    .onChange(of: scenePhase, initial: true) { _, phase in widgets.setPhase(phase) }
    .background {
      WorkspaceWidgetUpdates(
        widgets: widgets, store: store, workspaceID: workspaceID, name: authentication.firstName)
    }
    .task(id: OkouWidgetLinks.shared.requestID) {
      guard let threadID = OkouWidgetLinks.shared.takeChat(in: workspaceID) else { return }
      if await store.openChatLink(.init(threadID: threadID)) { closeSidebar() }
    }
    .modifier(
      NewChatNavigation(
        workspace: store, isAuthenticated: !authentication.isLoading,
        didOpen: closeSidebar)
    )
    .onDisappear {
      // Signing out or switching workspaces leaves no chat titles behind for the widgets.
      widgets.clear()
    }
    .modifier(ChatListActionAlert(list: store.list))
    .modifier(ComputerViewerPrivacy(resources: store.settingsResources.remoteDevices))
    .modifier(RequiredUpdateCover(store: store))
  }

  private func workspaceNavigation(forYouState: ForYouStore.NavigationState) -> some View {
    WorkspaceNavigation(sidebar: sidebar, forYouState: forYouState) {
      // Mount the sidebar after identity and its complete local baseline are restored.
      RestoredSidebarGate(store: store) {
        if authentication.presentation?.userID == userID,
          authentication.presentation?.preparedWorkspaceID == workspaceID
        {
          ChatSidebarView(
            store: store, authentication: authentication, workspaceID: workspaceID,
            notifications: notifications,
            headerHeight: headerHeight,
            accountError: $accountError,
            close: closeSidebar,
            newChat: startNewChat
          )
          .id(ObjectIdentifier(store))
          .chatFeedbackOverlay(store: store, isPresented: sidebar.isOpen)
        }
      }
    } forYou: {
      ForYouView(workspace: store, showChat: closeSidebar, goBack: sidebar.goBack)
    } chat: {
      chatPage
    }
    .ignoresSafeArea()
  }

  private var chatPage: some View {
    SelectedConversationReader(store: store) { selected in chatPage(selected: selected) }
  }

  private func chatPage(selected: ConversationStore?) -> some View {
    let edge =
      display.division != nil || selected?.sharing.isSelecting == true ? nil : display.barEdge
    let screenFold = display.readingHeight == nil ? nil : display.division
    let fold = screenFold == nil ? nil : localFold
    let header = edge == nil && fold?.hasRoomForControls != true ? topContentHeight : 0
    let readingHeight = display.readingHeight.map { fold?.top ?? max(0, $0 - header) }
    return Group {
      if let conversation = selected {
        WorkspaceChatDetail(
          store: store, conversation: conversation,
          workspaceName: authentication.workspacePresentation(workspaceID, in: memberships)?.name,
          notifications: notifications, topContentInset: header
        )
        .id(conversation.thread.id)
      } else {
        NewChatHome(greeting: greetingText, greetingID: taglineIndex) {
          store.newComposer.editor.dismissKeyboard()
        } composer: {
          newChatComposer.chatFeedbackAnchor()
        }
        .modifier(NewChatTaglineReset(store: store, taglineIndex: $taglineIndex))
        .modifier(NewChatVoiceAnimation(store: store, reduceMotion: reduceMotion))
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .environment(\.chatReadingHeight, readingHeight)
    .environment(\.chatFold, fold)
    .onGeometryChange(for: ChatFold?.self) { proxy in
      if #available(iOS 27.1, *),
        let region = proxy.reservedRegions(kind: .division).first?.frame,
        region.width > region.height
      {
        return ChatFold(region: region, height: proxy.size.height)
      }
      // The size preview has a synthetic fold and no system reserved region.
      return screenFold.map { ChatFold(region: $0, height: proxy.size.height) }
    } action: {
      localFold = $0
    }
    .modifier(NewChatSubmissionCover(store: store, conversation: selected))
    .safeAreaBar(edge: .top, spacing: 0) {
      if edge == nil && fold?.hasRoomForControls != true {
        ChatWorkspaceHeader(store: store, height: headerHeight, vertical: false)
          // A floating iPad window can place its controls inside the top safe area.
          .containerCornerOffset(.horizontal, sizeToFit: true)
          .padding(.top, display.headerMargin)
          .onGeometryChange(for: CGFloat.self) {
            $0.size.height
          } action: {
            topContentHeight = $0
          }
      }
    }
    .overlay(alignment: .top) {
      if let fold, fold.hasRoomForControls {
        ChatWorkspaceHeader(store: store, height: headerHeight, vertical: false)
          .offset(y: fold.bottom + OkouSpace.md)
      } else if let edge {
        // Only the controls extend into the system rail. The transcript and
        // composer keep the safe width already provided by the hosting view.
        ChatWorkspaceHeader(store: store, height: headerHeight, vertical: true)
          .padding(.top, display.cameraClearance + OkouSpace.md)
          .frame(
            maxWidth: .infinity, maxHeight: .infinity,
            alignment: edge == .leading ? .topLeading : .topTrailing
          )
          .ignoresSafeArea(.container, edges: .horizontal)
      }
    }
    .background { OkouColor.background.ignoresSafeArea() }
    .modifier(WorkspaceForkPresentation(store: store))
    .chatFeedbackOverlay(store: store, isPresented: sidebar.showsChat && !sidebar.isOpen)
    .composerSuggestionOverlay(
      topInset: header,
      isEnabled: sidebar.showsChat && !sidebar.isTransitioning
    )
  }

  @ViewBuilder private var newChatComposer: some View {
    WorkspaceNewChatComposer(
      store: store, notifications: notifications, reduceMotion: reduceMotion
    )
    .transition(.identity)
  }

  private var greetingText: String {
    NewChatTagline.text(
      index: taglineIndex,
      name: authentication.firstName?.trimmingCharacters(in: .whitespacesAndNewlines))
  }

  private func closeSidebar() {
    sidebar.setOpen(false)
  }

  private func startNewChat() {
    NewChatRequests.shared.request()
  }
}

/// Resolve only the deck changes that affect navigation under the workspace's Store provider.
private struct ForYouNavigationReader<Content: View>: View {
  let forYou: ForYouStore
  let content: (ForYouStore.NavigationState) -> Content
  @ResolvedValue private var state: ForYouStore.NavigationState?

  init(
    forYou: ForYouStore, @ViewBuilder content: @escaping (ForYouStore.NavigationState) -> Content
  ) {
    self.forYou = forYou
    self.content = content
    _state = ResolvedValue(forYou.navigationState)
  }

  var body: some View { content(state ?? forYou.deck.navigationState) }
}

/// Shows its content once the workspace has restored the sidebar's cached chats, Projects and
/// disclosure. The status is read from the workspace session's graph, so this applies under the
/// workspace's Store provider. The content is built by the parent, so a status change does not
/// rebuild it.
private struct RestoredSidebarGate<Content: View>: View {
  let store: WorkspaceStore
  let content: Content
  @ResolvedValue private var shell: WorkspaceStore.Shell?

  init(store: WorkspaceStore, @ViewBuilder content: () -> Content) {
    self.store = store
    self.content = content()
    _shell = ResolvedValue(store.shellValue)
  }

  var body: some View {
    if (shell ?? store.shell).hasRestoredSidebar { content }
  }
}

extension EnvironmentValues {
  @Entry var workflowAsSkills = false
}

private struct WorkflowLabels: ViewModifier {
  @ResolvedValue private var confirmed: WorkspaceFeatureSwitches.Confirmed?

  init(store: WorkspaceStore) {
    _confirmed = ResolvedValue(store.modelStore.featureSwitches)
  }

  func body(content: Content) -> some View {
    content.environment(
      \.workflowAsSkills, confirmed?.switches?.isEnabled("workflowAsSkills") == true)
  }
}

/// Animates the new chat's composer for voice input. The composer is read from the workspace
/// session's graph, so this applies under the workspace's Store provider.
private struct NewChatVoiceAnimation: ViewModifier {
  let store: WorkspaceStore
  let reduceMotion: Bool
  @ResolvedValue private var shell: WorkspaceStore.Shell?

  init(store: WorkspaceStore, reduceMotion: Bool) {
    self.store = store
    self.reduceMotion = reduceMotion
    _shell = ResolvedValue(store.shellValue)
  }

  func body(content: Content) -> some View {
    content.modifier(
      ComposerVoiceAnimation(
        voice: (shell ?? store.shell).newComposer.voice,
        animation: reduceMotion ? nil : .easeInOut(duration: 0.22)))
  }
}

/// Covers the chat page with the new chat's first message while it is presented, and keeps the
/// page beneath from taking input. The submission is read from the workspace session's graph,
/// so this applies under the workspace's Store provider.
private struct NewChatSubmissionCover: ViewModifier {
  let store: WorkspaceStore
  let conversation: ConversationStore?
  @ResolvedValue private var shell: WorkspaceStore.Shell?
  @ResolvedValue private var models: ChatModelStore.Snapshot?

  init(store: WorkspaceStore, conversation: ConversationStore?) {
    self.store = store
    self.conversation = conversation
    _shell = ResolvedValue(store.shellValue)
    _models = ResolvedValue(store.modelStore.snapshotValue)
  }

  func body(content: Content) -> some View {
    let submission = (shell ?? store.shell).newChatSubmission
    content
      .allowsHitTesting(submission?.isPresenting != true)
      .accessibilityHidden(submission?.isPresenting == true)
      .overlay {
        if let submission, submission.isPresenting {
          NewChatSubmissionView(
            submission: submission, conversation: conversation, webURL: store.webURL,
            showsReplyAvatars: (models ?? store.modelStore.snapshot).showsReplyAvatars
          )
          .id(submission.message.id)
          .background { OkouColor.background.ignoresSafeArea() }
        }
      }
  }
}

/// Covers the workspace once the API requires an update. The requirement is read from the
/// workspace session's graph, so this applies under the workspace's Store provider.
private struct RequiredUpdateCover: ViewModifier {
  let store: WorkspaceStore
  @ResolvedValue private var actionStatus: WorkspaceStore.ActionStatus?

  init(store: WorkspaceStore) {
    self.store = store
    _actionStatus = ResolvedValue(store.actionStatusValue)
  }

  func body(content: Content) -> some View {
    let needsUpgrade = (actionStatus ?? store.actionStatus).needsUpgrade
    content.fullScreenCover(isPresented: Binding(get: { needsUpgrade }, set: { _ in })) {
      RequiredUpdateView()
        .background(OkouColor.background)
        .interactiveDismissDisabled()
    }
  }
}

/// Resolves the selected chat's owner from the workspace session's graph, for content under the
/// workspace's Store provider.
struct SelectedConversationReader<Content: View>: View {
  let store: WorkspaceStore
  let content: (ConversationStore?) -> Content
  @ResolvedValue private var selected: ConversationStore??

  init(store: WorkspaceStore, @ViewBuilder content: @escaping (ConversationStore?) -> Content) {
    self.store = store
    self.content = content
    _selected = ResolvedValue(store.selectedConversationValue, equals: { $0 === $1 })
  }

  var body: some View { content(selected ?? store.selectedConversation) }
}

/// Reports a failed chat action once no rename editor is open or saving. The failure and the
/// rename state are read from the workspace session's graph, so this applies under the
/// workspace's Store provider.
private struct ChatListActionAlert: ViewModifier {
  let list: ThreadListStore
  @ResolvedValue private var status: ThreadListStore.Status?
  @ResolvedValue private var mutations: ThreadListMutations.Activity?

  init(list: ThreadListStore) {
    self.list = list
    _status = ResolvedValue(list.statusValue)
    _mutations = ResolvedValue(list.mutationsValue)
  }

  func body(content: Content) -> some View {
    let current = status ?? list.status
    let error = (mutations ?? list.mutations).actionError
    content.alert(
      "Unable to update chats",
      isPresented: Binding(
        get: { error != nil && current.renameRequest == nil && !current.isSavingRename },
        set: { if !$0 { list.dismissError() } })
    ) {
      Button("OK") { list.dismissError() }
    } message: {
      Text(error ?? "")
    }
  }
}

/// Picks a new tagline when the selection clears. The selection is read from the workspace
/// session's graph, so this applies under the workspace's Store provider.
private struct NewChatTaglineReset: ViewModifier {
  @Binding var taglineIndex: Int
  @ResolvedValue private var selection: String??

  init(store: WorkspaceStore, taglineIndex: Binding<Int>) {
    _taglineIndex = taglineIndex
    _selection = ResolvedValue(store.selectedThreadValue)
  }

  func body(content: Content) -> some View {
    content.onChange(of: selection ?? nil) { _, id in
      if id == nil { taglineIndex = Int.random(in: 0..<64) }
    }
  }
}

/// The selected chat. Its mention candidates are read from the workspace session's graph, so
/// the detail sits under the workspace's Store provider.
private struct WorkspaceChatDetail: View {
  let store: WorkspaceStore
  let conversation: ConversationStore
  let workspaceName: String?
  let notifications: NotificationService
  let topContentInset: CGFloat
  @ResolvedValue private var projects: [ChatProject]?
  @ResolvedValue private var threads: [ChatThread]?

  init(
    store: WorkspaceStore, conversation: ConversationStore, workspaceName: String?,
    notifications: NotificationService, topContentInset: CGFloat
  ) {
    self.store = store
    self.conversation = conversation
    self.workspaceName = workspaceName
    self.notifications = notifications
    self.topContentInset = topContentInset
    _projects = ResolvedValue(store.projects.confirmedValue)
    _threads = ResolvedValue(store.list.threadsValue)
  }

  var body: some View {
    ChatDetailView(
      conversation: conversation, workspaceName: workspaceName,
      didSend: { await notifications.requestAfterSend() },
      topContentInset: topContentInset,
      mentionSource: ComposerMentionSource(
        threads: threads ?? store.list.threads, projects: projects ?? store.projects.projects,
        threadID: conversation.thread.id),
      onFirstMessagePresented: { store.newChatSubmission?.presentMessage($0) },
      fork: { store.startFork($0, from: conversation) }
    )
  }
}

/// The new chat's composer. Its Project is read from the workspace session's graph, so the
/// composer sits under the workspace's Store provider.
private struct WorkspaceNewChatComposer: View {
  let store: WorkspaceStore
  let notifications: NotificationService
  let reduceMotion: Bool
  @ResolvedValue private var projects: [ChatProject]?
  @ResolvedValue private var threads: [ChatThread]?
  @ResolvedValue private var resolvedShell: WorkspaceStore.Shell?

  init(store: WorkspaceStore, notifications: NotificationService, reduceMotion: Bool) {
    self.store = store
    self.notifications = notifications
    self.reduceMotion = reduceMotion
    _projects = ResolvedValue(store.projects.confirmedValue)
    _threads = ResolvedValue(store.list.threadsValue)
    _resolvedShell = ResolvedValue(store.shellValue)
  }

  var body: some View {
    let shell = resolvedShell ?? store.shell
    VStack(spacing: 8) {
      if let attempt = shell.firstInput, shell.newChatSubmission == nil {
        FirstInputRecovery(store: store, attempt: attempt)
          .disabled(shell.isCreating)
      }
      ChatComposerView(
        isBusy: shell.isCreating,
        showsProgress: shell.isCreating, canStop: false,
        needsUpgrade: shell.needsUpgrade,
        error: shell.firstInput == nil ? shell.error : nil, attachmentURL: store.webURL,
        draftState: shell.newComposer,
        submit: {
          await store.sendNewChat(
            sendTransition: ConversationSendTransition(), reduceMotion: reduceMotion)
          await notifications.requestAfterSend()
        },
        refresh: nil,
        modelSelection: store.newModelSelection,
        connectorSelection: store.newModelSelection.connectors,
        mentionSource: ComposerMentionSource(
          threads: threads ?? store.list.threads, projects: projects ?? store.projects.projects,
          projectID: shell.newChatProjectID),
        workflowSource: store.composerWorkflows,
        placeholder: String(localized: "What can I help with?"),
        offersTasks: true,
        project: shell.newChatProjectID.flatMap { id in
          (projects ?? store.projects.projects).first { $0.id == id }
        },
        removeProject: store.removeNewChatProject
      )
      .disabled(shell.firstInput != nil)
    }
    .frame(maxWidth: ConversationCollectionRow.readableWidth)
    .frame(maxWidth: .infinity)
  }
}

private struct WorkspaceForkPresentation: ViewModifier {
  let store: WorkspaceStore
  @ResolvedValue private var fork: ChatForkStore??

  init(store: WorkspaceStore) {
    self.store = store
    _fork = ResolvedValue(store.navigationActions.forkValue, equals: { $0 === $1 })
  }

  func body(content: Content) -> some View {
    let flow = fork ?? store.fork
    return content.sheet(
      item: Binding(get: { flow }, set: { if $0 == nil { store.dismissFork() } })
    ) { flow in
      WorkspaceForkSheet(store: store, flow: flow)
    }
  }
}

/// The fork sheet. Its Project is read from the workspace session's graph.
private struct WorkspaceForkSheet: View {
  let store: WorkspaceStore
  let flow: ChatForkStore
  @ResolvedValue private var projects: [ChatProject]?
  @ResolvedValue private var threads: [ChatThread]?
  @ResolvedValue private var actionStatus: WorkspaceStore.ActionStatus?

  init(store: WorkspaceStore, flow: ChatForkStore) {
    self.store = store
    self.flow = flow
    _projects = ResolvedValue(store.projects.confirmedValue)
    _threads = ResolvedValue(store.list.threadsValue)
    _actionStatus = ResolvedValue(store.actionStatusValue)
  }

  var body: some View {
    ChatForkView(
      flow: flow, webURL: store.webURL, threads: threads ?? store.list.threads,
      projects: projects ?? store.projects.projects,
      needsUpgrade: (actionStatus ?? store.actionStatus).needsUpgrade, dismiss: store.dismissFork)
  }
}

private struct RequiredUpdateView: View {
  @State private var distribution: ClientDistribution?
  @State private var attempt = 0

  var body: some View {
    OkouEmptyState(
      "Update required", icon: "download",
      description: Text(
        "This build no longer supports the current API. Install the latest Okou build to continue."
      )
    ) {
      switch distribution {
      case .appStore:
        Link("Open App Store", destination: URL(string: "https://apps.apple.com/app/id6815550027")!)
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true))
      case .testFlight:
        Link("Open TestFlight", destination: URL(string: "itms-beta://")!)
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true))
      case .unknown:
        Button("Try again") { attempt += 1 }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true))
      case nil:
        ProgressView()
      }
    }
    .task(id: attempt) {
      distribution = await InstallationDistribution.shared.current(retryUnknown: attempt > 0)
    }
  }
}
