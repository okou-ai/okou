#if STAGING
  import Darwin
  import SwiftUI
  import UIKit

  /// QA-only. No files, telemetry, networking or user data. Read via local accessibility.
  @MainActor
  final class AcceptanceProbe: NSObject {
    static let shared = AcceptanceProbe()
    static let enabled = ProcessInfo.processInfo.environment["OKOU_QA_METRICS"] == "1"
    private let start = CACurrentMediaTime()
    private var workspaceMillis = -1
    private weak var surface: UIView?
    private var timer: CADisplayLink?
    private var previous: CFTimeInterval?
    private var updated: CFTimeInterval = 0
    private var frames = 0
    private var slow = 0
    private var long = 0
    private var maximum = 0
    private var peak: UInt64 = 0

    func startMeasuring() {
      guard Self.enabled, timer == nil else { return }
      let link = CADisplayLink(target: self, selector: #selector(frame(_:)))
      timer = link
      link.add(to: .main, forMode: .common)
    }

    func attach(_ view: UIView) {
      surface = view
      view.isAccessibilityElement = true
      view.accessibilityIdentifier = "qa-performance"
      view.accessibilityLabel = "QA performance"
      view.backgroundColor = .systemTeal
      publish()
    }

    func workspaceAppeared() {
      guard Self.enabled, workspaceMillis < 0 else { return }
      workspaceMillis = Int((CACurrentMediaTime() - start) * 1000)
    }

    @objc private func frame(_ link: CADisplayLink) {
      guard UIApplication.shared.applicationState == .active else {
        previous = nil
        return
      }
      let now = link.timestamp
      if let previous {
        let ms = Int(((now - previous) * 1000).rounded())
        maximum = max(ms, maximum)
        if ms >= 50 { slow += 1 }
        if ms >= 100 { long += 1 }
      }
      frames += 1
      previous = now
      if now - updated >= 0.25 {
        updated = now
        publish()
      }
    }

    private func publish() {
      var info = task_vm_info_data_t()
      let capacity = MemoryLayout<task_vm_info_data_t>.stride / MemoryLayout<integer_t>.stride
      var count = mach_msg_type_number_t(capacity)
      let code = withUnsafeMutablePointer(to: &info) { pointer in
        pointer.withMemoryRebound(to: integer_t.self, capacity: capacity) {
          task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
        }
      }
      let memory = code == KERN_SUCCESS ? info.phys_footprint / 1024 : 0
      peak = max(peak, memory)
      let clock = Int((CACurrentMediaTime() - start) * 1000)
      let cpu = clock_gettime_nsec_np(CLOCK_PROCESS_CPUTIME_ID) / 1_000_000
      surface?.accessibilityValue =
        "qa \(clock) \(cpu) \(memory) \(peak) \(frames) \(slow) \(long) \(maximum) \(workspaceMillis)"
    }
  }

  struct ProbeReadout: UIViewRepresentable {
    func makeUIView(context: Context) -> UIView {
      let view = UIView()
      AcceptanceProbe.shared.attach(view)
      return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {}
  }
#endif
