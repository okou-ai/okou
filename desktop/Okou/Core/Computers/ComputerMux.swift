import Darwin
import Foundation

/// Reuse the signed node's native QUIC implementation. One mux per viewer, with
/// two private streams: the handshake stays open for the lifetime of the screen.
struct ComputerMux: Sendable {
  struct Ready: Decodable, Sendable {
    let type: String
    let path: String
    let streamProtocol: Int
    let remoteEndpointId: String
  }

  let helper: URL
  let target: ComputerOffer.Target

  func run(
    _ view: @escaping @Sendable (String, @escaping @Sendable () -> Void) async throws -> Void
  )
    async throws
  {
    let process = Process()
    let input = Pipe()
    let output = Pipe()
    process.executableURL = helper
    process.arguments =
      ["iroh", "mux", "--endpoint-id", target.endpointId]
      + target.relayUrls.flatMap { ["--relay", $0] }
      + target.directAddrs.flatMap { ["--direct-addr", $0] }
    var environment = ProcessInfo.processInfo.environment
    environment["OKOU_IROH_RELAY_TOKEN"] = target.relayToken
    process.environment = environment
    process.standardInput = input
    process.standardOutput = output
    process.standardError = FileHandle.nullDevice
    try Task.checkCancellation()
    try process.run()
    // The mux watches stdin for EOF. Termination is also needed during dialing,
    // before it starts watching the lifetime pipe.
    let lifetime = input.fileHandleForWriting
    let stopLock = NSLock()
    let stop: @Sendable () -> Void = {
      stopLock.withLock {
        try? lifetime.close()
        if process.isRunning { process.terminate() }
      }
    }
    defer { stopLock.withLock { try? lifetime.close() } }
    try await withTaskCancellationHandler {
      let ready = try await Self.setup(abort: stop) {
        let handle = output.fileHandleForReading
        var data = Data()
        for try await byte in handle.bytes {
          guard data.count < 65_536 else { throw ComputerFailure.unsupported }
          if byte == 10 { return try JSONDecoder().decode(Ready.self, from: data) }
          data.append(byte)
        }
        throw ComputerFailure.disconnected
      }
      guard ready.type == "ready", ready.streamProtocol == 4,
        ready.remoteEndpointId == target.endpointId
      else { throw ComputerFailure.denied }
      try Task.checkCancellation()
      try await view(ready.path, stop)
    } onCancel: {
      stop()
    }
  }

  /// Stop the child before joining a blocked I/O task on timeout.
  static func setup<T: Sendable>(
    seconds: Int = 20, abort: @escaping @Sendable () -> Void,
    _ operation: @escaping @Sendable () async throws -> T
  ) async throws -> T {
    try Task.checkCancellation()
    return try await withThrowingTaskGroup(of: T.self) { group in
      group.addTask(operation: operation)
      group.addTask {
        try await Task.sleep(for: .seconds(seconds))
        throw ComputerFailure.disconnected
      }
      defer { group.cancelAll() }
      do {
        guard let result = try await group.next() else { throw CancellationError() }
        return result
      } catch {
        abort()
        throw error
      }
    }
  }
}

extension ComputerChannel {
  /// Local protocol 4 prepends a stream id, then frames each direction in
  /// records of at most 64 KiB. These boundaries are independent of OKS2.
  static func connect(path: String) async throws -> Self {
    var address = sockaddr_un()
    address.sun_family = sa_family_t(AF_UNIX)
    let bytes = path.utf8CString
    guard bytes.count <= MemoryLayout.size(ofValue: address.sun_path) else {
      throw ComputerFailure.disconnected
    }
    withUnsafeMutableBytes(of: &address.sun_path) {
      $0.copyBytes(from: bytes.map(UInt8.init(bitPattern:)))
    }
    let fd = socket(AF_UNIX, SOCK_STREAM, 0)
    guard fd >= 0 else { throw ComputerFailure.disconnected }
    let handle = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
    let size = socklen_t(MemoryLayout<sockaddr_un>.size)
    address.sun_len = UInt8(size)
    var flag: Int32 = 1
    guard
      setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &flag, socklen_t(MemoryLayout.size(ofValue: flag)))
        == 0,
      withUnsafePointer(
        to: &address,
        { pointer in
          pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.connect(fd, $0, size) }
        }) == 0
    else { throw ComputerFailure.disconnected }
    return try await muxStream(handle)
  }

  static func muxStream(_ handle: FileHandle) async throws -> Self {
    let reader = MuxReader(handle: handle)
    guard try await reader.integer() > 0 else { throw ComputerFailure.disconnected }
    return Self(
      read: { try await reader.read($0) },
      write: { payload in
        try Task.checkCancellation()
        guard (1...65_536).contains(payload.count) else { throw ComputerFailure.unsupported }
        let header = withUnsafeBytes(of: UInt32(payload.count).bigEndian) { Data($0) }
        try await blockingIO(handle) { try handle.write(contentsOf: header + payload) }
      })
  }
}

private func blockingIO<T: Sendable>(
  _ socket: FileHandle, _ work: @escaping @Sendable () throws -> T
) async throws -> T {
  try await withTaskCancellationHandler {
    try Task.checkCancellation()
    return try await withCheckedThrowingContinuation { continuation in
      DispatchQueue.global(qos: .userInitiated).async {
        continuation.resume(with: Result { try work() })
      }
    }
  } onCancel: {
    // Wake a blocked read or write without waiting for the child to exit.
    // FileHandle keeps the descriptor alive until the I/O finishes.
    _ = shutdown(socket.fileDescriptor, Int32(SHUT_RDWR))
  }
}

private actor MuxReader {
  let handle: FileHandle
  private var available = 0

  init(handle: FileHandle) { self.handle = handle }

  private func exact(_ count: Int) async throws -> Data {
    let file = handle
    return try await blockingIO(file) {
      var result = Data()
      while result.count < count {
        guard let part = try file.read(upToCount: count - result.count), !part.isEmpty else {
          throw ComputerFailure.disconnected
        }
        result.append(part)
      }
      return result
    }
  }

  func integer() async throws -> Int {
    try await exact(4).reduce(0) { $0 << 8 | Int($1) }
  }

  func read(_ count: Int) async throws -> Data {
    var result = Data()
    while result.count < count {
      if available == 0 {
        available = try await integer()
        guard (1...65_536).contains(available) else { throw ComputerFailure.disconnected }
      }
      let size = min(available, count - result.count)
      result.append(try await exact(size))
      available -= size
    }
    return result
  }
}
