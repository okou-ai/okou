import Foundation
import Network

public enum ScreenSharing {
  /// Check the same loopback endpoint as okou-node without sending credentials or starting a session.
  public static func isAvailable() async -> Bool {
    await isAvailable(port: 5900)
  }

  static func isAvailable(port: NWEndpoint.Port) async -> Bool {
    let connection = NWConnection(host: "127.0.0.1", port: port, using: .tcp)
    defer { connection.cancel() }

    let (results, continuation) = AsyncStream<Bool>.makeStream()
    connection.stateUpdateHandler = { state in
      switch state {
      case .failed, .waiting, .cancelled: continuation.finish()
      default: break
      }
    }
    let queue = DispatchQueue.global(qos: .utility)
    connection.start(queue: queue)
    // A listening socket alone does not establish that this is a Screen Sharing server.
    connection.receive(minimumIncompleteLength: 12, maximumLength: 12) { data, _, _, _ in
      if let data, String(decoding: data, as: UTF8.self).wholeMatch(of: /RFB [0-9]{3}\.[0-9]{3}\n/) != nil {
        continuation.yield(true)
      }
      continuation.finish()
    }
    queue.asyncAfter(deadline: .now() + 2) { continuation.finish() }
    var iterator = results.makeAsyncIterator()
    return await iterator.next() == true
  }
}
