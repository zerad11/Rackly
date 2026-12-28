package dev.rackly.ssh

import android.content.Context
import android.util.Base64
import dev.rackly.data.Server
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.userauth.password.PasswordUtils
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import java.io.IOException
import java.security.SecureRandom

/** SSH-ключи: генерация в телефоне и установка на сервер. */
object Keys {
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    /** Новый ключ Ed25519: (приватный в формате OpenSSH, строка для authorized_keys). */
    fun generateEd25519(comment: String): Pair<String, String> {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val kp = gen.generateKeyPair()
        val priv = kp.private as Ed25519PrivateKeyParameters
        val pub = kp.public as Ed25519PublicKeyParameters
        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\n" +
            b64(OpenSSHPrivateKeyUtil.encodePrivateKey(priv)).chunked(70).joinToString("\n") +
            "\n-----END OPENSSH PRIVATE KEY-----\n"
        val line = "ssh-ed25519 " + b64(OpenSSHPublicKeyUtil.encodePublicKey(pub)) + " " + comment
        return pem to line
    }

    /** Публичный ключ (строка для authorized_keys) из приватного — любого типа, который понимает sshj. */
    fun publicOf(privateKey: String, passphrase: String, comment: String = "rackly"): String {
        val finder = passphrase.takeIf { it.isNotEmpty() }?.let { PasswordUtils.createOneOff(it.toCharArray()) }
        val provider = SSHClient().loadKeys(privateKey.replace("\r\n", "\n").trim() + "\n", null as String?, finder)
        val pk = provider.public
        return KeyType.fromKey(pk).toString() + " " + b64(Buffer.PlainBuffer().putPublicKey(pk).compactData) + " " + comment
    }

    /**
     * Добавить публичный ключ в ~/.ssh/authorized_keys, войдя по паролю (один раз).
     * Повторно ключ не дописывается.
     */
    suspend fun installWithPassword(ctx: Context, server: Server, password: String, publicLine: String): String {
        val socks = Vpn.ensure(ctx.applicationContext, server)
        val cmd = "umask 077; mkdir -p ~/.ssh && touch ~/.ssh/authorized_keys && " +
            "(grep -qxF ${shQuote(publicLine)} ~/.ssh/authorized_keys || echo ${shQuote(publicLine)} >> ~/.ssh/authorized_keys) && " +
            "chmod 700 ~/.ssh && chmod 600 ~/.ssh/authorized_keys && echo RACKLY_OK"
        return withContext(Dispatchers.IO) {
            SshSession.connectWithPassword(ctx.applicationContext, server, password, socks).use { s ->
                val r = s.exec(cmd, 20)
                if (!r.output.contains("RACKLY_OK")) throw IOException("Не удалось записать ключ: " + (r.error.ifBlank { r.output }).take(300))
                "Ключ добавлен в ~/.ssh/authorized_keys пользователя ${server.user}"
            }
        }
    }
}
