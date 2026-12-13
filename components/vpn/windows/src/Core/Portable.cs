using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace GlassVpn.Core;

/// <summary>Versioned configuration exchange, encrypted with a user-supplied passphrase.</summary>
public static class Portable
{
    const string Format = "glassvpn-config";
    const string EnvelopeFormat = "glassvpn-encrypted-config";
    const int Version = 1, Iterations = 600_000;
    const string Kdf = "PBKDF2-HMAC-SHA256", Cipher = "AES-256-GCM";
    static readonly byte[] Aad = "glassvpn-config-v1"u8.ToArray();

    public static string Export(Settings settings, List<Server> servers, string password,
        byte[]? salt = null, byte[]? nonce = null)
    {
        var secret = Password(password);
        salt ??= RandomNumberGenerator.GetBytes(16);
        nonce ??= RandomNumberGenerator.GetBytes(12);
        if (salt.Length != 16 || nonce.Length != 12)
            throw new InvalidDataException("Некорректные параметры шифрования");
        var payload = new JsonObject
        {
            ["format"] = Format,
            ["version"] = Version,
            ["settings"] = new JsonObject
            {
                ["subscriptions"] = Strings(settings.Subscriptions),
                ["selected"] = settings.Selected,
                ["fallback_direct"] = settings.FallbackDirect,
                ["vpn_only"] = Strings(settings.VpnOnly),
                ["direct_apps"] = Strings(settings.DirectApps),
            },
            ["servers"] = JsonSerializer.SerializeToNode(servers, ModelJson.Default.ListServer),
        }.ToJsonString();
        var plain = Encoding.UTF8.GetBytes(payload);
        var key = Rfc2898DeriveBytes.Pbkdf2(secret, salt, Iterations, HashAlgorithmName.SHA256, 32);
        using var aes = new AesGcm(key, 16);
        var data = new byte[plain.Length];
        var tag = new byte[16];
        aes.Encrypt(nonce, plain, data, tag, Aad);
        return new JsonObject
        {
            ["format"] = EnvelopeFormat,
            ["version"] = Version,
            ["kdf"] = Kdf,
            ["iterations"] = Iterations,
            ["salt"] = Convert.ToBase64String(salt),
            ["cipher"] = Cipher,
            ["nonce"] = Convert.ToBase64String(nonce),
            ["tag"] = Convert.ToBase64String(tag),
            ["data"] = Convert.ToBase64String(data),
        }.ToJsonString(new JsonSerializerOptions { WriteIndented = true }) + "\n";
    }

    public static (Settings Settings, List<Server> Servers) Import(string raw, string password)
    {
        var secret = Password(password);
        if (Encoding.UTF8.GetByteCount(raw) > 4 * 1024 * 1024)
            throw new InvalidDataException("Файл конфигурации слишком большой");
        JsonObject envelope;
        try
        {
            envelope = JsonNode.Parse(raw) as JsonObject ?? throw new InvalidDataException("Это не файл конфигурации GlassVPN");
        }
        catch (JsonException e)
        {
            throw new InvalidDataException("Это не файл конфигурации GlassVPN", e);
        }
        if ((string?)envelope["format"] != EnvelopeFormat)
            throw new InvalidDataException("Неизвестный формат файла");
        if ((int?)envelope["version"] != Version || (string?)envelope["kdf"] != Kdf || (string?)envelope["cipher"] != Cipher)
            throw new InvalidDataException("Эта версия конфигурации не поддерживается");
        var iterations = (int?)envelope["iterations"] ?? 0;
        if (iterations is < 100_000 or > 2_000_000)
            throw new InvalidDataException("Некорректные параметры PBKDF2");
        var salt = Bytes(envelope, "salt", 16);
        var nonce = Bytes(envelope, "nonce", 12);
        var tag = Bytes(envelope, "tag", 16);
        byte[] data;
        try
        {
            data = Convert.FromBase64String((string?)envelope["data"] ?? "");
        }
        catch (FormatException e)
        {
            throw new InvalidDataException("Повреждены зашифрованные данные", e);
        }
        if (data.Length > 3 * 1024 * 1024)
            throw new InvalidDataException("Файл конфигурации слишком большой");
        try
        {
            var key = Rfc2898DeriveBytes.Pbkdf2(secret, salt, iterations, HashAlgorithmName.SHA256, 32);
            using var aes = new AesGcm(key, 16);
            var plain = new byte[data.Length];
            aes.Decrypt(nonce, data, tag, plain, Aad);
            var decoded = JsonNode.Parse(plain) as JsonObject ?? throw new InvalidDataException("Повреждённая конфигурация");
            if ((string?)decoded["format"] != Format || (int?)decoded["version"] != Version)
                throw new InvalidDataException("Неизвестное содержимое конфигурации");
            var st = decoded["settings"] as JsonObject ?? throw new InvalidDataException("В конфигурации нет настроек");
            var settings = new Settings
            {
                Subscriptions = StringList(st["subscriptions"]),
                Selected = (string?)st["selected"],
                FallbackDirect = (bool?)st["fallback_direct"] ?? true,
                VpnOnly = StringList(st["vpn_only"]),
                DirectApps = StringList(st["direct_apps"]),
            };
            var node = decoded["servers"] ?? throw new InvalidDataException("В конфигурации нет серверов");
            var servers = JsonSerializer.Deserialize(node, ModelJson.Default.ListServer) ?? [];
            if (servers.Any(s => string.IsNullOrWhiteSpace(s.Name) || string.IsNullOrWhiteSpace(s.Uuid) ||
                                 string.IsNullOrWhiteSpace(s.Host) || s.Port is < 1 or > 65535))
                throw new InvalidDataException("Некорректный сервер в конфигурации");
            return (settings, servers);
        }
        catch (InvalidDataException)
        {
            throw;
        }
        catch (Exception e) when (e is CryptographicException or JsonException or InvalidOperationException)
        {
            throw new InvalidDataException("Неверный пароль или повреждённый файл", e);
        }
    }

    static byte[] Password(string password)
    {
        if (password.Length < 8)
            throw new InvalidDataException("Пароль должен содержать не меньше 8 символов");
        return Encoding.UTF8.GetBytes(password);
    }

    static JsonArray Strings(IEnumerable<string> values) => [.. values.Where(x => !string.IsNullOrWhiteSpace(x))
        .Select(x => x.Trim()).Distinct().Select(x => (JsonNode)x)];

    static List<string> StringList(JsonNode? node) => node is JsonArray a
        ? [.. a.Select(x => ((string?)x ?? "").Trim()).Where(x => x.Length > 0).Distinct()]
        : throw new InvalidDataException("Список правил имеет неверный формат");

    static byte[] Bytes(JsonObject envelope, string field, int size)
    {
        try
        {
            var value = Convert.FromBase64String((string?)envelope[field] ?? "");
            if (value.Length != size)
                throw new InvalidDataException($"Некорректный размер поля {field}");
            return value;
        }
        catch (FormatException e)
        {
            throw new InvalidDataException($"Некорректное поле {field}", e);
        }
    }
}
