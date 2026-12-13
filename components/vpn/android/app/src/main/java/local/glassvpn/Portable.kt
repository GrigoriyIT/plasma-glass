package local.glassvpn

import org.json.JSONArray
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val PORTABLE_FORMAT = "glassvpn-config"
private const val ENVELOPE_FORMAT = "glassvpn-encrypted-config"
private const val PORTABLE_VERSION = 1
private const val PORTABLE_KDF = "PBKDF2-HMAC-SHA256"
private const val PORTABLE_CIPHER = "AES-256-GCM"
private const val PORTABLE_ITERATIONS = 600_000
private val PORTABLE_AAD = "glassvpn-config-v1".toByteArray()

class PortableException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class PortableSettings(
    val subscriptions: List<String>,
    val selected: String?,
    val fallbackDirect: Boolean,
    val vpnOnly: List<String>,
    val directApps: List<String>,
) {
    fun toJson() = JSONObject()
        .put("subscriptions", JSONArray(subscriptions))
        .put("selected", selected ?: JSONObject.NULL)
        .put("fallback_direct", fallbackDirect)
        .put("vpn_only", JSONArray(vpnOnly))
        .put("direct_apps", JSONArray(directApps))

    companion object {
        fun fromJson(o: JSONObject) = PortableSettings(
            subscriptions = stringList(o.getJSONArray("subscriptions")),
            selected = if (o.isNull("selected")) null else o.getString("selected"),
            fallbackDirect = o.getBoolean("fallback_direct"),
            vpnOnly = stringList(o.getJSONArray("vpn_only")),
            directApps = stringList(o.getJSONArray("direct_apps")),
        )
    }
}

private fun stringList(a: JSONArray) = List(a.length()) {
    val value = a.getString(it).trim()
    if (value.isEmpty()) throw PortableException("Пустое значение в списке правил")
    value
}.distinct()

private fun portablePayload(settings: PortableSettings, servers: List<Server>) = JSONObject()
    .put("format", PORTABLE_FORMAT)
    .put("version", PORTABLE_VERSION)
    .put("settings", settings.toJson())
    .put("servers", JSONArray(servers.map { it.toJson() }))

private fun passwordBytes(password: String): ByteArray {
    if (password.length < 8) throw PortableException("Пароль должен содержать не меньше 8 символов")
    return password.toByteArray(Charsets.UTF_8)
}

private fun key(password: ByteArray, salt: ByteArray, iterations: Int): SecretKeySpec {
    val spec = PBEKeySpec(password.toString(Charsets.UTF_8).toCharArray(), salt, iterations, 256)
    return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
}

private fun b64(envelope: JSONObject, field: String, size: Int): ByteArray = try {
    Base64.getDecoder().decode(envelope.getString(field)).also {
        if (it.size != size) throw PortableException("Некорректный размер поля $field")
    }
} catch (e: IllegalArgumentException) {
    throw PortableException("Некорректное поле $field", e)
} catch (e: org.json.JSONException) {
    throw PortableException("Некорректное поле $field", e)
}

fun sealPortable(settings: PortableSettings, servers: List<Server>, password: String,
                 salt: ByteArray? = null, nonce: ByteArray? = null): ByteArray {
    val secret = passwordBytes(password)
    val random = SecureRandom()
    val actualSalt = salt ?: ByteArray(16).also { random.nextBytes(it) }
    val actualNonce = nonce ?: ByteArray(12).also { random.nextBytes(it) }
    if (actualSalt.size != 16 || actualNonce.size != 12) throw PortableException("Некорректные параметры шифрования")
    return try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(secret, actualSalt, PORTABLE_ITERATIONS), GCMParameterSpec(128, actualNonce))
        cipher.updateAAD(PORTABLE_AAD)
        val plain = portablePayload(settings, servers).toString().toByteArray(Charsets.UTF_8)
        val encrypted = cipher.doFinal(plain)
        val data = encrypted.copyOfRange(0, encrypted.size - 16)
        val tag = encrypted.copyOfRange(encrypted.size - 16, encrypted.size)
        JSONObject()
            .put("format", ENVELOPE_FORMAT)
            .put("version", PORTABLE_VERSION)
            .put("kdf", PORTABLE_KDF)
            .put("iterations", PORTABLE_ITERATIONS)
            .put("salt", Base64.getEncoder().encodeToString(actualSalt))
            .put("cipher", PORTABLE_CIPHER)
            .put("nonce", Base64.getEncoder().encodeToString(actualNonce))
            .put("tag", Base64.getEncoder().encodeToString(tag))
            .put("data", Base64.getEncoder().encodeToString(data))
            .toString(2).toByteArray(Charsets.UTF_8) + "\n".toByteArray()
    } catch (e: GeneralSecurityException) {
        throw PortableException("Не удалось зашифровать конфигурацию", e)
    }
}

fun openPortable(raw: ByteArray, password: String): Pair<PortableSettings, List<Server>> {
    val secret = passwordBytes(password)
    if (raw.size > 4 * 1024 * 1024) throw PortableException("Файл конфигурации слишком большой")
    try {
        val envelope = JSONObject(raw.toString(Charsets.UTF_8))
        if (envelope.getString("format") != ENVELOPE_FORMAT) throw PortableException("Неизвестный формат файла")
        if (envelope.getInt("version") != PORTABLE_VERSION || envelope.getString("kdf") != PORTABLE_KDF ||
            envelope.getString("cipher") != PORTABLE_CIPHER) throw PortableException("Эта версия конфигурации не поддерживается")
        val iterations = envelope.getInt("iterations")
        if (iterations !in 100_000..2_000_000) throw PortableException("Некорректные параметры PBKDF2")
        val salt = b64(envelope, "salt", 16)
        val nonce = b64(envelope, "nonce", 12)
        val tag = b64(envelope, "tag", 16)
        val data = Base64.getDecoder().decode(envelope.getString("data"))
        if (data.size > 3 * 1024 * 1024) throw PortableException("Файл конфигурации слишком большой")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(secret, salt, iterations), GCMParameterSpec(128, nonce))
        cipher.updateAAD(PORTABLE_AAD)
        val decoded = JSONObject(cipher.doFinal(data + tag).toString(Charsets.UTF_8))
        if (decoded.getString("format") != PORTABLE_FORMAT || decoded.getInt("version") != PORTABLE_VERSION)
            throw PortableException("Неизвестное содержимое конфигурации")
        val settings = PortableSettings.fromJson(decoded.getJSONObject("settings"))
        val array = decoded.getJSONArray("servers")
        val servers = List(array.length()) {
            Server.fromJson(array.getJSONObject(it)).also { s ->
                if (s.name.isEmpty() || s.uuid.isEmpty() || s.host.isEmpty() || s.port !in 1..65535)
                    throw PortableException("Некорректный сервер в конфигурации")
            }
        }
        return settings to servers
    } catch (e: PortableException) {
        throw e
    } catch (e: GeneralSecurityException) {
        throw PortableException("Неверный пароль или повреждённый файл", e)
    } catch (e: Exception) {
        throw PortableException("Повреждённая конфигурация GlassVPN", e)
    }
}

fun Store.exportPortable(password: String) = sealPortable(
    PortableSettings(subscriptions, selected, fallbackDirect, vpnOnly, excluded.toList().sorted()), servers, password)

fun Store.importPortable(raw: ByteArray, password: String) {
    val (settings, importedServers) = openPortable(raw, password)
    replacePortable(settings, importedServers)
}
