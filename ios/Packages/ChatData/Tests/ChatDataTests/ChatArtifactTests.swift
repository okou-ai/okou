import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

final class ChatArtifactTests: XCTestCase {
  private let webURL = URL(string: "https://app.okou.ai")!
  private let reference = "123456781234423482341234567890ab"

  func testRecognizedReferencesKeepIdentityAndRejectForeignOrMalformedReferences() throws {
    let apiURL = URL(string: "https://api.okou.ai")!
    let path = "/artifacts/\(reference).html#slide-2"
    func parse(_ value: String) -> ChatArtifact? {
      ChatArtifactReference.parse(value, webURL: webURL, apiURL: apiURL)
    }
    let relative = try XCTUnwrap(parse(path))
    XCTAssertEqual(relative.source, .reference(reference + ".html", fragment: "slide-2"))
    XCTAssertEqual(parse(webURL.absoluteString + path), relative)
    for value in [
      "https://app.okou.ai.evil.invalid" + path, "https://evil.invalid" + path,
      "https://app.okou.ai:8443" + path,
      "https://user@app.okou.ai" + path, "/artifacts/\(reference).html?token=secret#slide-2",
      "//app.okou.ai" + path,
      "/artifacts/invalid.png", "/artifacts/\(reference).HTML", "/artifacts/\(reference).html?x=1",
      "javascript:alert(1)", "https://example.com/report.pdf",
      "https://static.okou.ai/unlisted.html", "https://demo.sites.vm7.io/",
      "https://not-okou.app/page", "https://files.sites.vm7.io/ordinary.html"
    ] { XCTAssertNil(parse(value), value) }
    let legacy = try XCTUnwrap(
      ChatArtifactReference.parse(
        "/f/reader/id/report.pdf?temporary=discarded#page=2", webURL: webURL, apiURL: apiURL))
    XCTAssertEqual(
      legacy.source,
      .published(URL(string: "https://cdn.vm0.io/artifacts/user_reader/id/report.pdf#page=2")!))
    for value in [
      "https://a.okou.io/abcdefgh12.pdf", "https://files.sites.vm7.io/1234567890abcdef12345678.pdf",
      "https://cdn.okou.io/artifacts/user/id/report.pdf", "/f/user/id/report.pdf",
      "https://demo.okou.app/", "https://demo.sites.vm0.io/",
      "https://www.okou.ai/f/reader/id/report.pdf",
      "https://platform.okou.ai/f/reader/id/report.pdf",
      "https://a.okou.io/abcdefgh12.tar.gz"
    ] { XCTAssertNotNil(parse(value), value) }
  }

  func testHostedSitesResolveAuthorizedPreviewsWithoutChangingTheirStableLinks() async throws {
    let sourceURL = URL(
      string: "https://court.okou.app/lessons/serve%20practice.html?view=week%2F2#drill%203")!
    let previewURL = URL(string: "https://site-preview.example.invalid/")!
    let coverURL = URL(string: "https://cover.example.invalid/preview.png")!
    let fixture = ChatHTTPFixture { request in
      guard request.url?.path == "/api/host/sites/court/preview" else {
        throw URLError(.unsupportedURL)
      }
      XCTAssertEqual(request.httpMethod, "GET")
      XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer scope-token")
      XCTAssertEqual(
        URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems,
        [URLQueryItem(name: "hostname", value: "court.okou.app")])
      return ChatHTTPResponse(
        body: """
          {"url":"\(previewURL)","expiresAt":"2099-01-01T00:00:00Z","previewImageUrl":"\(coverURL)"}
          """)
    }
    let artifact = try XCTUnwrap(
      ChatArtifactReference.parse(
        sourceURL.absoluteString, webURL: webURL, apiURL: fixture.baseURL))
    XCTAssertEqual(artifact.source, .hostedSite(sourceURL))
    XCTAssertEqual(artifact.source.websiteShareURL, sourceURL)
    let resolved = try await commands(fixture).artifacts.resolve(artifact)
    XCTAssertEqual(resolved.artifact, artifact)
    XCTAssertEqual(resolved.artifact.source.websiteShareURL, sourceURL)
    XCTAssertNotEqual(resolved.contentURL.host, sourceURL.host)
    XCTAssertEqual(
      resolved.contentURL.absoluteString,
      "https://site-preview.example.invalid/lessons/serve%20practice.html?view=week%2F2#drill%203")
    XCTAssertEqual(resolved.previewImageURL, coverURL)
    XCTAssertNotNil(resolved.expiresAt)
  }

  func testOnlyStableWebsiteAddressesCanBeSharedAsLinks() throws {
    let api = URL(string: "https://api.okou.ai")!
    let stable = [
      "https://guide.sites.vm0.io/map?day=2#coffee", "https://coastal-hotel-example.okou.app"
    ]
    let privateOrFile = [
      "https://pv-token.okou.app/page", "https://ps-token.sites.vm0.io/",
      "https://sh-token.okou.app/",
      "/artifacts/abcdefgh12.pdf", "https://cdn.okou.io/artifacts/user/id/index.html"
    ]
    for address in stable + privateOrFile {
      let artifact = try XCTUnwrap(
        ChatArtifactReference.parse(address, webURL: webURL, apiURL: api))
      XCTAssertEqual(
        artifact.source.websiteShareURL?.absoluteString, stable.contains(address) ? address : nil,
        address)
    }
  }

