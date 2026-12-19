import Foundation
import Photos
import Synchronization
import UIKit
import UniformTypeIdentifiers
import XCTest

@testable import Okou

@MainActor
final class PhotoLibraryFileImportTests: XCTestCase {
  func testPhotoCancellationOwnsTheRequestEvenWhenItsIdentifierArrivesLate() async throws {
    enum Stop { case beforeRead, acquiringID, inFlight }
    for when in [Stop.beforeRead, .acquiringID, .inFlight] {
      let cancelled = Mutex<[PHImageRequestID]>([])
      let reply = Mutex<(@Sendable (Result<Data, Error>) -> Void)?>(nil)
      let read = Task.immediate {
        if when == .beforeRead { withUnsafeCurrentTask { $0?.cancel() } }
        return try await PhotoLibraryRequest<Data>.read(
          start: { complete in
            reply.withLock { $0 = complete }
            if when == .acquiringID { withUnsafeCurrentTask { $0?.cancel() } }
            return 73
          }, cancel: { id in cancelled.withLock { $0.append(id) } })
      }
      // Task.immediate has either registered the request or rejected it before admission.
      read.cancel()
      do {
        _ = try await read.value
        XCTFail("A cancelled selection cannot return photo data")
      } catch is CancellationError {}
      let completion = reply.withLock { $0 }
      if when == .beforeRead {
        XCTAssertNil(completion)
      } else {
        let finish = try XCTUnwrap(completion)
        finish(.success(Data("retired selection".utf8)))
        finish(.failure(CocoaError(.userCancelled)))
      }
      XCTAssertEqual(cancelled.withLock { $0 }, when == .beforeRead ? [] : [73])
    }

    let original = Data("new selection".utf8)
    let accepted = try await PhotoLibraryRequest<Data>.read(
      start: { finish in
        finish(.success(original))
        finish(.success(Data()))
        return 74
      }, cancel: { _ in XCTFail("The completed photo must not be cancelled") })
    XCTAssertEqual(accepted, original)
  }

  func testPhotoImportPreservesTheOriginalBytesAndCleansUpOnlyOwnedFiles() async throws {
    let root = try directory()
    let importer = AttachmentFileImporter(temporaryDirectory: root)
    let data = try imageData()
    let target = root.appending(path: "OkouAttachments")
    let previous = Data("existing file".utf8)
    try previous.write(to: target)
    do {
      _ = try await importer.photo(data, filename: "Photo.png")
      XCTFail("An occupied destination cannot retain a photo")
    } catch { XCTAssertFalse(error is CancellationError) }
    XCTAssertEqual(try contents(root), ["OkouAttachments"])
    XCTAssertEqual(try Data(contentsOf: target), previous)
    try FileManager.default.removeItem(at: target)

    let cancelled = Task {
      withUnsafeCurrentTask { $0?.cancel() }
      return try await importer.photo(data, filename: "Photo.png")
    }
    do {
      _ = try await cancelled.value
      XCTFail("Cancelled work must not retain a photo")
    } catch is CancellationError {}
    XCTAssertEqual(try contents(root), [])

    let photo = try await importer.photo(data, filename: "Edited Photo.png")
    defer { photo.remove() }
    XCTAssertEqual(try Data(contentsOf: photo.url), data)
    XCTAssertEqual(photo.filename, "Edited Photo.png")
    XCTAssertEqual(photo.contentType, "image/png")
    XCTAssertEqual(photo.size, data.count)
    XCTAssertEqual(try contents(root), ["OkouAttachments"])
    XCTAssertEqual(try contents(photo.url.deletingLastPathComponent()), [photo.filename])
    photo.remove()
    XCTAssertEqual(try contents(target), [])
  }

  func testVideoImportKeepsTheSelectedMovieAndDiscardsPartialFiles() async throws {
    let root = try directory()
    let importer = AttachmentFileImporter(temporaryDirectory: root)
    let movie = try await importer.video(
      filename: "Screen Recording.mp4", contentType: .mpeg4Movie,
      start: { @Sendable receive, finish in
        receive(Data([0, 0, 0, 16]))
        receive(Data("ftypisom".utf8))
        finish(nil)
        return 71
      }, cancel: { _ in XCTFail("A completed import should not be cancelled") })
    defer { movie.remove() }
    XCTAssertEqual(movie.filename, "Screen Recording.mp4")
    XCTAssertEqual(movie.contentType, "video/mp4")
    XCTAssertEqual(movie.size, 12)
    XCTAssertEqual(try Data(contentsOf: movie.url), Data([0, 0, 0, 16]) + Data("ftypisom".utf8))

    do {
      _ = try await importer.video(
        filename: "Interrupted.mov", contentType: .quickTimeMovie,
        start: { @Sendable receive, finish in
          receive(Data("incomplete".utf8))
          finish(CocoaError(.fileReadUnknown))
          return 72
        }, cancel: { _ in })
      XCTFail("A partial download must not be attached")
    } catch let error as CocoaError {
      XCTAssertEqual(error.code, .fileReadUnknown)
    }
    let target = root.appending(path: "OkouAttachments")
    XCTAssertEqual(try contents(target), [movie.url.deletingLastPathComponent().lastPathComponent])
    movie.remove()
    XCTAssertEqual(try contents(target), [])
  }

  func testCancelledVideoStopsPhotoKitAndDiscardsLateBytes() async throws {
    let root = try directory()
    let importer = AttachmentFileImporter(temporaryDirectory: root)
    let cancelled = Mutex<[PHAssetResourceDataRequestID]>([])
    let late = Mutex<(@Sendable () -> Void)?>(nil)
    let read = Task {
      try await importer.video(
        filename: "Recording.mov", contentType: .quickTimeMovie,
        start: { @Sendable receive, finish in
          receive(Data("partial".utf8))
          late.withLock { callback in
            callback = {
              receive(Data("late".utf8))
              finish(nil)
            }
          }
          withUnsafeCurrentTask { $0?.cancel() }
          return 73
        }, cancel: { id in cancelled.withLock { $0.append(id) } })
    }
    do {
      _ = try await read.value
      XCTFail("A cancelled import must not retain the video")
    } catch is CancellationError {}
    let reply = try XCTUnwrap(late.withLock { $0 })
    reply()
    XCTAssertEqual(cancelled.withLock { $0 }, [73])
    XCTAssertEqual(try contents(root.appending(path: "OkouAttachments")), [])
  }

  private func directory() throws -> URL {
    let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    addTeardownBlock { try FileManager.default.removeItem(at: root) }
    return root
  }

  private func imageData() throws -> Data {
    let image = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 6)).image { context in
      UIColor.blue.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 8, height: 6))
    }
    return try XCTUnwrap(image.pngData())
  }

  private func contents(_ directory: URL) throws -> [String] {
    try FileManager.default.contentsOfDirectory(atPath: directory.path).sorted()
  }
}
