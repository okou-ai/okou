import CCStateSwiftUI
import ChatData
import SwiftUI

struct ComposerConnectorDetail: View {
  let store: ComposerConnectorStore
  let connector: ChatCatalogConnector
  @State private var permissionDestination: ComposerConnectorPermissionResources?
  @State private var accountDestination: ComposerConnectorAccountResources?
  /// The composer's confirmed connectors and remote access, kept in the session Store.
  @ResolvedValue private var resolvedSnapshot: ComposerConnectorStore.Snapshot?
  /// The authorization attempt, kept in the same Store.
  @ResolvedValue private var resolvedAuthorization: ConnectorActionStore.Presentation?
  /// The composer's writes, kept in the same Store.
  @ResolvedValue private var connectorStatus: ComposerConnectorStore.Status?

  init(store: ComposerConnectorStore, connector: ChatCatalogConnector) {
    self.store = store
    self.connector = connector
    _resolvedSnapshot = ResolvedValue(store.snapshotValue)
    _resolvedAuthorization = ResolvedValue(store.authorization.presentationValue)
    _connectorStatus = ResolvedValue(store.statusValue)
  }

  private var snapshot: ComposerConnectorStore.Snapshot { resolvedSnapshot ?? store.snapshot }
  private var authorization: ConnectorActionStore.Presentation {
    resolvedAuthorization ?? store.authorization.presentation
  }

  private var added: Bool {
    snapshot.connectors.contains { $0.target.connectorSlug == connector.slug }
  }

