import CCStateSwiftUI
import SwiftUI
import UIKit

/// The appearance the user chose in Settings; the app root applies it.
enum OkouAppearancePreference: String, CaseIterable, Identifiable {
  case system, light, dark

  static let storageKey = "okou.appearance"

  var id: String { rawValue }

  var colorScheme: ColorScheme? {
    switch self {
    case .system: nil
    case .light: .light
    case .dark: .dark
    }
  }

  var title: LocalizedStringKey {
    switch self {
    case .system: "System"
    case .light: "Light"
    case .dark: "Dark"
    }
  }
}

/// Account-wide actions live apart from chat-scoped model and service settings.
struct ChatSettingsView: View {
  let store: WorkspaceStore
  @Environment(\.accountWorkspaces) private var memberships
  let authentication: AuthenticationService
  let notifications: NotificationService
  @Binding var accountError: String?
  @Environment(\.dismiss) private var dismiss
  @Environment(\.openURL) private var openURL
  @Environment(\.scenePhase) private var scenePhase
  @AppStorage(OkouAppearancePreference.storageKey) private var appearance =
    OkouAppearancePreference.system.rawValue
  @State private var signingOut = false
  @State private var confirmsSignOut = false
  @State private var connectors: ComposerConnectorStore?
  @State private var showsRemoteDevices = false

  private static let securityURL = URL(string: "https://www.okou.ai/en/security")!
  #if STAGING
    private static let accountSecurityURL = URL(
      string: "https://informed-calf-6.accounts.dev/user/security")!
  #else
    private static let accountSecurityURL = URL(string: "https://accounts.okou.ai/user/security")!
  #endif
  private static let supportEmail = "contact@okou.ai"

