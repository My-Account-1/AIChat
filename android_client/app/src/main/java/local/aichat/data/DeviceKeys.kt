package local.aichat.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** 每次登录生成独立的不可导出私钥，注销只删除本次会话的密钥。 */
internal object DeviceKeys {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun create(alias: String): String =
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            .apply {
                initialize(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build(),
                )
            }
            .generateKeyPair().public.encoded.base64()

    fun delete(alias: String) = store().deleteEntry(alias)

    fun sign(alias: String, message: String): String {
        val key = store().getKey(alias, null) as? PrivateKey
            ?: throw DeviceCredentialLost()
        val der =
            try {
                Signature.getInstance("SHA256withECDSA").apply {
                    initSign(key)
                    update(message.toByteArray())
                }.sign()
            } catch (error: java.security.InvalidKeyException) {
                throw DeviceCredentialLost()
            } catch (error: GeneralSecurityException) {
                throw IOException("无法使用本机登录凭据", error)
            }
        // Android 签名是 DER 整数对，HTTP 消息签名使用两个固定宽度的无符号整数。
        var cursor = 2
        val signature = ByteArray(64)
        for (destination in listOf(0, 32)) {
            val size = der[cursor + 1].toInt()
            cursor += 2
            val length = minOf(size, 32)
            der.copyInto(signature, destination + 32 - length, cursor + size - length, cursor + size)
            cursor += size
        }
        return signature.base64()
    }
}

internal fun ByteArray.base64(): String = Base64.encodeToString(this, Base64.NO_WRAP)
