package ltd.aibit.candywake.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import kotlin.io.encoding.Base64
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo

/** Only infer a PEM envelope from an unambiguous binary structure. */
private fun keyFormat(bytes: ByteArray): String {
    if (bytes.size >= 15 && bytes.decodeToString(0, 15) == "openssh-key-v1\u0000") return "OPENSSH PRIVATE KEY"
    val seq = ASN1Sequence.getInstance(bytes)
    require(seq.size() >= 3 && seq.getObjectAt(0) is ASN1Integer)
    return when (seq.getObjectAt(1)) {
        is ASN1Sequence -> {
            PrivateKeyInfo.getInstance(seq)
            "PRIVATE KEY"
        }
        is ASN1OctetString -> "EC PRIVATE KEY"
        is ASN1Integer -> when (seq.size()) {
            9 -> "RSA PRIVATE KEY"
            6 -> "DSA PRIVATE KEY"
            else -> throw IllegalArgumentException()
        }
        else -> throw IllegalArgumentException()
    }
}

internal const val MANUAL_KEY_LIMIT = 65_536

internal fun fitsManualKey(text: String): Boolean {
    if (text.length > MANUAL_KEY_LIMIT) return false
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val point = text.codePointAt(i)
        bytes += when {
            point < 128 -> 1
            point < 2048 -> 2
            point <= 65535 -> 3
            else -> 4
        }
        if (bytes > MANUAL_KEY_LIMIT) return false
        i += Character.charCount(point)
    }
    return true
}

internal fun normalizeManualKey(text: String): String {
    require(fitsManualKey(text))
    val value = text.trim().removePrefix("\uFEFF").trim().replace("\r\n", "\n")
    val header = value.startsWith("-----BEGIN ")
    val body = if (header) value.substringAfter("-----BEGIN ").substringAfter("-----").substringBefore("-----END ") else value
    val encoded = body.filterNot { it in " \t\r\n" }
    require(encoded.isNotEmpty() && '-' !in encoded)
    val bytes = Base64.decode(encoded)
    try {
        val format = keyFormat(bytes)
        val begin = "-----BEGIN $format-----"
        val end = "-----END $format-----"
        if (header) require(value == begin + body + end)
        val pem = begin + "\n" + Base64.encode(bytes).chunked(64).joinToString("\n") + "\n" + end + "\n"
        require(pem.length <= MANUAL_KEY_LIMIT)
        val data = pem.encodeToByteArray()
        try {
            val pair = KeyPair.load(JSch(), data, null)
            try {
                require(!pair.isEncrypted)
                val challenge = "CandyWake key validation".encodeToByteArray()
                val signature = requireNotNull(pair.getSignature(challenge))
                val verifier = requireNotNull(pair.verifier)
                verifier.update(challenge)
                require(verifier.verify(signature))
            } finally {
                pair.dispose()
            }
        } finally {
            data.fill(0)
        }
        return pem
    } finally {
        bytes.fill(0)
    }
}
