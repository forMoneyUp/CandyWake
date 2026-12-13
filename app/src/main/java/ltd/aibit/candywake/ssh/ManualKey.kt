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

internal fun normalizeManualKey(text: String): String {
    require(text.length in 1..PRIVATE_KEY_LIMIT)
    val value = text.trim()
    val header = value.startsWith("-----BEGIN ")
    val body = if (header) value.substringAfter("-----BEGIN ").substringAfter("-----").substringBefore("-----END ") else value
    val bytes = Base64.decode(body.filterNot(Char::isWhitespace))
    try {
        val format = keyFormat(bytes)
        val begin = "-----BEGIN $format-----"
        val end = "-----END $format-----"
        if (header) require(value == begin + body + end)
        val pem = begin + "\n" + Base64.encode(bytes).chunked(64).joinToString("\n") + "\n" + end + "\n"
        require(pem.length <= PRIVATE_KEY_LIMIT)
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
