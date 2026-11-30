import Darwin
import Foundation

public enum DesktopInstanceLock {
  /// The caller owns the returned descriptor and holds the lock until it closes it.
  public static func acquire(at url: URL) throws -> Int32 {
    let descriptor = open(url.path, O_CREAT | O_RDWR | O_CLOEXEC, 0o600)
    guard descriptor >= 0 else {
      throw failure(operation: "open", code: errno)
    }
    guard flock(descriptor, LOCK_EX | LOCK_NB) == 0 else {
      let code = errno
      close(descriptor)
      if code == EWOULDBLOCK {
        throw DesktopFailure(
          "already_running",
          "Okou's startup lock is in use. If Okou is running, choose Open Okou from the menu bar.")
      }
      throw failure(operation: "acquire", code: code)
    }
    return descriptor
  }

  private static func failure(operation: String, code: Int32) -> DesktopFailure {
    let reason = String(cString: strerror(code))
    return DesktopFailure(
      "startup_lock_failed", "Unable to \(operation) Okou's startup lock (\(reason), errno \(code)).")
  }
}
