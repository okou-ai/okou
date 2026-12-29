import AppKit
import OkouCore
import Sparkle

/// Local checks use Sparkle's standard interaction. Required and owner-confirmed
/// remote updates share its verified download and install path.
@MainActor
final class DesktopUpdateDriver: NSObject, SPUUserDriver {
  private let standard = SPUStandardUserDriver(hostBundle: .main, delegate: nil)
  private let model: DesktopModel
  private var expectedBytes: UInt64 = 0
  private var receivedBytes: UInt64 = 0
  private var offeredVersion: String?
  private var informationOnly = false
  private var pendingChoice: ((SPUUserUpdateChoice) -> Void)?
  private(set) var sessionInProgress = false
  private var remote = false
  private var stoppedForRemoteInstall = false
  private var unattended: Bool { remote || model.compatibility.required }

  func beginRemoteUpdate() { remote = true }

  // Remote consent applies to this Sparkle cycle only. Leave the required
  // version policy unchanged and let active sessions finish first.
  private func prepareInstallation() async -> SPUUserUpdateChoice {
    if model.compatibility.required {
      await model.drainForUpgrade()
    } else {
      guard await model.waitForUpdateWindow() else { return .dismiss }
      await model.stopForUpdate()
      stoppedForRemoteInstall = true
    }
    model.upgradePhase = .installing
    return .install
  }

