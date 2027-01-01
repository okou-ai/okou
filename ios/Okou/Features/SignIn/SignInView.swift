import CCState
import CCStateSwiftUI
import ChatData
import ClerkKit
import SwiftUI

extension EnvironmentValues {
  @Entry var accountWorkspaces: [WorkspacePresentation]?
}

/// Preserve the app root's identity while Clerk establishes or replaces its session.
struct AccountMembershipRoot: View {
  let lifecycle: AppLifecycle
  private static let signedOut = CCState.Store()
  private static let empty = Computed<[WorkspacePresentation]?> { _ in nil }

  var body: some View {
    let resources = lifecycle.authentication.currentMemberships
    StoreProvider(resources?.store ?? Self.signedOut) {
      AccountMembershipReader(lifecycle: lifecycle, signal: resources?.confirmedValue ?? Self.empty)
    }
  }
}

private struct AccountMembershipReader: View {
  let lifecycle: AppLifecycle
  @ResolvedValue private var confirmed: [WorkspacePresentation]??

  init(lifecycle: AppLifecycle, signal: Computed<[WorkspacePresentation]?>) {
    self.lifecycle = lifecycle
    _confirmed = ResolvedValue(signal)
  }

  var body: some View {
    AppRootView(lifecycle: lifecycle, memberships: confirmed ?? nil)
  }
}

struct SignInView: View {
  let authentication: AuthenticationService
  let webURL: URL

  var body: some View {
    let isLoading = authentication.isLoading
    Group {
      if let clerk = authentication.clerk, !isLoading,
        !authentication.needsWorkspaceSelection, clerk.environment != nil
      {
        NativeAuthView(clerk: clerk) { await authentication.refresh() }
      } else {
        SignInPage(webURL: webURL, alignment: isLoading ? .center : .leading) {
          if isLoading {
            ProgressView("Restoring your session…")
              .multilineTextAlignment(.center)
          } else if authentication.needsWorkspaceSelection {
            WorkspaceSignInView(authentication: authentication)
          } else {
            unavailableView
          }
        }
      }
    }
    .environment(\.locale, Locale(identifier: "en"))
  }

  private var unavailableView: some View {
    ViewThatFits(in: .vertical) {
      unavailableContent.fixedSize(horizontal: false, vertical: true)
      ScrollView { unavailableContent }
    }
    .scrollBounceBehavior(.basedOnSize)
  }

  private var unavailableContent: some View {
    VStack(alignment: .leading, spacing: OkouSpace.xl) {
      OkouIcon("user-round-x", size: OkouIconSize.emptyState)
        .foregroundStyle(OkouColor.mutedForeground)
        .frame(width: OkouControl.emptyStateMark, height: OkouControl.emptyStateMark)
        .background(OkouColor.stateHover, in: Circle())
        .accessibilityHidden(true)
      Text("Unable to sign in")
        .font(.okou(.title2).weight(.semibold))
        .accessibilityAddTraits(.isHeader)
      Text(
        authentication.errorMessage
          ?? String(localized: "Sign-in could not be loaded. Please try again.")
      )
      .font(.okou(.subheadline))
      .foregroundStyle(OkouColor.mutedForeground)
      .fixedSize(horizontal: false, vertical: true)
      // The same filled and outline buttons as the rest of sign-in (NativeAuthView).
      VStack(spacing: OkouSpace.md) {
        Button("Try again") { Task { await authentication.refresh() } }
          .buttonStyle(OkouButtonStyle(isPrimary: true))
        Link("Open Okou on the web", destination: webURL)
          .buttonStyle(OkouButtonStyle(isPrimary: false))
      }
    }
  }
}

private struct WorkspaceSignInView: View {
  let authentication: AuthenticationService

  var body: some View {
    if let resources = authentication.currentMemberships {
      StoreProvider(resources.store) {
        WorkspaceSignInContent(
          authentication: authentication, setup: resources.setup, scopeID: resources.scopeID,
          memberships: resources.value)
      }
      .id(resources.scopeID)
    } else {
      OkouLoadingRow("Loading workspaces…")
    }
  }
}