  private var isAuthorizing: Bool {
    authorization.isAuthorizing(target: .builtin(connector.slug))
  }

  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: OkouSpace.lg) {
        hero
        if let current = snapshot.connectors.first(where: {
          $0.target.connectorSlug == connector.slug
        }) {
          management(current)
        }
        facts
        // One method is already named under "Sign in with"; several are worth explaining.
        if connector.authMethods.count > 1 {
          methods
        }
      }
      .padding(.horizontal, OkouSpace.lg)
      .padding(.bottom, OkouSpace.xxl)
    }
    .okouGroupedBackground(OkouColor.background)
    .navigationTitle("")
    .navigationBarTitleDisplayMode(.inline)
    .connectorPermissionDestination(store: store, destination: $permissionDestination)
    .connectorAccountDestination(store: store, destination: $accountDestination)
  }

  private func management(_ current: ChatComposerConnector) -> some View {
    let reconnectIDs = snapshot.reconnectAccountIDs(for: current)
    return VStack(spacing: 0) {
      if !reconnectIDs.isEmpty {
        HStack(spacing: OkouSpace.sm) {
          Label("Reconnect required", okouSymbol: "triangle-alert", iconSize: OkouIconSize.inline)
            .font(.okou(.footnote)).foregroundStyle(OkouStatusColor.warning).lineLimit(1)
          Spacer(minLength: 0)
          Button("Reconnect") {
            if reconnectIDs.count == 1, let id = reconnectIDs.first {
              store.connect(target: current.target, accountID: id)
            } else {
              accountDestination = store.openAccounts(current, managesAccounts: true)
            }
          }
          .okouHoverEffect()
          .disabled(!(connectorStatus ?? store.status).canSend)
        }.frame(minHeight: OkouControl.listRow)
        Divider()
      }
      Button {
        accountDestination = store.openAccounts(current, managesAccounts: true)
      } label: {
        HStack {
          OkouRowLabel(Text("Manage accounts", tableName: "Connectors")) {
            OkouIcon("users", size: OkouIconSize.standard)
          }
          Spacer(minLength: 0)
          Text("\(current.access.accounts.count)").foregroundStyle(OkouColor.mutedForeground)
          OkouIcon("chevron-right", size: OkouIconSize.inline)
            .foregroundStyle(OkouColor.mutedForeground)
        }.frame(minHeight: OkouControl.listRow)
      }
      .foregroundStyle(OkouColor.foreground)
      .okouHoverEffect()
    }.padding(.horizontal, OkouSpace.lg).modifier(OkouSurfaceStyle())
  }

  private var hero: some View {
    VStack(spacing: OkouSpace.md) {
      OkouLogoTile(size: OkouControl.logoTileLarge) {
        ConnectorLogo(icon: connector.icon, pointSize: OkouIconSize.partnerLogoLarge)
      }
      VStack(spacing: OkouSpace.xs) {
        Text(connector.label)
          .font(.okou(.title3).weight(.semibold))
          .foregroundStyle(OkouColor.foreground)
        Text(connector.description)
          .font(.okou(.subheadline))
          .foregroundStyle(OkouColor.mutedForeground)
          .multilineTextAlignment(.center)
          .textSelection(.enabled)
      }
      HStack(spacing: OkouSpace.sm) {
        if let target = connector.configurationTarget {
          Button {
            store.connect(target: target)
          } label: {
            if added {
              OkouCompactButtonLabel("Add account", icon: "plus", isBusy: isAuthorizing)
            } else {
              OkouCompactButtonLabel("Connect", icon: "plug", isBusy: isAuthorizing)
            }
          }
          .buttonStyle(OkouButtonStyle(isPrimary: !added, isCompact: true))
          .disabled(authorization.active != nil)
          .accessibilityValue(isAuthorizing ? Text("Connecting…") : Text(""))
          .accessibilityIdentifier("connector-connect")
        } else {
          Text("Connector unavailable")
            .font(.okou(.footnote))
            .foregroundStyle(OkouColor.mutedForeground)
        }
        if connector.permissionSummary.hasPermissions
          && store.canConfigurePermissions(slug: connector.slug, in: snapshot)
        {
          Button {
            permissionDestination = store.openPermissions(
              slug: connector.slug, label: connector.label)
          } label: {
            OkouCompactButtonLabel("Permissions", icon: "shield-check")
          }
          .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
        }
      }
      .padding(.top, OkouSpace.sm)
    }
    .frame(maxWidth: .infinity)
    .padding(OkouSpace.xl)
    .modifier(OkouSurfaceStyle())
  }

  private var facts: some View {
    VStack(spacing: 0) {
      if !snapshot.connectors.contains(where: { $0.target.connectorSlug == connector.slug }) {
        factRow("Status") { Text("Not connected") }
        Divider()
      }
      factRow("Category") { Text(ConnectorCategoryName.full(connector.category)) }
      if !connector.authMethods.isEmpty {
        Divider()
        factRow("Sign in with") {
          Text(connector.authMethods.map(\.label).joined(separator: ", "))
        }
      }
    }
    .padding(.horizontal, OkouSpace.lg)
    .modifier(OkouSurfaceStyle())
  }

  private func factRow<Value: View>(_ label: LocalizedStringKey, @ViewBuilder value: () -> Value)
    -> some View
  {
    HStack(spacing: OkouSpace.md) {
      Text(label).foregroundStyle(OkouColor.mutedForeground)
      Spacer(minLength: 0)
      value().foregroundStyle(OkouColor.foreground).multilineTextAlignment(.trailing)
    }
    .font(.okou(.subheadline))
    .frame(minHeight: OkouControl.listRow)
  }

  private var methods: some View {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      Text("Connection methods").okouSectionHeader()
      VStack(alignment: .leading, spacing: 0) {
        ForEach(Array(connector.authMethods.enumerated()), id: \.offset) { index, method in
          if index > 0 { Divider() }
          VStack(alignment: .leading, spacing: OkouSpace.two) {
            Text(method.label).font(.okou(.subheadline).weight(.medium))
            if let description = method.description, !description.isEmpty {
              Text(description)
                .font(.okou(.footnote))
                .foregroundStyle(OkouColor.mutedForeground)
            }
          }
          .padding(.vertical, OkouSpace.md)
          .frame(maxWidth: .infinity, alignment: .leading)
        }
      }
      .padding(.horizontal, OkouSpace.lg)
      .modifier(OkouSurfaceStyle())
    }
  }
}
