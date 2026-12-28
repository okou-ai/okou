#if DEBUG
  import CCState
  import ChatData
  import ChatDomain
  import SwiftUI

  /// On-demand native acceptance uses production cards and an isolated HTTP boundary.
  struct ComputerAuthorizationGallery: View {
    @State private var preview = Result { try ComputerAuthorizationPreview() }

    var body: some View {
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.lg) {
          Text(verbatim: "Local preview · No computer access is granted")
            .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
          switch preview {
          case .success(let preview):
            ComputerAuthorizationCard(store: preview.card, loadsState: true)
          case .failure(let error):
            Text(verbatim: error.localizedDescription)
          }
        }
        .padding(OkouControl.pageInset)
      }
      .background(OkouColor.background)
      .navigationTitle(Text(verbatim: "Cloud Browser authorization"))
      .navigationBarTitleDisplayMode(.inline)
      .onDisappear { if case .success(let preview) = preview { preview.close() } }
    }
  }

  @MainActor private final class ComputerAuthorizationPreview {
    let card: ComputerAuthorizationStore
    private let session: URLSession
    private let host: String

    init() throws {
      host = UUID().uuidString.lowercased() + ".chat-cards.invalid"
      guard let origin = URL(string: "https://" + host) else { throw APIClientError.invalidURL }
      let configuration = URLSessionConfiguration.ephemeral
      configuration.protocolClasses = [ChatCardsPreviewTransport.self]
      session = URLSession(configuration: configuration)
      let client = APIClient(baseURL: origin, clientVersion: "1.0.0", session: session) {
        "local-preview"
      }
      let sync = ChatSync(client: client)
      let commands = ChatCommands(client: client, sync: sync)
      let thread = ChatThread(
        id: ChatCardsPreviewTransport.threadID,
        title: "Preview",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
      guard
        let action = ChatComputerAuthorizationAction.parse(
          "/browser/authorize/preview_browser", webURL: origin, threadID: thread.id)
      else { throw APIClientError.invalidURL }
      card = ComputerAuthorizationStore(
        action: action, thread: thread, commands: commands, sync: sync, graph: CCState.Store(),
        didFail: { _ in }, didContinue: {})
      card.activate()
    }

    func close() {
      card.close()
      session.invalidateAndCancel()
      ChatCardsPreviewTransport.retire(host: host)
    }
  }
#endif
