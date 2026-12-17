import Foundation

public enum DesktopRelaunch {
  /// Opens `bundle` once every process in `processes` has exited, so the new launch can take
  /// the startup lock those processes hold. The returned shell keeps waiting after this process
  /// quits, and exits with status 1 without opening anything once `timeout` elapses.
  @discardableResult
  public static func open(
    _ bundle: URL, afterExitOf processes: [Int32], timeout: Duration,
    opener: URL = URL(fileURLWithPath: "/usr/bin/open")
  ) throws -> Process {
    let process = Process()
    process.executableURL = URL(fileURLWithPath: "/bin/sh")
    process.arguments =
      [
        "-c", script, "okou-relaunch", String(Int(timeout.seconds.rounded(.up))), opener.path,
        bundle.path,
      ] + processes.map(String.init)
    process.standardInput = FileHandle.nullDevice
    process.standardOutput = FileHandle.nullDevice
    process.standardError = FileHandle.nullDevice
    try process.run()
    return process
  }

  private static let script = """
    deadline=$(( $(/bin/date +%s) + $1 )); opener=$2; bundle=$3; shift 3
    for pid in "$@"; do
      while /bin/kill -0 "$pid" 2>/dev/null; do
        [ "$(/bin/date +%s)" -lt "$deadline" ] || exit 1
        /bin/sleep 0.2
      done
    done
    exec "$opener" "$bundle"
    """
}
