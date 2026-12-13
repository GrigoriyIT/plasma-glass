"""Versioned, passphrase-protected GlassVPN configuration exchange."""
import base64
import binascii
import hashlib
import json
import os
from pathlib import Path

FORMAT = "glassvpn-config"
ENVELOPE_FORMAT = "glassvpn-encrypted-config"
VERSION = 1
KDF = "PBKDF2-HMAC-SHA256"
CIPHER = "AES-256-GCM"
ITERATIONS = 600_000
AAD = b"glassvpn-config-v1"
SERVER_DEFAULTS = {
    "name": "", "uuid": "", "host": "", "port": 443, "type": "tcp", "security": "none",
    "sni": "", "fp": "", "pbk": "", "sid": "", "flow": "", "path": "",
    "host_header": "", "service_name": "", "alpn": "", "encryption": "none",
    "mode": "", "spx": "", "sub": None, "manual": False,
}


class PortableError(ValueError):
    pass


def _strings(value, field):
    if not isinstance(value, list) or not all(isinstance(x, str) for x in value):
        raise PortableError(f"Поле {field} должно быть списком строк")
    return list(dict.fromkeys(x.strip() for x in value if x.strip()))


def payload(settings, servers):
    return {
        "format": FORMAT,
        "version": VERSION,
        "settings": {
            "subscriptions": _strings(settings.get("subscriptions", []), "subscriptions"),
            "selected": settings.get("selected") if isinstance(settings.get("selected"), str) else None,
            "fallback_direct": bool(settings.get("fallback_direct", True)),
            "vpn_only": _strings(settings.get("vpn_only", []), "vpn_only"),
            "direct_apps": _strings(settings.get("direct_apps", []), "direct_apps"),
        },
        "servers": [_server(s) for s in servers],
    }


def _server(value):
    if not isinstance(value, dict):
        raise PortableError("Сервер должен быть объектом")
    result = {}
    for key, default in SERVER_DEFAULTS.items():
        item = value.get(key, default)
        if key == "port":
            if isinstance(item, bool) or not isinstance(item, int) or not 1 <= item <= 65535:
                raise PortableError("Некорректный порт сервера")
        elif key == "manual":
            item = bool(item)
        elif key == "sub":
            item = item if isinstance(item, str) and item else None
        elif not isinstance(item, str):
            raise PortableError(f"Поле сервера {key} должно быть строкой")
        result[key] = item
    for key in ("name", "uuid", "host"):
        if not result[key]:
            raise PortableError(f"У сервера отсутствует {key}")
    return result


def _password(password):
    if not isinstance(password, str) or len(password) < 8:
        raise PortableError("Пароль должен содержать не меньше 8 символов")
    return password.encode("utf-8")


def seal(settings, servers, password, *, salt=None, nonce=None):
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM

    secret = _password(password)
    salt = os.urandom(16) if salt is None else salt
    nonce = os.urandom(12) if nonce is None else nonce
    if len(salt) != 16 or len(nonce) != 12:
        raise PortableError("Некорректные параметры шифрования")
    key = hashlib.pbkdf2_hmac("sha256", secret, salt, ITERATIONS, dklen=32)
    plain = json.dumps(payload(settings, servers), ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    encrypted = AESGCM(key).encrypt(nonce, plain, AAD)
    envelope = {
        "format": ENVELOPE_FORMAT,
        "version": VERSION,
        "kdf": KDF,
        "iterations": ITERATIONS,
        "salt": base64.b64encode(salt).decode("ascii"),
        "cipher": CIPHER,
        "nonce": base64.b64encode(nonce).decode("ascii"),
        "tag": base64.b64encode(encrypted[-16:]).decode("ascii"),
        "data": base64.b64encode(encrypted[:-16]).decode("ascii"),
    }
    return json.dumps(envelope, ensure_ascii=False, indent=2).encode("utf-8") + b"\n"


def _b64(envelope, key, size):
    try:
        value = base64.b64decode(envelope[key], validate=True)
    except (KeyError, binascii.Error, TypeError) as e:
        raise PortableError(f"Некорректное поле {key}") from e
    if len(value) != size:
        raise PortableError(f"Некорректный размер поля {key}")
    return value


def open_envelope(raw, password):
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM

    secret = _password(password)
    if len(raw) > 4 * 1024 * 1024:
        raise PortableError("Файл конфигурации слишком большой")
    try:
        envelope = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise PortableError("Это не файл конфигурации GlassVPN") from e
    if not isinstance(envelope, dict) or envelope.get("format") != ENVELOPE_FORMAT:
        raise PortableError("Неизвестный формат файла")
    if envelope.get("version") != VERSION or envelope.get("kdf") != KDF or envelope.get("cipher") != CIPHER:
        raise PortableError("Эта версия конфигурации не поддерживается")
    iterations = envelope.get("iterations")
    if isinstance(iterations, bool) or not isinstance(iterations, int) or not 100_000 <= iterations <= 2_000_000:
        raise PortableError("Некорректные параметры PBKDF2")
    salt = _b64(envelope, "salt", 16)
    nonce = _b64(envelope, "nonce", 12)
    tag = _b64(envelope, "tag", 16)
    try:
        data = base64.b64decode(envelope["data"], validate=True)
    except (KeyError, binascii.Error, TypeError) as e:
        raise PortableError("Повреждены зашифрованные данные") from e
    if len(data) > 3 * 1024 * 1024:
        raise PortableError("Файл конфигурации слишком большой")
    key = hashlib.pbkdf2_hmac("sha256", secret, salt, iterations, dklen=32)
    try:
        plain = AESGCM(key).decrypt(nonce, data + tag, AAD)
        decoded = json.loads(plain)
    except Exception as e:
        raise PortableError("Неверный пароль или повреждённый файл") from e
    if not isinstance(decoded, dict) or decoded.get("format") != FORMAT or decoded.get("version") != VERSION:
        raise PortableError("Неизвестное содержимое конфигурации")
    if not isinstance(decoded.get("settings"), dict) or not isinstance(decoded.get("servers"), list):
        raise PortableError("В конфигурации нет настроек или серверов")
    clean = payload(decoded["settings"], decoded["servers"])
    return clean["settings"], clean["servers"]


def write(path, data):
    path = Path(path)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_bytes(data)
    os.chmod(tmp, 0o600)
    tmp.replace(path)
