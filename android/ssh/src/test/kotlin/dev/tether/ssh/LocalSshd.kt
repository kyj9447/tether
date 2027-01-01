package dev.tether.ssh

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.DefaultKeyboardInteractiveAuthenticator
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.shell.ProcessShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.security.KeyPair
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

fun samePublicKey(a: String, b: String) = a.split(' ').take(2) == b.split(' ').take(2)

/** 프로세스 안에서 도는 진짜 SSH 서버. 인증 시도를 모두 기록한다. */
class LocalSshd : AutoCloseable {
    val passwordAttempts = AtomicInteger()
    val interactiveAttempts = AtomicInteger()
    val offeredKeys = CopyOnWriteArrayList<String>()
    @Volatile var accept: (String) -> Boolean = { false }
    val server: SshServer = SshServer.setUpDefaultServer()

    init {
        server.host = "127.0.0.1"
        server.port = 0
        rotateHostKey("ssh-ed25519")
        server.setPublickeyAuthenticator { _, key, _ ->
            val line = PublicKeyEntry.toString(key)
            offeredKeys += line
            accept(line)
        }
        // 실제 sshd 처럼 셸을 거쳐 실행한다.
        server.commandFactory = CommandFactory { ch, cmd -> ProcessShellFactory(cmd, "/bin/sh", "-c", cmd).createShell(ch) }
        server.subsystemFactories = listOf(SftpSubsystemFactory())
        server.start()
    }
    fun allowPasswords() {
        server.setPasswordAuthenticator { _, _, _ -> passwordAttempts.incrementAndGet(); true }
        server.keyboardInteractiveAuthenticator = object : DefaultKeyboardInteractiveAuthenticator() {
            override fun authenticate(s: ServerSession?, u: String?, r: MutableList<String>?): Boolean { interactiveAttempts.incrementAndGet(); return true }
        }
    }
    fun rotateHostKey(type: String) {
        val pair: KeyPair = KeyUtils.generateKeyPair(type, 256)
        server.keyPairProvider = KeyPairProvider.wrap(pair)
    }
    val target get() = SshTarget("127.0.0.1", server.port, "tester")
    override fun close() { server.stop(true) }
}
