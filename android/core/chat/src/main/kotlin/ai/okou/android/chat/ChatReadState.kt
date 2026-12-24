package ai.okou.android.chat

enum class ChatReadPhase {
    Idle,
    Loading,
    Ready,
    Failed,
}

enum class ChatListSource {
    Cache,
    Network,
}
