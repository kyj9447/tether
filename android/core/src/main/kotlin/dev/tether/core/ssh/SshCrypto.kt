package dev.tether.core.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserAuth
import com.jcraft.jsch.UserAuthNone

/**
 * JSch 전역 설정.
 *
 * Android 에는 기능이 잘린 "BC" 공급자가 들어 있다. 여기서는 공급자를 등록하거나 바꾸지 않고
 * BouncyCastle 의 저수준 API 를 직접 쓰는 `com.jcraft.jsch.bc.*` 구현을 고른다. 패키지 이름이
 * 다르므로(org.bouncycastle / com.android.org.bouncycastle) 서로 충돌하지 않고, JVM 시험과
 * 기기에서 같은 코드가 돈다.
 */
object SshCrypto {
    private val once by lazy {
        val bc = "com.jcraft.jsch.bc"
        JSch.setConfig("ssh-ed25519", "$bc.SignatureEd25519")
        JSch.setConfig("ssh-ed448", "$bc.SignatureEd448")
        JSch.setConfig("keypairgen.eddsa", "$bc.KeyPairGenEdDSA")
        JSch.setConfig("keypairgen_fromprivate.eddsa", "$bc.KeyPairGenEdDSA")
        JSch.setConfig("xdh", "$bc.XDH")
        JSch.setConfig("mlkem768", "$bc.MLKEM768")
        JSch.setConfig("mlkem1024", "$bc.MLKEM1024")
        // 공개키 말고는 어떤 인증 방식도 만들 수 없게 한다. PreferredAuthentications 와 이중 방어.
        JSch.setConfig("PreferredAuthentications", "publickey")
        JSch.setConfig("userauth.none", ProbeOnlyNone::class.java.name)
        JSch.setConfig("userauth.password", RefusedAuth::class.java.name)
        JSch.setConfig("userauth.keyboard-interactive", RefusedAuth::class.java.name)
        JSch.setConfig("userauth.gssapi-with-mic", RefusedAuth::class.java.name)
        true
    }

    fun init() { check(once) }
}

class RefusedAuthException(message: String) : Exception(message)

/** SSH 규격의 'none' 요청은 허용 방식을 물어보는 용도로만 쓴다. 서버가 통과시키면 접속을 거부한다. */
class ProbeOnlyNone : UserAuthNone() {
    override fun start(session: Session): Boolean {
        if (super.start(session)) throw RefusedAuthException("서버가 인증 없이 접속을 허용합니다. 공개키 인증이 아니므로 연결하지 않습니다.")
        return false
    }
}

class RefusedAuth : UserAuth() {
    override fun start(session: Session): Boolean = throw RefusedAuthException("공개키 이외의 인증은 지원하지 않습니다.")
}