  var body: some View {
    NavigationStack {
      Form {
        Section { profile }
        Section {
          workspaceRow
          Link(destination: store.webURL) {
            OkouRowLabel(
              "Open Okou on web", okouSymbol: "arrow-up-right", slot: OkouAvatarSize.account)
          }
        } header: {
          Text("Workspace").okouSectionHeader()
        }
        Section {
          Button {
            if notifications.status == .denied {
              openURL(URL(string: UIApplication.openNotificationSettingsURLString)!)
            } else {
              Task { await notifications.enable() }
            }
          } label: {
            OkouValueRow(value: Text(notificationStatus)) {
              settingsLabel("Notifications", icon: "bell")
            }
          }
          if notifications.registrationError != nil {
            Button {
              Task { await notifications.retryRegistration() }
            } label: {
              settingsLabel("Retry notification setup", icon: "bell-ring")
            }
          }
          Picker(selection: $appearance) {
            ForEach(OkouAppearancePreference.allCases) { option in
              Text(option.title).tag(option.rawValue)
            }
          } label: {
            settingsLabel("Appearance", icon: "sun-moon")
          }
          .okouValuePicker()
          Button {
            openURL(URL(string: UIApplication.openSettingsURLString)!)
          } label: {
            OkouValueRow(
              value: Text(
                Locale.current.localizedString(
                  forLanguageCode: Locale.current.language.languageCode?.identifier ?? "en") ?? "")
            ) {
              settingsLabel("Language", icon: "languages")
            }
          }
        } header: {
          Text("Preferences").okouSectionHeader()
        } footer: {
          Text(
            "Notifications tell you when a chat finishes. Choose connectors under + in the message composer."
          )
          .okouSectionNote()
        }
        StoreProvider(store.settingsResources.store) {
          SettingsConnectionsSection(
            resources: store.settingsResources.remoteDevices,
            openConnectors: openConnectors, openRemoteDevices: openRemoteDevices)
          SettingsModelsSection(models: store.modelStore)
        }
        if let consent = store.aiDataSharingConsent {
          // The switch reads the account's answer from the workspace session's Store.
          StoreProvider(consent.store) { SettingsAIDataSharingSection(consent: consent) }
        }
        Section {
          Link(destination: URL(string: "mailto:\(Self.supportEmail)")!) {
            OkouValueRow(value: Text(verbatim: Self.supportEmail)) {
              settingsLabel("Contact support", icon: "life-buoy")
            }
          }
          Link(destination: Self.securityURL) {
            settingsLabel("Security & privacy", icon: "shield-check")
          }
          OkouValueRow(value: Text(verbatim: Self.version).monospacedDigit()) {
            settingsLabel("Version", icon: "info")
          }
          .textSelection(.enabled)
        } header: {
          Text("Support").okouSectionHeader()
        }
        #if DEBUG
          // Debug builds only: the live design system, pushed here so Back returns to
          // Settings and ✕ closes Settings from any page. English only, so it never enters
          // the string catalog.
          Section {
            NavigationLink {
              OkouDesignSystemCatalog(close: { dismiss() })
            } label: {
              OkouRowLabel(Text(verbatim: "Design system")) {
                OkouIcon("layout-grid", size: OkouIconSize.standard)
              }
            }
            NavigationLink {
              ResultStylesPage()
                .toolbar { OkouCloseToolbarItem { dismiss() } }
            } label: {
              OkouRowLabel(Text(verbatim: "Results in a chat")) {
                OkouIcon("images", size: OkouIconSize.standard)
              }
            }
          } header: {
            Text(verbatim: "Developer").okouSectionHeader()
          } footer: {
            Text(verbatim: "Only in Debug builds.").okouSectionNote()
          }
        #endif
        Section {
          Button(role: .destructive) {
            confirmsSignOut = true
          } label: {
            HStack {
              settingsLabel("Sign out", icon: "log-out")
              if signingOut {
                Spacer()
                ProgressView()
              }
            }
            .foregroundStyle(OkouColor.destructive)
          }
          .disabled(signingOut)
          .signOutConfirmation(isPresented: $confirmsSignOut, signOut: signOut)
        } header: {
          Text("Account").okouSectionHeader()
        } footer: {
          Link(destination: Self.accountSecurityURL) {
            Text("Delete account")
              .underline()
              .okouSectionNote()
              .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
              .contentShape(Rectangle())
          }
          .buttonStyle(.plain)
          .padding(.top, OkouSpace.sm)
        }
      }
      .okouGroupedBackground()
      .font(.okou(.body))
      .tint(OkouColor.foreground)
      .navigationTitle("Settings")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar { OkouCloseToolbarItem { dismiss() } }
      .navigationDestination(
        isPresented: Binding(
          get: { connectors != nil },
          set: {
            if !$0 {
              connectors?.close()
              connectors = nil
            }
          })
      ) {
        if let connectors { SettingsConnectorsView(store: connectors) }
      }
      .navigationDestination(isPresented: $showsRemoteDevices) {
        StoreProvider(store.settingsResources.store) {
          ComputerDestination(
            resources: store.settingsResources.remoteDevices, webURL: store.webURL)
        }
      }
      .onChange(of: scenePhase) { _, current in
        if current == .active {
          store.prepareSettings()
        }
      }
    }
    .background {
      if let connectors {
        // Keep authorization mounted while connector and account pages are pushed. Its web
        // page is read from the connectors' Store.
        StoreProvider(connectors.graph) {
          Color.clear.connectorAuthorizationPresentation(store: connectors)
        }
      }
    }
    .onDisappear {
      connectors?.close()
      connectors = nil
    }
  }

  private func openRemoteDevices() {
    showsRemoteDevices = true
  }

  private func openConnectors() {
    let models = store.modelStore
    connectors = ComposerConnectorStore(
      service: models.connectorAccess, authorizationService: models.connectorAuthorization,
      webURL: store.webURL, graph: models.stateStore, includesRemote: false,
      didFail: { [weak models] in models?.report($0) })
  }

  private var profile: some View {
    let profile = authentication.profile
    var email: Text?
    if let address = profile?.email, profile?.name != nil {
      email = Text(verbatim: address)
    }
    // The account and the workspace below share one mark size and one text edge.
    return OkouAccountRowLabel(
      Text(profile?.name ?? profile?.email ?? String(localized: "Signed in")), detail: email
    ) {
      OkouProfileAvatar(
        imageURL: profile?.imageURL, hasImage: profile?.hasImage ?? false,
        size: OkouAvatarSize.account, name: profile?.name ?? profile?.email,
        cachedImage: authentication.presentation?.image("profile"), usesSharedImage: true)
    }
  }

