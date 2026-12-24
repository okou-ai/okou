import Ably
import Foundation
import OkouCore

/// Use the same workspace notifications as Web. Messages only invalidate the authenticated list.
@MainActor
final class ComputerUpdates {
  private var realtime: ARTRealtime?
  private var tokens: [UUID: Task<Void, Never>] = [:]
  private var refresh: Task<Void, Never>?
  private var recovery: Task<Void, Never>?
  private let inventory: ComputerInventory

  init(user: String, org: String, client: ComputerClient, inventory: ComputerInventory) {
    self.inventory = inventory
    let options = ARTClientOptions()
    options.autoConnect = false
    options.clientId = user
    options.useTokenAuth = true
    options.dispatchQueue = .main
    options.authCallback = { [weak self] _, completion in
      Task { @MainActor [weak self] in
        guard let self, realtime != nil else {
          completion(nil, CancellationError())
          return
        }
        let id = UUID()
        tokens[id] = Task { [weak self] in
          defer { self?.tokens[id] = nil }
          do {
            let token = try await client.directoryToken()
            try Task.checkCancellation()
            completion(token as NSString, nil)
          } catch {
            completion(nil, error)
          }
        }
      }
    }

    let connection = ARTRealtime(options: options)
    realtime = connection
    let workspace = "user-org:\(user):\(org)"
    let devices = connection.channels.get(workspace)
    let hosts = connection.channels.get(workspace + ":member")
    devices.subscribe("remoteDevicesChanged") { [weak self] _ in self?.invalidate() }
    hosts.subscribe("computerUseHostsChanged") { [weak self] _ in self?.invalidate() }
    for channel in [devices, hosts] {
      channel.on { [weak self] change in
        // Cover changes between the initial read and attach, or a non-resumed reconnect.
        if change.current == .attached && !change.resumed { self?.invalidate() }
      }
    }
    connection.connect()
    recovery = Task {
      while !Task.isCancelled {
        do { try await Task.sleep(for: .seconds(45)) } catch { return }
        if inventory.failed || connection.connection.state != .connected
          || devices.state != .attached || hosts.state != .attached
        {
          inventory.reload()
        }
      }
    }
  }

  private func invalidate() {
    guard realtime != nil, refresh == nil else { return }
    refresh = Task { [weak self] in
      do { try await Task.sleep(for: .milliseconds(250)) } catch { return }
      self?.refresh = nil
      self?.inventory.reload()
    }
  }

  func stop() {
    recovery?.cancel()
    refresh?.cancel()
    for task in tokens.values { task.cancel() }
    let connection = realtime
    realtime = nil
    connection?.close()
  }
}