private struct WorkspaceSignInContent: View {
  let authentication: AuthenticationService
  let setup: FirstWorkspaceSetup
  private let scopeID: String
  @Environment(\.accountWorkspaces) private var confirmed
  private var workspaces: [WorkspacePresentation] { confirmed ?? [] }
  @LoadableValue private var memberships: Loadable<[WorkspacePresentation]>
  @State private var actionError: String?
  @State private var confirmsSignOut = false

  init(
    authentication: AuthenticationService, setup: FirstWorkspaceSetup, scopeID: String,
    memberships: Signal<Task<[WorkspacePresentation], Error>>
  ) {
    self.authentication = authentication
    self.setup = setup
    self.scopeID = scopeID
    _memberships = LoadableValue(task: memberships)
  }

  var body: some View {
    ViewThatFits(in: .vertical) {
      content.fixedSize(horizontal: false, vertical: true)
      ScrollView { content }
    }
    .scrollBounceBehavior(.basedOnSize)
    .tint(OkouAuthTheme.primary)
  }

  private var content: some View {
    VStack(alignment: .leading, spacing: OkouSpace.xl) {
      Text("Choose a workspace")
        .font(.okou(.title2).weight(.semibold))
        .accessibilityAddTraits(.isHeader)
      Text("Continue with one of your workspaces.")
        .font(.okou(.subheadline))
        .foregroundStyle(OkouColor.mutedForeground)
      if memberships.state == .loading && workspaces.isEmpty {
        OkouLoadingRow("Loading workspaces…")
      } else if workspaces.isEmpty && setup.invitations.isEmpty
        && memberships.error == nil && authentication.errorMessage == nil
      {
        VStack(alignment: .leading, spacing: OkouSpace.lg) {
          Text("You need a workspace invitation to continue.")
            .foregroundStyle(OkouColor.mutedForeground)
          Button("Refresh workspaces") { Task { await authentication.refresh() } }
            .buttonStyle(OkouButtonStyle(isPrimary: false))
        }
      } else {
        VStack(spacing: OkouSpace.md) {
          ForEach(setup.invitations) { invitation in
            Button("Join \(invitation.publicOrganizationData.name)") {
              Task {
                do {
                  try await authentication.acceptInvitation(invitation)
                } catch {
                  guard !Task.isCancelled, authentication.membershipResources?.scopeID == scopeID
                  else { return }
                  actionError = error.localizedDescription
                }
              }
            }
            .buttonStyle(OkouProviderButtonStyle())
            .disabled(setup.acceptingInvitation || authentication.isSwitchingWorkspace)
          }
          ForEach(workspaces) { workspace in
            Button {
              Task {
                do {
                  try await authentication.switchWorkspace(workspace.id)
                } catch {
                  guard !Task.isCancelled, authentication.membershipResources?.scopeID == scopeID
                  else { return }
                  actionError = error.localizedDescription
                }
              }
            } label: {
              HStack(spacing: OkouSpace.md) {
                OkouWorkspaceLogo(
                  workspaceID: workspace.id, name: workspace.name,
                  imageURL: workspace.imageURL, hasImage: workspace.hasImage
                )
                .accessibilityHidden(true)
                Text(workspace.name)
                  .font(.okou(.body).weight(.medium))
                  .multilineTextAlignment(.leading)
                Spacer(minLength: OkouSpace.sm)
                OkouIcon("chevron-right", size: OkouIconSize.accessory)
                  .foregroundStyle(OkouColor.mutedForeground)
                  .accessibilityHidden(true)
              }
              .frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(OkouProviderButtonStyle())
            .disabled(setup.acceptingInvitation || authentication.isSwitchingWorkspace)
          }
        }
      }
      if let error = actionError ?? memberships.error?.localizedDescription
        ?? authentication.errorMessage
      {
        OkouLoadErrorRow(message: error) {
          actionError = nil
          await authentication.refresh()
        }
      }
      Button("Sign out") { confirmsSignOut = true }
        .buttonStyle(OkouButtonStyle(isPrimary: false))
        .signOutConfirmation(isPresented: $confirmsSignOut) {
          Task {
            do {
              try await authentication.signOut()
            } catch {
              guard !Task.isCancelled, authentication.membershipResources?.scopeID == scopeID
              else { return }
              actionError = error.localizedDescription
            }
          }
        }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
  }
}