  @ViewBuilder private var workspaceRow: some View {
    if let id = authentication.presentationWorkspaceID(in: memberships),
      let workspace = authentication.workspacePresentation(id, in: memberships)
    {
      OkouRowLabel(Text(workspace.name), slot: OkouAvatarSize.account) {
        OkouWorkspaceLogo(
          workspaceID: workspace.id, name: workspace.name,
          imageURL: workspace.imageURL, hasImage: workspace.hasImage,
          size: OkouAvatarSize.account,
          cachedImage: authentication.presentation?.image("workspace:" + workspace.id),
          usesSharedImage: true)
      }
    }
  }

  private var notificationStatus: LocalizedStringKey {
    switch notifications.status {
    case .authorized: "On"
    case .denied: "Off in Settings"
    default: "Turn on"
    }
  }

  private static var version: String {
    let info = Bundle.main.infoDictionary
    let version = info?["CFBundleShortVersionString"] as? String ?? "–"
    let build = info?["CFBundleVersion"] as? String ?? "–"
    return "\(version) (\(build))"
  }

  private func signOut() {
    signingOut = true
    Task {
      defer { signingOut = false }
      do {
        try await notifications.signOut(authentication: authentication)
        dismiss()
      } catch {
        accountError = error.localizedDescription
        dismiss()
      }
    }
  }

  private func settingsLabel(_ title: LocalizedStringKey, icon: String) -> some View {
    OkouRowLabel(title, okouSymbol: icon)
  }

}

/// Turns the account's AI data sharing off, or back on, outside the composer's question.
private struct SettingsAIDataSharingSection: View {
  let consent: AIDataSharingConsent
  /// Nil until the saved answer is read.
  @ResolvedValue private var answer: Bool??

  init(consent: AIDataSharingConsent) {
    self.consent = consent
    _answer = ResolvedValue(consent.answer)
  }

  var body: some View {
    let granted = answer ?? nil
    Section {
      Toggle(
        isOn: Binding(
          get: { granted ?? false },
          set: { allowed in
            if allowed { consent.grant() } else { consent.withdraw() }
          })
      ) {
        OkouRowLabel(Text("Share with AI services", tableName: "AIDataSharing")) {
          OkouIcon("share-2", size: OkouIconSize.standard)
        }
      }
      .tint(OkouColor.primary400)
      .disabled(granted == nil)
      .accessibilityIdentifier("ai-data-sharing")
    } header: {
      Text("Privacy", tableName: "AIDataSharing").okouSectionHeader()
    } footer: {
      // On, the switch says enough. Off, the note says what turning it on shares.
      if granted == false {
        Text(
          "To reply and complete your tasks, Okou sends your messages, attachments, voice recordings and content from connected apps to third-party AI services: OpenRouter and the model providers it uses, fal.ai and the image model providers it uses, Anthropic, OpenAI, Google and Perplexity. Nothing is sent unless you allow it.",
          tableName: "AIDataSharing"
        )
        .okouSectionNote()
      }
    }
  }
}

private struct SettingsModelsSection: View {
  let models: ChatModelStore
  @ResolvedValue private var canLinkSubscriptions: Bool?
  /// The last confirmed switches answer until the current read resolves.
  @ResolvedValue private var snapshot: ChatModelStore.Snapshot?

  init(models: ChatModelStore) {
    self.models = models
    _canLinkSubscriptions = ResolvedValue(task: models.subscriptionLinkingEnabled, keepLast: true)
    _snapshot = ResolvedValue(models.snapshotValue)
  }

  var body: some View {
    let lastKnown = (snapshot ?? models.snapshot).switches?.canLinkSubscriptions
    if (canLinkSubscriptions ?? lastKnown) == true {
      Section {
        NavigationLink {
          PersonalSubscriptionsView(store: models.subscriptions)
        } label: {
          OkouRowLabel("Subscriptions", okouSymbol: "cpu")
        }
      } header: {
        Text("Models").okouSectionHeader()
      }
    }
  }
}
