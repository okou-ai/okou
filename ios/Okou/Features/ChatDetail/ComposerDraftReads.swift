import ChatData
import ChatDomain
import Foundation

/// Scoped to one active composer. A restored merge base is not a confirmed server version.
struct ComposerDraftReads {
  private enum Pending: Equatable {
    case notification(DraftVersion)
    case required
  }

  private var confirmed: DraftVersion?
  private var pending: Pending?
  var requiresRead: Bool { pending != nil }

  /// Keep at most one candidate while a write is in flight. An ambiguous batch needs a read.
  mutating func invalidate(_ version: DraftVersion? = nil) {
    guard let version else {
      pending = .required
      return
    }
    if covers(version) { return }
    let change = Pending.notification(version)
    pending = pending == nil || pending == change ? change : .required
  }

  mutating func confirm(_ snapshot: DraftSnapshot) {
    confirmed = DraftVersion(
      epoch: snapshot.epoch, revision: snapshot.revision, signature: snapshot.signature)
    if case .notification(let version) = pending, covers(version) { pending = nil }
  }

  /// A live edit can merge only against the document the editor actually saw.
  /// A new epoch retires the old draft. With no live base, protect an unseen remote edit.
  static func needsChoice(
    base: ComposerDraft?, remote: ComposerDraft, local: ComposerDraft
  ) -> Bool {
    if let previous = base?.sync { return previous.epoch != remote.sync?.epoch }
    var content = remote
    content.sync = nil
    return content != ComposerDraft() && content != base && content != local
  }

  mutating func forgetConfirmation() {
    confirmed = nil
  }

  func canReuse(_ base: DraftSnapshot?) -> Bool {
    guard let base, let confirmed, !requiresRead else { return false }
    return confirmed.epoch == base.epoch && confirmed.revision == base.revision
      && confirmed.signature == base.signature
  }

  /// Preserves mounted native editors when supportability and quote boundaries stay the same.
  static func preservesEditors(
    from current: ChatDraftDocument, to next: ChatDraftDocument
  ) -> Bool {
    current.isSupported == next.isSupported
      && feedbackHeaders(in: current) == feedbackHeaders(in: next)
  }

  private static func feedbackHeaders(in document: ChatDraftDocument) -> [MessageJSON] {
    document.parts.compactMap { part in
      guard part["type"]?.string == "feedback", case .object(var header) = part else { return nil }
      header.removeValue(forKey: "note")
      return .object(header)
    }
  }

  private func covers(_ version: DraftVersion) -> Bool {
    guard let confirmed, confirmed.epoch == version.epoch else { return false }
    return confirmed.revision > version.revision || confirmed == version
  }
}
