package ai.okou.android.api

import okhttp3.HttpUrl

fun HttpUrl.withoutImageSignature(): HttpUrl =
    if ("X-Amz-Signature" in queryParameterNames)
        newBuilder()
            .removeAllQueryParameters("X-Amz-Algorithm")
            .removeAllQueryParameters("X-Amz-Credential")
            .removeAllQueryParameters("X-Amz-Date")
            .removeAllQueryParameters("X-Amz-Expires")
            .removeAllQueryParameters("X-Amz-Security-Token")
            .removeAllQueryParameters("X-Amz-Signature")
            .removeAllQueryParameters("X-Amz-SignedHeaders")
            .build()
    else this

/** Immutable file/delivery identity, independent of a storage grant's signature. */
fun imageVersion(identity: String, url: HttpUrl): String =
    scopeHash(listOf(identity, url.withoutImageSignature().toString()))
