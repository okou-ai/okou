import Darwin
import Foundation

/// The signed node owns QUIC. Keep the first stream open for the lifetime of the operation.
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
    network: (@MainActor @Sendable (ComputerNetwork) -> Void)? = nil,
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
      + (network == nil ? [] : ["--watch-network"])
      + target.relayUrls.flatMap { ["--relay", $0] }
      + target.directAddrs.flatMap { ["--direct-addr", $0] }
    var environment = ProcessInfo.processInfo.environment
    environment["OKOU_IROH_RELAY_TOKEN"] = target.relayToken
    process.environment = environment
    process.standardInput = input
    process.standardOutput = output
    process.standardError = FileHandle.nullDevice
    try Task.checkCancellation()
    let (messages, writer) = AsyncStream<Data>.makeStream(bufferingPolicy: .bufferingOldest(4))
    let lines = LineBuffer { writer.yield($0) }
    let handle = output.fileHandleForReading
    handle.readabilityHandler = { handle in
      let chunk = handle.availableData
      if chunk.isEmpty {
        writer.finish()
        handle.readabilityHandler = nil
      } else {
        lines.append(chunk)
      }
    }
    defer {
      handle.readabilityHandler = nil
      writer.finish()
    }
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
        for await line in messages {
          guard line.count <= 65_536 else { throw ComputerFailure.unsupported }
          return try JSONDecoder().decode(Ready.self, from: line)
        }
        throw ComputerFailure.disconnected
      }
      guard ready.type == "ready", ready.streamProtocol == 4,
        ready.remoteEndpointId == target.endpointId
      else { throw ComputerFailure.denied }
      try Task.checkCancellation()
      guard let network else { return try await view(ready.path, stop) }
      try await withThrowingTaskGroup(of: Void.self) { tasks in
        tasks.addTask { try await view(ready.path, stop) }
        tasks.addTask {
          for await line in messages {
            try Task.checkCancellation()
            let sample = try JSONDecoder().decode(ComputerNetwork.self, from: line)
            await network(sample.localized(regions: target.relayRegions))
          }
          throw ComputerFailure.disconnected
        }
        defer { tasks.cancelAll() }
        try await tasks.next()
      }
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
        guard payload.count <= 65_536 else { throw ComputerFailure.unsupported }
        let header = withUnsafeBytes(of: UInt32(payload.count).bigEndian) { Data($0) }
        try await blockingIO(handle) { try handle.write(contentsOf: header + payload) }
      },
      readChunk: { try await reader.chunk() })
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

  func chunk(upTo limit: Int = 65_536) async throws -> Data {
    if available == 0 {
      available = try await integer()
      guard (1...65_536).contains(available) else { throw ComputerFailure.disconnected }
    }
    let size = min(available, limit)
    available -= size
    return try await exact(size)
  }

  func read(_ count: Int) async throws -> Data {
    var result = Data()
    while result.count < count {
      result.append(try await chunk(upTo: count - result.count))
    }
    return result
  }
}
