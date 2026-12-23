package ai.okou.android.api

fun httpError(
    status: Int,
    code: String? = null,
    message: String? = null,
    retryAfter: Long? = null,
) = ApiFailure.Http(status, code, message, retryAfter)

inline fun <reified T : Throwable> expectFailure(message: String? = null, block: () -> Any?): T {
    try {
        val _ = block()
    } catch (error: Throwable) {
        if (error is T) return error else throw error
    }
    throw AssertionError(message ?: "Expected ${T::class.simpleName}")
}