  func testAuthorizedDownloadRenewsRejectedSignatureAndNeverSendsAppCredentialsToStorage()
    async throws
  {
    let storageRequests = Mutex<[URLRequest]>([])
    let server = try ChatFileHTTPServer(paths: ["/content", "/expired", "/fresh"]) { request in
      storageRequests.withLock { $0.append(request) }
      return request.url?.path == "/expired"
        ? .init(status: 403)
        : .init(headers: ["Content-Type": "text/plain"], body: Data("Authorized result".utf8))
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let authorizations = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      XCTAssertEqual(
        request.url?.path, "/api/artifact-references/123456781234423482341234567890ab.txt")
      XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer scope-token")
      let attempt = authorizations.withLock {
        $0 += 1
        return $0
      }
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/content","downloadUrl":"\(origin)/\(attempt == 1 ? "expired" : "fresh")",        "expiresAt":"2026-10-21T00:00:00Z","filename":"../../notes.txt","contentType":"text/plain",        "target":{"kind":"file","id":"12345678-1234-4234-8234-1234567890ab"}}
          """)
    }
    let service = commands(fixture).artifacts
    let artifact = try XCTUnwrap(
      ChatArtifactReference.parse(
        "/artifacts/\(reference).txt", webURL: webURL, apiURL: fixture.baseURL))
    let (metadata, file) = try await service.download(artifact)
    XCTAssertEqual(metadata.filename, "../../notes.txt")
    XCTAssertEqual(file.url.lastPathComponent, "notes.txt")
    XCTAssertEqual(try Data(contentsOf: file.url), Data("Authorized result".utf8))
    XCTAssertEqual(authorizations.withLock { $0 }, 2)
    XCTAssertEqual(storageRequests.withLock { $0.map { $0.url?.path } }, ["/expired", "/fresh"])
    for request in storageRequests.withLock({ $0 }) {
      for field in [
        "Authorization", "Cookie", "X-Client-Type", "X-Client-Version", "X-Client-Session-Id",
        "X-Client-Distribution"
      ] {
        XCTAssertNil(request.value(forHTTPHeaderField: field), field)
      }
    }
  }

  func testDeletedAndDeniedResourcesNeverAcquireFileBytes() async throws {
    for status in [403, 404, 426] {
      let hits = Mutex(0)
      let fixture = ChatHTTPFixture { request in
        hits.withLock { $0 += 1 }
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer scope-token")
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/artifact-references/abcdefgh12.pdf")
        else { throw URLError(.unsupportedURL) }
        return try ChatHTTPResponse.accessFailure(status, message: "Unavailable")
      }
      let source = ChatArtifact(
        source: .reference("abcdefgh12.pdf", fragment: ""), filename: "Report.pdf")
      do {
        _ = try await commands(fixture).artifacts.download(source)
        XCTFail("Unavailable resources must not download")
      } catch let error as APIClientError { XCTAssertEqual(error.statusCode, status) }
      XCTAssertEqual(hits.withLock { $0 }, 1)
    }
  }

  func testGalleryThumbnailCannotReplaceAuthorizedOriginal() async throws {
    let paths = Mutex<[String]>([])
    let server = try ChatFileHTTPServer(paths: ["/expired", "/preview", "/original"]) { request in
      let path = request.url?.path ?? ""
      paths.withLock { $0.append(path) }
      if path == "/expired" { return .init(status: 403) }
      let bytes = path == "/preview" ? "cover" : "full resolution"
      return .init(headers: ["Content-Type": "image/png"], body: Data(bytes.utf8))
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let appLinkHost = UUID().uuidString.lowercased() + ".example.invalid"
    let fixture = ChatHTTPFixture.api { request in
      guard request.url?.path == "/api/artifact-references/abcdefgh12.png" else {
        throw URLError(.unsupportedURL)
      }
      let initial = paths.withLock { $0.isEmpty }
      let content = initial ? "expired" : "original"
      let preview =
        initial ? "https://\(appLinkHost)/artifacts/abcdefgh12.png" : "\(origin)/preview"
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/\(content)","downloadUrl":"\(origin)/original",
           "filename":"cover.png","contentType":"image/png","previewImageUrl":"\(preview)",
           "target":{"kind":"file","id":"12345678-1234-4234-8234-1234567890ab"}}
          """)
    }
    let service = fixture.commands.artifacts
    defer {
      service.closeFileCache()
      fixture.session.invalidateAndCancel()
    }
    let image = ChatArtifact(
      source: .reference("abcdefgh12.png", fragment: ""), filename: "cover.png")
    let resolution = try await service.resolve(image)
    let (_, small) = try await service.thumbnail(
      resolution, webURL: webURL, size: .galleryStrip, appLinkHost: appLinkHost)
    let cover = try XCTUnwrap(small)
    XCTAssertEqual(try Data(contentsOf: cover.url), Data("cover".utf8))
    let (_, original) = try await service.download(image)
    XCTAssertEqual(try Data(contentsOf: original.url), Data("full resolution".utf8))
    XCTAssertEqual(paths.withLock { $0 }, ["/expired", "/preview", "/original"])
  }

  private func commands(_ fixture: ChatHTTPFixture) -> ChatCommands {
    let client = APIClient(
      baseURL: fixture.baseURL, clientVersion: fixture.clientVersion, session: fixture.session
    ) { "scope-token" }
    return ChatCommands(client: client, sync: ChatSync(client: client))
  }
}
