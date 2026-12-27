package dev.tether.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 개인키와 키 암호를 저장 전에 암호화한다. [context] 는 값이 다른 항목으로 옮겨지는 것을 막는다. */
interface SecretBox {
    fun seal(plain: ByteArray, context: String): ByteArray
    fun open(sealed: ByteArray, context: String): ByteArray
}

/** Android Keystore 의 AES-256-GCM 키를 쓴다. 열쇠는 기기 밖으로 나갈 수 없다. */
class KeystoreBox(private val alias: String = "tether-ssh-keys") : SecretBox {
    @Synchronized private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
    }

    override fun seal(plain: ByteArray, context: String): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        c.updateAAD(context.toByteArray())
        val body = c.doFinal(plain)
        return byteArrayOf(1, c.iv.size.toByte()) + c.iv + body
    }

    override fun open(sealed: ByteArray, context: String): ByteArray {
        require(sealed.size > 2 && sealed[0] == 1.toByte()) { "알 수 없는 저장 형식" }
        val n = sealed[1].toInt()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 2, n))
        c.updateAAD(context.toByteArray())
        return c.doFinal(sealed, 2 + n, sealed.size - 2 - n)
    }
}
