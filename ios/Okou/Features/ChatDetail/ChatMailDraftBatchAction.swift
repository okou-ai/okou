import Foundation

/// The authenticated action supplies the batch identifier. The link always refers to the action.
struct ChatMailDraftBatchAction: Hashable, Sendable {
  let batchID: String
  let url: URL
}
