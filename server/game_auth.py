import base64
import hashlib
import hmac
import json
import re
import secrets
import struct
import threading
import time
import urllib.error
import urllib.parse
import urllib.request


PROFILE = re.compile(r"[0-9a-f]{32}")
CHALLENGE = re.compile(r"[0-9a-f]{40}")
PROOF = re.compile(r"[0-9a-f]{64}")
SESSION = re.compile(r"[A-Za-z0-9_-]{75}")
SESSION_SECONDS = 12 * 3600
VERIFY_URL = "https://sessionserver.mojang.com/session/minecraft/hasJoined"


def minecraft_profile(name, challenge):
    query = urllib.parse.urlencode({"username": name, "serverId": challenge})
    try:
        with urllib.request.urlopen(VERIFY_URL + "?" + query, timeout=5) as response:
            if response.status != 200:
                return None
            result = json.loads(response.read(65537))
    except urllib.error.HTTPError as error:
        if error.code in (403, 404):
            return None
        raise
    return result.get("id"), result.get("name")


class GameAuth:
    def __init__(self, verify=minecraft_profile, secret=None):
        self.verify = verify
        self.secret = secret or secrets.token_bytes(32)
        self.challenges = {}
        self.lock = threading.Lock()
        self.verifiers = threading.BoundedSemaphore(4)

    def exchange(self, profile, action, proof, name, accept):
        if not PROFILE.fullmatch(profile) or not PROOF.fullmatch(proof):
            return 400, b""
        if name is None:
            return 403, b""
        now = time.monotonic()
        with self.lock:
            self.challenges = {key: value for key, value in self.challenges.items() if value[2] > now}
            if action == "challenge":
                if len(self.challenges) >= 512:
                    return 503, b""
                nonce = secrets.token_hex(20)
                self.challenges[nonce] = (profile, proof, now + 90, name.lower())
                return 200, nonce.encode("ascii")
            value = self.challenges.get(action)
            if value is None or value[:2] != (profile, proof) or value[3] != name.lower():
                return 403, b""
            del self.challenges[action]
        if not self.verifiers.acquire(blocking=False):
            return 503, b""
        try:
            identity = self.verify(name, action)
        except (OSError, ValueError):
            return 503, b""
        finally:
            self.verifiers.release()
        if not identity or not isinstance(identity[1], str) or identity[0] != profile or identity[1].lower() != name.lower():
            return 403, b""
        if not accept(profile, identity[1]):
            return 403, b""
        expiry = int(time.time()) + SESSION_SECONDS
        value = bytes.fromhex(profile) + struct.pack(">Q", expiry)
        signed = value + hmac.digest(self.secret, value, hashlib.sha256)
        return 200, base64.urlsafe_b64encode(signed).rstrip(b"=")

    def profile(self, session):
        if not SESSION.fullmatch(session):
            return None
        raw = base64.urlsafe_b64decode(session + "=")
        value, signature = raw[:24], raw[24:]
        if not hmac.compare_digest(signature, hmac.digest(self.secret, value, hashlib.sha256)):
            return None
        expiry, = struct.unpack(">Q", value[16:])
        if expiry <= time.time():
            return None
        return value[:16].hex()
