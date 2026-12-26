import CCStateSwiftUI
import ChatData
import SwiftUI

struct ComposerConnectorTools: View {
  let store: ComposerConnectorStore
  @LoadableValue private var remote: Loadable<ChatRemotesOverview>
  /// The composer's confirmed connectors and remote access, kept in the session Store.
  @ResolvedValue private var resolvedSnapshot: ComposerConnectorStore.Snapshot?
  /// The composer's writes and a new chat's pending choices, kept in the same Store.
  @ResolvedValue private var resolvedConnectorStatus: ComposerConnectorStore.Status?

  init(store: ComposerConnectorStore, resources: ComposerConnectorResources) {
    self.store = store
    _remote = LoadableValue(task: resources.remote, keepLast: true)
    _resolvedSnapshot = ResolvedValue(store.snapshotValue)
    _resolvedConnectorStatus = ResolvedValue(store.statusValue)
  }

  private var snapshot: ComposerConnectorStore.Snapshot { resolvedSnapshot ?? store.snapshot }
  private var connectorStatus: ComposerConnectorStore.Status {
    resolvedConnectorStatus ?? store.status
  }

  var body: some View {
    Section {
      switch remote {
      case .loading where snapshot.remotes == nil:
        ComposerConnectorSkeletonRows("Loading remote access…")
      case .hasError(let error):
        ConnectorLoadError(
          error: ComposerConnectorResources.message(for: error, in: .remote)
        ) { await store.refresh() }
      case .loading, .hasData:
        if store.threadID == nil {
          Toggle(
            isOn: Binding(
              get: { connectorStatus.draftComputerAccess(in: snapshot).cloudBrowserEnabled },
              set: { store.setDraftCloudBrowserEnabled($0) })
          ) { OkouRowLabel("Cloud Browser", okouSymbol: "globe") }
          .tint(OkouColor.primary400)
          .disabled(!connectorStatus.canSend || snapshot.remotes?.cloudBrowserAvailable != true)
        } else if let overview = snapshot.remotes {
          OkouRowLabel(
            Text("Cloud Browser"),
            detail: overview.cloudBrowserAvailable
              ? Text("Available in this workspace", tableName: "Computers")
              : Text("Unavailable in this workspace", tableName: "Computers")
          ) { OkouIcon("globe", size: OkouIconSize.standard) }
          .accessibilityElement(children: .combine)
        }
      }
    }
  }
}
