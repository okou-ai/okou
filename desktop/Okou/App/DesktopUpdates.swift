import AppKit
import OkouCore
import Sparkle

@MainActor
final class DesktopUpdates: NSObject, SPUUpdaterDelegate {
  private let model: DesktopModel
  private var updater: SPUUpdater?
  private var updateDriver: DesktopUpdateDriver?
  private var updateProbe = DesktopUpdateProbe()
  private var probeTimer: Task<Void, Never>?
  private var requiredCheckPending = false
  private var terminating = false

  init(model: DesktopModel) { self.model = model }

  var canCheckForUpdates: Bool {
    updateProbe.isProbing || updater?.canCheckForUpdates == true
  }

  func start() throws {
    // Unsigned CI artifacts exercise startup without attempting a
    // production update; distribution artifacts use Developer ID trust.
    guard Bundle.main.object(forInfoDictionaryKey: "OkouUpdatesEnabled") as? Bool == true
    else { return }
    let driver = DesktopUpdateDriver(model: model)
    updateDriver = driver
    let updater = SPUUpdater(
      hostBundle: .main, applicationBundle: .main,
      userDriver: driver, delegate: self)
    self.updater = updater
    // A saved Sparkle preference takes precedence over the bundle default.
    updater.automaticallyChecksForUpdates = false
    try updater.start()
    model.requestRemoteUpdate = { [weak self] in self?.checkRemoteUpdate() }
  }

  private func checkRemoteUpdate() {
    guard !terminating, !model.compatibility.required, let updater, let updateDriver else { return }
    if let owner = model.lastSessionIdentity, updateProbe.deferIfProbing(.remote(owner)) { return }
    guard updater.canCheckForUpdates else { return }
    updateDriver.beginRemoteUpdate()
    updater.checkForUpdates()
  }

  func stop() {
    terminating = true
    probeTimer?.cancel()
    probeTimer = nil
  }

  func scheduleUpdateProbe() {
    probeTimer?.cancel()
    probeTimer = nil
    // An active Sparkle session reschedules from its completion callback.
    guard !terminating, model.chatIdentity != nil, !model.compatibility.required,
      let updater, !updater.sessionInProgress
    else { return }
    if updateProbe.beginIfDue() {
      updater.checkForUpdateInformation()
    } else if let deadline = updateProbe.nextCheck {
      probeTimer = Task { [weak self] in
        do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
        self?.scheduleUpdateProbe()
      }
    }
  }

  func checkRequiredUpdate() {
    guard let updater else {
      model.upgradePhase = .failed(
        "Automatic updates are unavailable in this build. Download the latest Okou.")
      return
    }
    updateDriver?.requireUpgrade()
    if updater.canCheckForUpdates {
      requiredCheckPending = false
      updater.checkForUpdates()
    } else {
      // A local or remote check may already own Sparkle.
      requiredCheckPending = true
    }
  }

  func checkForUpdates() {
    guard !updateProbe.deferIfProbing(.local) else { return }
    updater?.checkForUpdates()
  }

  func updater(_ updater: SPUUpdater, didFindValidUpdate item: SUAppcastItem) {
    model.availableUpdateVersion =
      !item.isInformationOnlyUpdate && model.compatibility.permitsUpdate(item.versionString)
      ? item.versionString : nil
  }

  func updaterDidNotFindUpdate(_ updater: SPUUpdater) {
    model.availableUpdateVersion = nil
  }

  func updater(
    _ updater: SPUUpdater, shouldProceedWithUpdate item: SUAppcastItem,
    updateCheck: SPUUpdateCheck
  ) throws {
    if model.compatibility.required
      && (item.isInformationOnlyUpdate || !model.compatibility.permitsUpdate(item.versionString))
    {
      throw DesktopFailure(
        "unsupported_update", "No update meeting the minimum version is available")
    }
  }

  func updater(
    _ updater: SPUUpdater, didFinishUpdateCycleFor updateCheck: SPUUpdateCheck,
    error: Error?
  ) {
    if updateProbe.isProbing {
      let pending = updateProbe.finish(owner: model.lastSessionIdentity)
      if !terminating, !model.compatibility.required {
        switch pending {
        case .local: checkForUpdates()
        case .remote: model.requestRemoteUpdate?()
        case nil: break
        }
      }
    } else {
      updateDriver?.finishCycle(failed: error != nil)
      if let error, model.compatibility.required, !model.upgradePhase.failed {
        model.upgradePhase = .failed(DesktopUpdateDriver.failureMessage(error))
      }
    }
    if requiredCheckPending, model.compatibility.required {
      requiredCheckPending = false
      DispatchQueue.main.async { [weak self] in self?.checkRequiredUpdate() }
    }
    scheduleUpdateProbe()
    model.didChange?()
  }
}
