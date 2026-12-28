import CCStateSwiftUI
import ChatData
import SwiftUI

struct ComposerConnectorTools: View {
  let store: ComposerConnectorStore
  @LoadableValue private var remote: Loadable<ChatRemotesOverview>
  /// The composer's confirmed connectors and remote access, kept in the session Store.
  @ResolvedValue private var resolvedSnapshot: ComposerConnectorStore.Snapshot?

  init(store: ComposerConnectorStore, resources: ComposerConnectorResources) {
    self.store = store
    _remote = LoadableValue(task: resources.remote, keepLast: true)
    _resolvedSnapshot = ResolvedValue(store.snapshotValue)
  }

  private var snapshot: ComposerConnectorStore.Snapshot { resolvedSnapshot ?? store.snapshot }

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
        if let overview = snapshot.remotes {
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
