#if DEBUG || STAGING
  import CCState
  import ChatData
  import SwiftUI

  /// Runs the real card against a local read-only fixture for device screenshots.
  struct MailCardGallery: View {
    @State private var preview = Result { try MailCardPreview() }

    var body: some View {
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.lg) {
          Text("Above the card · design review notes")
            .accessibilityIdentifier("mail-preview-above")
          switch preview {
          case .success(let value):
            MailDraftCard(store: value.card, loadsState: true)
          case .failure(let error):
            Text(verbatim: error.localizedDescription)
          }
          Text("Below the card · next steps")
            .accessibilityIdentifier("mail-preview-below")
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(OkouControl.pageInset)
        .font(.okou(.body))
      }
      .background(OkouColor.background)
      .navigationTitle("Email card preview")
      .navigationBarTitleDisplayMode(.inline)
    }
  }

  @MainActor private final class MailCardPreview {
    let card: MailDraftCardStore

    init() throws {
      guard let origin = URL(string: "https://mail-card-preview.invalid") else {
        throw APIClientError.invalidURL
      }
      let configuration = URLSessionConfiguration.ephemeral
      configuration.protocolClasses = [MailCardPreviewTransport.self]
      let client = APIClient(
        baseURL: origin, clientVersion: "1.0.0", session: URLSession(configuration: configuration)
      ) { "local-preview" }
      card = MailDraftCardStore(
        id: MailCardPreviewTransport.id, client: client, graph: CCState.Store(),
        didFail: { _ in }, didBeginMutation: { _ in })
      card.activate()
    }
  }

  private final class MailCardPreviewTransport: URLProtocol, @unchecked Sendable {
    static let id = "73d13ba5-6f77-40c4-8a3d-978a47ab1101"

    override static func canInit(with request: URLRequest) -> Bool {
      request.url?.host() == "mail-card-preview.invalid"
    }

    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
      guard let url = request.url, request.httpMethod == "GET",
        url.path == "/api/mail/drafts/\(Self.id)",
        let response = HTTPURLResponse(
          url: url, statusCode: 200, httpVersion: "HTTP/1.1",
          headerFields: ["Content-Type": "application/json"])
      else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      let body = #"""
        {
          "mailDraftId": "\#(Self.id)",
          "mailDraftUrl": "https://mail-card-preview.invalid/mail/drafts/\#(Self.id)",
          "mailDraft": {
            "version": 3, "provider": "gmail",
            "gmailDraftId": "qa-draft", "gmailThreadId": "qa-thread",
            "gmailMessageId": "qa-message", "sentGmailMessageId": "qa-sent",
            "from": "team@example.com", "to": ["alex@example.com"],
            "cc": [], "bcc": [], "references": [], "attachments": [],
            "subject": "Design review follow-up",
            "body": "Hi Alex,\n\nHere is the recap from our design review. The email summary should stay in place when the full message opens. The details view can scroll independently so long messages remain easy to read.\n\nFor this preview, we compare the summary before opening, the open details view, and the chat after closing.\n\nThanks,\nThe QA team",
            "status": "sent", "detailAvailable": true,
            "createdAt": "2026-12-01T10:00:00Z", "updatedAt": "2026-12-01T10:00:00Z",
            "sentAt": "2026-12-01T10:00:00Z"
          }
        }
        """#
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: Data(body.utf8))
      client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
  }
#endif
