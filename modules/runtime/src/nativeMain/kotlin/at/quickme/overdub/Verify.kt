@file:OptIn(ExperimentalForeignApi::class)

package at.quickme.overdub

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreFoundation.CFDataAppendBytes
import platform.CoreFoundation.CFDataCreateMutable
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Security.SecKeyCreateWithData
import platform.Security.SecKeyVerifySignature
import platform.Security.kSecAttrKeyClass
import platform.Security.kSecAttrKeyClassPublic
import platform.Security.kSecAttrKeyType
import platform.Security.kSecAttrKeyTypeECSECPrimeRandom
import platform.Security.kSecKeyAlgorithmECDSASignatureMessageX962SHA256

internal actual fun verify(
    parts: List<ByteArray>,
    signature: ByteArray,
    publicKey: ByteArray,
): Boolean {
    if (signature.isEmpty()) return false
    val attributes =
        CFDictionaryCreateMutable(
            null,
            2,
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        )
    CFDictionarySetValue(attributes, kSecAttrKeyType, kSecAttrKeyTypeECSECPrimeRandom)
    CFDictionarySetValue(attributes, kSecAttrKeyClass, kSecAttrKeyClassPublic)
    val point = listOf(publicKey).toCFData()
    val key = SecKeyCreateWithData(point, attributes, null)
    CFRelease(point)
    CFRelease(attributes)
    if (key == null) return false
    val signed = parts.toCFData()
    val sign = listOf(signature).toCFData()
    val valid =
        SecKeyVerifySignature(
            key,
            kSecKeyAlgorithmECDSASignatureMessageX962SHA256,
            signed,
            sign,
            null,
        )
    CFRelease(signed)
    CFRelease(sign)
    CFRelease(key)
    return valid
}

private fun List<ByteArray>.toCFData(): CFDataRef? {
    val data = CFDataCreateMutable(null, 0)
    for (part in this) if (part.isNotEmpty())
        part.usePinned {
            CFDataAppendBytes(data, it.addressOf(0).reinterpret(), part.size.toLong())
        }
    return data
}

internal actual fun digest(bytes: ByteArray): String {
    val result = ByteArray(32)
    result.usePinned { out ->
        bytes.usePinned { input ->
            platform.CoreCrypto.CC_SHA256(
                if (bytes.isEmpty()) null else input.addressOf(0),
                bytes.size.toUInt(),
                out.addressOf(0).reinterpret(),
            )
        }
    }
    return result.toHexString()
}
