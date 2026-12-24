import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@testable import Okou

@MainActor
final class CacheTestDirectory {
  let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
  private var caches: [ChatCache] = []

  init(owner: XCTestCase) {
    owner.addTeardownBlock { @MainActor [self] in
      // XCTest may retain completed task handles through all teardown blocks.
      // Close the actual resource; retired actors reject any later writer.
      for cache in caches { await cache.close() }
      caches = []
      if FileManager.default.fileExists(atPath: url.path) {
        try FileManager.default.removeItem(at: url)
      }
    }
  }

  func cache(scope: ChatCacheScope) -> ChatCache {
    let cache = ChatCache(scope: scope, directory: url)
    caches.append(cache)
    return cache
  }

  func drafts(for fixture: ChatHTTPFixture) -> ChatDraftStorage {
    ChatDraftStorage(scope: fixture.memberScope, directory: url)
  }

  func file(_ name: String, contents: Data) throws -> URL {
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    let source = url.appending(path: name)
    try contents.write(to: source)
    return source
  }
}
