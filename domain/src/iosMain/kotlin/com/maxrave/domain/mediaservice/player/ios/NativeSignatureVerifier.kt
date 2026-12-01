package com.maxrave.domain.mediaservice.player.ios

/**
 * Ed25519 signature check done by the Swift app with CryptoKit (live content from GitHub is only
 * applied when its signature verifies). Implemented in iosApp/Sources/SimpMusic/CryptoVerifier.swift.
 */
interface NativeSignatureVerifier {
    /**
     * True when [signatureBase64] is a valid Ed25519 signature of the UTF-8 bytes of [message] by
     * the raw 32-byte public key [publicKeyBase64]. Any malformed input is simply false.
     */
    fun verifyEd25519(
        publicKeyBase64: String,
        message: String,
        signatureBase64: String,
    ): Boolean
}
