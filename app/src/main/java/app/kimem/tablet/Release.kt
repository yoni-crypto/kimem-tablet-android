package app.kimem.tablet

import android.util.Base64
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.File
import java.security.MessageDigest

/**
 * The release key's public half. kimem.app keeps only files signed with the private half (GitHub's
 * secrets), and the tablet checks again here before it uses one: a file from anywhere else, or a
 * changed byte, is thrown away. Same text as src/server/tablet/releases.ts.
 */
object Release {
    private const val PUBLIC_KEY = "Qxa63Ce9qnXTCcHsjtsvjJ9Yx0Eo0G9fTDbJJsQwLBE="

    fun signedText(kind: String, build: Int, version: String, sha256: String) =
        "kimem-tablet\n$kind\n$build\n$version\n$sha256"

    fun verify(kind: String, build: Int, version: String, sha256: String, signature: String): Boolean = try {
        val key = Ed25519PublicKeyParameters(Base64.decode(PUBLIC_KEY, Base64.NO_WRAP), 0)
        val msg = signedText(kind, build, version, sha256).toByteArray(Charsets.UTF_8)
        Ed25519Signer().run {
            init(false, key)
            update(msg, 0, msg.size)
            verifySignature(Base64.decode(signature, Base64.NO_WRAP))
        }
    } catch (e: Exception) {
        false
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