  init(model: DesktopModel) { self.model = model }
  static func failureMessage(_ error: Error) -> String {
    let failure = error as NSError
    if failure.domain == SUSparkleErrorDomain && failure.code == Int(SUError.noUpdateError.rawValue)
    {
      return "No supported update is available. Retry or download the latest Okou."
    }
    return error.localizedDescription
  }
  func requireUpgrade() {
    guard let pendingChoice, let offeredVersion, !informationOnly,
      model.compatibility.permitsUpdate(offeredVersion)
    else { return }
    standard.dismissUpdateInstallation()
    self.pendingChoice = nil
    Task {
      await model.drainForUpgrade()
      pendingChoice(.install)
    }
  }
  func show(
    _ request: SPUUpdatePermissionRequest, reply: @escaping (SUUpdatePermissionResponse) -> Void
  ) {
    standard.show(request, reply: reply)
  }
  func showUserInitiatedUpdateCheck(cancellation: @escaping () -> Void) {
    DesktopTelemetry.hangs?.setUpdatePhase(.checking)
    sessionInProgress = true
    if unattended {
      model.upgradePhase = .checking
    } else {
      standard.showUserInitiatedUpdateCheck(cancellation: cancellation)
    }
  }
  func showUpdateFound(
    with appcastItem: SUAppcastItem, state: SPUUserUpdateState,
    reply: @escaping (SPUUserUpdateChoice) -> Void
  ) {
    DesktopTelemetry.hangs?.setUpdatePhase(.offered)
    sessionInProgress = true
    offeredVersion = appcastItem.versionString
    informationOnly = appcastItem.isInformationOnlyUpdate
    if unattended {
      guard !appcastItem.isInformationOnlyUpdate,
        model.compatibility.permitsUpdate(appcastItem.versionString)
      else {
        model.upgradePhase = .failed(
          "No supported update is available. Retry or download the latest Okou.")
        reply(.dismiss)
        return
      }
      if state.stage == .installing {
        Task {
          reply(await prepareInstallation())
        }
      } else {
        reply(.install)
      }
    } else {
      pendingChoice = reply
      standard.showUpdateFound(with: appcastItem, state: state) { [weak self] choice in
        guard let reply = self?.pendingChoice else { return }
        self?.pendingChoice = nil
        guard let self else {
          reply(.dismiss)
          return
        }
        if choice == .skip { self.model.availableUpdateVersion = nil }
        if self.model.compatibility.required && choice == .install {
          guard !self.informationOnly,
            self.model.compatibility.permitsUpdate(appcastItem.versionString)
          else {
            self.model.upgradePhase = .failed(
              "This update no longer meets the minimum version. Retry for a supported update.")
            reply(.skip)
            return
          }
          Task {
            await self.model.drainForUpgrade()
            reply(.install)
          }
        } else {
          reply(choice)
        }
      }
    }
  }
  func showUpdateReleaseNotes(with downloadData: SPUDownloadData) {
    if !unattended { standard.showUpdateReleaseNotes(with: downloadData) }
  }
  func showUpdateReleaseNotesFailedToDownloadWithError(_ error: Error) {
    if !unattended {
      standard.showUpdateReleaseNotesFailedToDownloadWithError(error)
    }
  }
  func showUpdateNotFoundWithError(_ error: Error) async {
    DesktopTelemetry.hangs?.setUpdatePhase(.finished)
    if unattended {
      model.upgradePhase = .failed(
        "No supported update is available. Retry or download the latest Okou.")
    } else {
      await withCheckedContinuation { continuation in
        // Sparkle enters runModal synchronously. Start it from the RunLoop so
        // its nested event loop can service the main queue while awaiting OK.
        RunLoop.main.perform { [standard] in
          MainActor.assumeIsolated {
            standard.showUpdateNotFoundWithError(error) {
              continuation.resume()
            }
          }
        }
      }
    }
  }
  func showUpdaterError(_ error: Error) async {
    DesktopTelemetry.hangs?.setUpdatePhase(.failed)
    if unattended {
      model.upgradePhase = .failed(Self.failureMessage(error))
    } else {
      await standard.showUpdaterError(error)
    }
  }
  func showDownloadInitiated(cancellation: @escaping () -> Void) {
    DesktopTelemetry.hangs?.setUpdatePhase(.downloading)
    expectedBytes = 0
    receivedBytes = 0
    if unattended {
      model.upgradePhase = .downloading(nil)
    } else {
      standard.showDownloadInitiated(cancellation: cancellation)
    }
  }
  func showDownloadDidReceiveExpectedContentLength(_ length: UInt64) {
    expectedBytes = length
    if unattended {
      publishDownload()
    } else {
      standard.showDownloadDidReceiveExpectedContentLength(length)
    }
  }
  func showDownloadDidReceiveData(ofLength length: UInt64) {
    receivedBytes += length
    if unattended {
      publishDownload()
    } else {
      standard.showDownloadDidReceiveData(ofLength: length)
    }
  }
  private func publishDownload() {
    model.upgradePhase = .downloading(
      expectedBytes > 0 ? min(1, Double(receivedBytes) / Double(expectedBytes)) : nil)
  }
  func showDownloadDidStartExtractingUpdate() {
    DesktopTelemetry.hangs?.setUpdatePhase(.extracting)
    if unattended {
      model.upgradePhase = .extracting(nil)
    } else {
      standard.showDownloadDidStartExtractingUpdate()
    }
  }
  func showExtractionReceivedProgress(_ progress: Double) {
    if unattended {
      model.upgradePhase = .extracting(progress)
    } else {
      standard.showExtractionReceivedProgress(progress)
    }
  }
  func showReadyToInstallAndRelaunch() async -> SPUUserUpdateChoice {
    DesktopTelemetry.hangs?.setUpdatePhase(.ready)
    if unattended {
      guard let offeredVersion, model.compatibility.permitsUpdate(offeredVersion) else {
        model.upgradePhase = .failed(
          "The downloaded update no longer meets the minimum version. Retry for a supported update."
        )
        return .skip
      }
      return await prepareInstallation()
    }
    return await standard.showReadyToInstallAndRelaunch()
  }
  func showInstallingUpdate(
    withApplicationTerminated terminated: Bool,
    retryTerminatingApplication: @escaping () -> Void
  ) {
    DesktopTelemetry.hangs?.setUpdatePhase(.installing)
    if unattended {
      model.upgradePhase = .installing
    } else {
      standard.showInstallingUpdate(
        withApplicationTerminated: terminated,
        retryTerminatingApplication: retryTerminatingApplication)
    }
  }
  func showUpdateInstalledAndRelaunched(_ relaunched: Bool) async {
    model.availableUpdateVersion = nil
    DesktopTelemetry.hangs?.setUpdatePhase(.finished)
    if !unattended { await standard.showUpdateInstalledAndRelaunched(relaunched) }
  }
  func finishCycle(failed: Bool) {
    DesktopTelemetry.hangs?.setUpdatePhase(.idle)
    if failed && stoppedForRemoteInstall {
      Task { await model.startHostIfSupported() }
    }
    stoppedForRemoteInstall = false
    remote = false
    sessionInProgress = false
  }
  func dismissUpdateInstallation() {
    sessionInProgress = false
    pendingChoice = nil
    offeredVersion = nil
    standard.dismissUpdateInstallation()
  }
}
