package com.vaultflow.shared.crypto

actual fun platformNoiseCrypto(): NoiseCrypto =
    throw UnsupportedOperationException("iOS NoiseCrypto pending macOS CryptoKit shell")
