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
    let relative = try XCTUnwrap(ChatArtifactReference.parse(path, webURL: webURL, apiURL: apiURL))
    XCTAssertEqual(relative.source, .reference(reference + ".html", fragment: "slide-2"))
    XCTAssertEqual(
      ChatArtifactReference.parse("https://app.okou.ai" + path, webURL: webURL, apiURL: apiURL),
      relative)
    for value in [
      "https://evil.invalid" + path, "https://app.okou.ai:8443" + path,
      "https://user@app.okou.ai" + path, "/artifacts/\(reference).html?token=secret#slide-2",
      "//app.okou.ai" + path,
      "/artifacts/invalid.png", "/artifacts/\(reference).HTML", "/artifacts/\(reference).html?x=1",
      "javascript:alert(1)", "https://example.com/report.pdf",
      "https://static.okou.ai/unlisted.html", "https://demo.sites.vm7.io/",
      "https://not-okou.app/page", "https://files.sites.vm7.io/ordinary.html"
    ] { XCTAssertNil(ChatArtifactReference.parse(value, webURL: webURL, apiURL: apiURL), value) }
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
    ] { XCTAssertNotNil(ChatArtifactReference.parse(value, webURL: webURL, apiURL: apiURL), value) }
  }

  func testFileLinksKeepTheirIdentityWithOrWithoutAnAppOrAPIHost() {
    let apiURL = URL(string: "https://api.okou.ai")!
    let path = "/api/web/file-url?file_id=file-blueprint&filename=Plan.png"
    for origin in ["", webURL.absoluteString, apiURL.absoluteString] {
      let artifact = ChatArtifactReference.parse(origin + path, webURL: webURL, apiURL: apiURL)
      XCTAssertEqual(artifact?.source, .file("file-blueprint"))
      XCTAssertEqual(artifact?.filename, "Plan.png")
    }
    XCTAssertNil(
      ChatArtifactReference.parse("https://other.invalid" + path, webURL: webURL, apiURL: apiURL))
  }

  func testHostedSiteRecognitionUsesTheConfiguredEnvironment() throws {
    let preview = URL(string: "https://app.vm7.ai")!
    let api = URL(string: "https://api.vm7.ai")!
    XCTAssertNotNil(
      ChatArtifactReference.parse("https://demo.sites.vm7.io/", webURL: preview, apiURL: api))
    XCTAssertNil(
      ChatArtifactReference.parse("https://demo.okou.app/", webURL: preview, apiURL: api))
    XCTAssertNil(
      ChatArtifactReference.parse("https://demo.sites.vm0.io/", webURL: preview, apiURL: api))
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
    XCTAssertEqual(
      resolved.contentURL.absoluteString,
      "https://site-preview.example.invalid/lessons/serve%20practice.html?view=week%2F2#drill%203")
    XCTAssertEqual(resolved.previewImageURL, coverURL)
    XCTAssertNotNil(resolved.expiresAt)
  }

  func testPublicHostedSitePreviewKeepsItsOriginalAddress() async throws {
    let sourceURL = URL(string: "https://court.sites.vm7.io/schedule?day=2#evening")!
    let fixture = ChatHTTPFixture { request in
      guard request.url?.path == "/api/host/sites/court/preview" else {
        throw URLError(.unsupportedURL)
      }
      return ChatHTTPResponse(body: "{\"url\":\"https://court.sites.vm7.io/\",\"expiresAt\":null}")
    }
    let artifact = try XCTUnwrap(
      ChatArtifactReference.parse(
        sourceURL.absoluteString, webURL: URL(string: "https://app.vm7.ai")!,
        apiURL: fixture.baseURL))
    let resolved = try await commands(fixture).artifacts.resolve(artifact)
    XCTAssertEqual(resolved.contentURL, sourceURL)
    XCTAssertNil(resolved.expiresAt)
    XCTAssertEqual(artifact.source.websiteShareURL, sourceURL)
  }

  func testOnlyStableWebsiteAddressesCanBeSharedAsLinks() throws {
    let api = URL(string: "https://api.okou.ai")!
    for address in [
      "https://guide.sites.vm0.io/map?day=2#coffee", "https://coastal-hotel-example.okou.app"
    ] {
      let site = try XCTUnwrap(ChatArtifactReference.parse(address, webURL: webURL, apiURL: api))
      XCTAssertEqual(site.source.websiteShareURL?.absoluteString, address)
    }
    for address in [
      "https://pv-token.okou.app/page", "https://ps-token.sites.vm0.io/",
      "https://sh-token.okou.app/", "/artifacts/abcdefgh12.pdf",
      "https://cdn.okou.io/artifacts/user/id/index.html"
    ] {
      let artifact = try XCTUnwrap(
        ChatArtifactReference.parse(address, webURL: webURL, apiURL: api))
      XCTAssertNil(artifact.source.websiteShareURL, address)
    }
  }

  func testPublishedCapabilitiesAndLegacyResourcesResolveTheirContentAddresses() async throws {
    let fixture = ChatHTTPFixture { _ in throw URLError(.unsupportedURL) }
    for address in [
      "https://pv-token.okou.app/slide.html#next",
      "https://ps-token.okou.app/index.html", "https://sh-token.okou.app/",
      "https://legacy.sites.vm0.io/"
    ] {
      let url = URL(string: address)!
      let artifact = try XCTUnwrap(
        ChatArtifactReference.parse(address, webURL: webURL, apiURL: fixture.baseURL))
      let resolved = try await commands(fixture).artifacts.resolve(artifact)
      XCTAssertEqual(resolved.contentURL, url)
    }
    let legacy = try XCTUnwrap(
      ChatArtifactReference.parse(
        "https://cdn.okou.io/artifacts/user/id/report.pdf", webURL: webURL,
        apiURL: fixture.baseURL))
    let resolved = try await commands(fixture).artifacts.resolve(legacy)
    XCTAssertEqual(
      resolved.contentURL, URL(string: "https://cdn.vm0.io/artifacts/user/id/report.pdf"))
  }

  func testDeniedHostedSitePreviewSurfacesTheAuthorityResponse() async throws {
    for status in [401, 403, 404] {
      let fixture = ChatHTTPFixture { request in
        guard request.url?.path == "/api/host/sites/court/preview" else {
          throw URLError(.unsupportedURL)
        }
        return ChatHTTPResponse(
          status: status, body: "{\"error\":{\"message\":\"Website preview is unavailable\"}}")
      }
      let artifact = try XCTUnwrap(
        ChatArtifactReference.parse(
          "https://court.okou.app/", webURL: webURL, apiURL: fixture.baseURL))
      do {
        _ = try await commands(fixture).artifacts.resolve(artifact)
        XCTFail("Unavailable sites must not resolve a preview")
      } catch { XCTAssertEqual((error as? APIClientError)?.statusCode, status) }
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
    var file: ChatAttachmentFile?
    let result = try await service.download(artifact)
    file = result.1
    XCTAssertEqual(result.0.filename, "../../notes.txt")
    XCTAssertEqual(file?.url.lastPathComponent, "notes.txt")
    XCTAssertEqual(try Data(contentsOf: result.1.url), Data("Authorized result".utf8))
    XCTAssertEqual(authorizations.withLock { $0 }, 2)
    XCTAssertEqual(storageRequests.withLock { $0.map { $0.url?.path } }, ["/expired", "/fresh"])
    for request in storageRequests.withLock({ $0 }) {
      XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
      XCTAssertNil(request.value(forHTTPHeaderField: "Cookie"))
      XCTAssertNil(request.value(forHTTPHeaderField: "X-Client-Type"))
      XCTAssertNil(request.value(forHTTPHeaderField: "X-Client-Version"))
    }
    file = nil
  }

  func testDetailsPreserveHTMLPresentationsAndKeepPPTXAsAFile() async throws {
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      if request.url?.path == "/api/artifacts/by-url" {
        let link = request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }?
          .queryItems?.first(where: { $0.name == "url" })?.value
        if link == "/artifacts/abcdefgh12.html" {
          return ChatHTTPResponse(
            body: """
              {"filename":"Quarterly review.html","contentType":"text/html","size":1200,"preview":{"kind":"presentation-html","pageUrl":"/artifacts/abcdefgh12.html","coverUrl":"/artifacts/cover00001.png"}}
              """)
        }
        guard link == "/artifacts/abcdefgh13.pptx" else { throw URLError(.unsupportedURL) }
        return ChatHTTPResponse(
          body: """
            {"filename":"Quarterly review.pptx","contentType":"application/vnd.openxmlformats-officedocument.presentationml.presentation","size":3200,"preview":{"kind":"file","fileUrl":"/artifacts/abcdefgh13.pptx"}}
            """)
      }
      guard request.url?.path == "/api/artifact-references/abcdefgh12.html" else {
        throw URLError(.unsupportedURL)
      }
      return ChatHTTPResponse(
        body: """
          {"url":"https://content.example.invalid/deck/index.html?signature=temporary","downloadUrl":"https://content.example.invalid/deck.zip?signature=temporary","filename":"Quarterly review.html","contentType":"text/html"}
          """)
    }
    let service = commands(fixture).artifacts
    let html = try await service.detail(
      ChatArtifact(source: .reference("abcdefgh12.html", fragment: ""), filename: "slides"))
    let pptx = try await service.detail(
      ChatArtifact(source: .reference("abcdefgh13.pptx", fragment: ""), filename: "slides"))
    XCTAssertTrue(html.isHTMLPresentation)
    XCTAssertEqual(html.previewImageURL?.relativeString, "/artifacts/cover00001.png")
    XCTAssertEqual(pptx.kind, .file)
    XCTAssertEqual(pptx.size, 3200)
    let resolved = try await service.resolve(html)
    XCTAssertTrue(resolved.artifact.isHTMLPresentation)
    XCTAssertEqual(resolved.contentURL.path, "/deck/index.html")
    XCTAssertEqual(resolved.downloadURL.path, "/deck.zip")
    XCTAssertEqual(resolved.artifact.source, html.source)
  }

  func testDeletedAndDeniedResourcesNeverAcquireFileBytes() async throws {
    for status in [403, 404, 410] {
      let fixture = ChatHTTPFixture { request in
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/artifact-references/abcdefgh12.pdf")
        else { throw URLError(.unsupportedURL) }
        return ChatHTTPResponse(status: status, body: "{\"error\":{\"message\":\"Unavailable\"}}")
      }
      let source = ChatArtifact(
        source: .reference("abcdefgh12.pdf", fragment: ""), filename: "Report.pdf")
      do {
        _ = try await commands(fixture).artifacts.download(source)
        XCTFail("Unavailable resources must not download")
      } catch { XCTAssertEqual((error as? APIClientError)?.statusCode, status) }
    }
  }

  func testImageCardAndBothPreviewPathsShareOriginalBytesAfterAuthorization() async throws {
    let bytes = Data("complete-image-bytes".utf8)
    let transfers = Mutex(0)
    let server = try ChatFileHTTPServer(paths: ["/image", "/download"]) { _ in
      transfers.withLock { $0 += 1 }
      return .init(body: bytes)
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let denied = Mutex(false)
    let fileID = "52000000-0000-4000-8000-000000000001"
    let fixture = ChatHTTPFixture { request in
      guard
        matchesChatRequest(request, method: "GET", path: "/api/artifact-references/image00001.png")
          || matchesChatRequest(
            request, method: "GET", path: "/api/web/file-url", query: ["file_id": fileID])
      else { throw URLError(.unsupportedURL) }
      if denied.withLock({ $0 }) {
        return ChatHTTPResponse(status: 403, body: #"{"error":{"message":"Forbidden"}}"#)
      }
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/image","downloadUrl":"\(origin)/download",\
          "filename":"Image.png","contentType":"image/png",\
          "target":{"kind":"file","id":"\(fileID)"}}
          """)
    }
    let commands = commands(fixture)
    defer { commands.closeFileCache() }
    let artifact = ChatArtifact(
      source: .reference("image00001.png", fragment: ""), filename: "Image.png",
      contentType: "image/png")
    let (_, thumbnail) = try await commands.artifacts.thumbnail(artifact, webURL: webURL)
    let (_, original) = try await commands.artifacts.download(artifact)
    let attachment = try await commands.downloadAttachment(
      ChatMessageAttachment(id: fileID, filename: "Image.png", contentType: "image/png"))
    XCTAssertEqual(try Data(contentsOf: original.url), bytes)
    XCTAssertEqual(original.url, thumbnail?.url)
    XCTAssertEqual(original.url, attachment?.url)
    XCTAssertEqual(original.url.lastPathComponent, "Image.png")
    XCTAssertEqual(transfers.withLock { $0 }, 1)
    denied.withLock { $0 = true }
    do {
      _ = try await commands.artifacts.download(artifact)
      XCTFail("Cached remote bytes must not grant access after authorization is revoked")
    } catch { XCTAssertEqual((error as? APIClientError)?.statusCode, 403) }
  }

  func testHostedSiteDownloadsUseTheCurrentPublishedContent() async throws {
    let content = Mutex("Version one")
    let server = try ChatFileHTTPServer(paths: ["/"]) { _ in
      .init(body: Data(content.withLock { $0 }.utf8))
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let fixture = ChatHTTPFixture { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/host/sites/demo/preview",
          query: ["hostname": "demo.okou.app"])
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/","expiresAt":"2099-01-01T00:00:00Z"}
          """)
    }
    let service = commands(fixture).artifacts
    let site = ChatArtifact(
      source: .hostedSite(URL(string: "https://demo.okou.app/")!), filename: "Page.html",
      contentType: "text/html")
    let (_, first) = try await service.download(site)
    XCTAssertEqual(try String(contentsOf: first.url, encoding: .utf8), "Version one")
    content.withLock { $0 = "Version two" }
    let (_, updated) = try await service.download(site)
    XCTAssertEqual(try String(contentsOf: updated.url, encoding: .utf8), "Version two")
  }

  private func commands(_ fixture: ChatHTTPFixture) -> ChatCommands {
    let client = APIClient(
      baseURL: fixture.baseURL, clientVersion: fixture.clientVersion, session: fixture.session
    ) { "scope-token" }
    return ChatCommands(client: client, sync: ChatSync(client: client))
  }
}
