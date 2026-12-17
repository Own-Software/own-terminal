#!/usr/bin/env python3
"""Phone public keys (JWK / JWK set) for the Workload Identity Federation provider. Stdlib only.

The provider's uploaded JWKS is the list of phones allowed to sign in, so every key is checked before it goes up:
EC P-256 / ES256 / sig, public part only, a kid of the form `<model-slug>-<10 hex chars of its thumbprint>`,
at most 8 keys (Google's limit), no key twice.

CLI (used by infra/mode.sh; FILE may be '-' for stdin; an empty set file means no keys):
  jwks.py validate FILE          a JWK or a JWK set; prints "ok" or the reason, exit 1 if refused
  jwks.py add SET_FILE JWK_FILE  prints the new set (JSON) on stdout
  jwks.py remove SET_FILE KID    prints the new set (JSON) on stdout
  jwks.py thumbprint JWK_FILE    prints the RFC 7638 SHA-256 thumbprint (base64url) and the kid suffix
  jwks.py diff OLD_FILE NEW_FILE prints "+ kid" / "- kid" / "~ kid" (same kid, different key) lines
  jwks.py list SET_FILE          prints "kid<TAB>thumbprint" per key, in set order
  jwks.py enrol-file FILE TARGET JWK_OUT
                                 checks a phone's enrol file (see ENROL FILE below) made for TARGET
                                 (test|live|debug), writes its JWK to JWK_OUT and prints
                                 "kid<TAB>model<TAB>securityLevel<TAB>appVersion<TAB>thumbprint"
  jwks.py slug MODEL             prints the kid prefix for a phone model ("TP-100F" -> "tp-100f")
Exit codes: 0 ok, 1 refused (reason on stderr), 2 usage.

ENROL FILE: written by the app to <getExternalFilesDir("enrol")>/<target>.jwk.json, read by `infra/mode.sh enrol`
(from the phone over adb, or from a file with --jwk-file). One JSON object, all members required, no others:
  {"version": 1, "target": "test", "model": "TP-100F", "securityLevel": "STRONGBOX", "appVersion": "0.3.0-test",
   "jwk": {"kty": "EC", "crv": "P-256", "alg": "ES256", "use": "sig", "kid": "tp-100f-0123456789",
           "x": "<43 base64url chars>", "y": "<43 base64url chars>"}}
  version        1
  target         test | live | debug (debug = the debug app's key; it is enrolled in the test pool)
  model          android.os.Build.MODEL, 1-64 printable ASCII chars
  securityLevel  STRONGBOX | TEE | SOFTWARE (SOFTWARE is for development-machine tests only; mode.sh refuses it for live)
  appVersion     the app's versionName, 1-64 printable ASCII chars
  jwk            the PUBLIC key only (see validate); kid = slug(model) + "-" + kid_suffix(jwk), where slug lowercases,
                 turns each run of characters outside [a-z0-9] into "-", trims "-" and keeps at most 29 chars
"""

import base64
import hashlib
import json
import re
import sys

MAX_KEYS = 8  # "A maximum of 8 keys can be uploaded" (WIF uploaded JWKS)
KID_RE = re.compile(r"^[a-z0-9-]{3,40}$")
KID_SUFFIX_LEN = 10

PUBLIC_MEMBERS = {"kty", "crv", "alg", "use", "kid", "x", "y"}
PRIVATE_MEMBERS = {"d", "p", "q", "dp", "dq", "qi", "oth", "k"}

# RFC 7638 §3.2: required members per key type, used for the thumbprint.
THUMBPRINT_MEMBERS = {
    "EC": ("crv", "kty", "x", "y"),
    "RSA": ("e", "kty", "n"),
    "OKP": ("crv", "kty", "x"),
    "oct": ("k", "kty"),
}

# NIST P-256 (SEC 2 secp256r1): y^2 = x^3 - 3x + b (mod p)
_P256_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_P256_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B


ENROL_VERSION = 1
ENROL_MEMBERS = {"version", "target", "model", "securityLevel", "appVersion", "jwk"}
ENROL_TARGETS = ("test", "live", "debug")
SECURITY_LEVELS = ("STRONGBOX", "TEE", "SOFTWARE")
SLUG_MAX = 40 - 1 - KID_SUFFIX_LEN  # a kid is at most 40 chars: slug + "-" + suffix
_TEXT_RE = re.compile(r"[\x20-\x7e]{1,64}")  # printable ASCII only, so it is safe to show in a terminal


class JwksError(ValueError):
    """A key or key set that must not be uploaded; the message says why."""


def b64url_decode(s: str) -> bytes:
    if not isinstance(s, str) or not re.fullmatch(r"[A-Za-z0-9_-]*", s):
        raise JwksError("not unpadded base64url")
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def b64url_encode(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode("ascii")


def _thumbprint_digest(jwk: dict) -> bytes:
    kty = jwk.get("kty") if isinstance(jwk, dict) else None
    members = THUMBPRINT_MEMBERS.get(kty)
    if members is None:
        raise JwksError(f"unsupported kty {kty!r}")
    missing = [m for m in members if not isinstance(jwk.get(m), str)]
    if missing:
        raise JwksError(f"missing {', '.join(missing)}")
    canonical = json.dumps({m: jwk[m] for m in members}, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(canonical.encode("utf-8")).digest()


def thumbprint(jwk: dict) -> str:
    """RFC 7638 JWK SHA-256 thumbprint, base64url without padding."""
    return b64url_encode(_thumbprint_digest(jwk))


def kid_suffix(jwk: dict) -> str:
    """The last part of a phone's kid: first 10 lowercase hex chars of the thumbprint (fits [a-z0-9-])."""
    return _thumbprint_digest(jwk).hex()[:KID_SUFFIX_LEN]


def _coord(jwk: dict, name: str) -> int:
    v = jwk.get(name)
    if not isinstance(v, str) or len(v) != 43:
        raise JwksError(f"'{name}' must be 43 base64url chars")
    raw = b64url_decode(v)
    if len(raw) != 32 or b64url_encode(raw) != v:
        raise JwksError(f"'{name}' is not a 32-byte coordinate")
    return int.from_bytes(raw, "big")


def validate(jwk) -> None:
    """Raises JwksError unless jwk is a public ES256 P-256 signing key with a well-formed kid."""
    if not isinstance(jwk, dict):
        raise JwksError("a JWK must be a JSON object")
    private = sorted(PRIVATE_MEMBERS & jwk.keys())
    if private:
        raise JwksError(f"contains private key material ({', '.join(private)}); only the public key may be uploaded")
    unknown = sorted(jwk.keys() - PUBLIC_MEMBERS)
    if unknown:
        raise JwksError(f"unexpected members: {', '.join(unknown)}")
    for member, want in (("kty", "EC"), ("crv", "P-256"), ("alg", "ES256"), ("use", "sig")):
        if jwk.get(member) != want:
            raise JwksError(f"'{member}' must be {want!r}, got {jwk.get(member)!r}")
    x, y = _coord(jwk, "x"), _coord(jwk, "y")
    if x >= _P256_P or y >= _P256_P or (y * y - (x * x * x - 3 * x + _P256_B)) % _P256_P != 0:
        raise JwksError("x/y is not a point on P-256")
    kid = jwk.get("kid")
    if not isinstance(kid, str) or not KID_RE.fullmatch(kid):
        raise JwksError(f"kid {kid!r} must match {KID_RE.pattern}")
    suffix = kid_suffix(jwk)
    if not kid.endswith("-" + suffix) or len(kid) == len(suffix) + 1:
        raise JwksError(f"kid {kid!r} must be '<model>-{suffix}' (its thumbprint suffix)")


def model_slug(model: str) -> str:
    """kid prefix for a phone model: lowercase, runs of other chars -> "-", trimmed, at most SLUG_MAX chars."""
    slug = re.sub(r"[^a-z0-9]+", "-", model.lower()).strip("-")[:SLUG_MAX].rstrip("-")
    return slug or "phone"


def read_enrol(obj, target: str) -> dict:
    """Checks a phone's enrol file (ENROL FILE in the module doc) made for `target`; returns it. Raises JwksError."""
    if not isinstance(obj, dict):
        raise JwksError("an enrol file must be a JSON object")
    missing = sorted(ENROL_MEMBERS - obj.keys())
    unknown = sorted(obj.keys() - ENROL_MEMBERS)
    if missing or unknown:
        raise JwksError(f"enrol file: missing {', '.join(missing) or 'nothing'}; "
                        f"unexpected {', '.join(unknown) or 'nothing'}")
    if isinstance(obj["version"], bool) or obj["version"] != ENROL_VERSION:
        raise JwksError(f"enrol file version {obj['version']!r}; this script reads version {ENROL_VERSION}")
    if target not in ENROL_TARGETS:
        raise JwksError(f"target must be one of {', '.join(ENROL_TARGETS)}")
    if obj["target"] != target:
        raise JwksError(f"this key was made for {obj['target']!r}, not {target!r}")
    for member in ("model", "appVersion"):
        if not isinstance(obj[member], str) or not _TEXT_RE.fullmatch(obj[member]):
            raise JwksError(f"'{member}' must be 1-64 printable ASCII chars")
    if obj["securityLevel"] not in SECURITY_LEVELS:
        raise JwksError(f"securityLevel must be one of {', '.join(SECURITY_LEVELS)}")
    jwk = obj["jwk"]
    validate(jwk)
    want = f"{model_slug(obj['model'])}-{kid_suffix(jwk)}"
    if jwk["kid"] != want:
        raise JwksError(f"kid {jwk['kid']!r} doesn't match model {obj['model']!r}; expected {want!r}")
    return obj


def validate_set(jwks) -> None:
    """Raises JwksError unless jwks is {"keys": [...]} of valid, distinct keys, at most MAX_KEYS."""
    if not isinstance(jwks, dict) or set(jwks.keys()) != {"keys"} or not isinstance(jwks["keys"], list):
        raise JwksError('a JWK set must be {"keys": [...]} and nothing else')
    keys = jwks["keys"]
    if len(keys) > MAX_KEYS:
        raise JwksError(f"{len(keys)} keys; the provider accepts at most {MAX_KEYS}")
    kids, prints = {}, {}
    for jwk in keys:
        validate(jwk)
        if jwk["kid"] in kids:
            raise JwksError(f"kid {jwk['kid']!r} appears twice")
        tp = thumbprint(jwk)
        if tp in prints:
            raise JwksError(f"the same key appears as {prints[tp]!r} and {jwk['kid']!r}")
        kids[jwk["kid"]] = tp
        prints[tp] = jwk["kid"]


def add(jwks: dict, jwk: dict) -> dict:
    """Returns a new set with jwk appended. Refuses a duplicate kid, the same key under another kid, or a 9th key."""
    validate_set(jwks)
    validate(jwk)
    keys = jwks["keys"]
    tp = thumbprint(jwk)
    for existing in keys:
        if existing["kid"] == jwk["kid"]:
            raise JwksError(f"kid {jwk['kid']!r} is already enrolled")
        if thumbprint(existing) == tp:
            raise JwksError(f"this key is already enrolled as {existing['kid']!r}")
    if len(keys) >= MAX_KEYS:
        raise JwksError(f"already {MAX_KEYS} keys (the provider's maximum); revoke one first")
    return {"keys": [dict(k) for k in keys] + [dict(jwk)]}


def remove(jwks: dict, kid: str) -> dict:
    """Returns a new set without kid. Refuses an unknown kid. May return an empty set (callers decide what to do)."""
    validate_set(jwks)
    if not any(k["kid"] == kid for k in jwks["keys"]):
        raise JwksError(f"kid {kid!r} is not enrolled")
    return {"keys": [dict(k) for k in jwks["keys"] if k["kid"] != kid]}


def diff(old: dict, new: dict) -> dict:
    """{"added": [...], "removed": [...], "changed": [...]} kids, each sorted; "changed" = same kid, different key."""
    o = {k.get("kid"): k for k in old.get("keys", [])}
    n = {k.get("kid"): k for k in new.get("keys", [])}
    return {
        "added": sorted(n.keys() - o.keys()),
        "removed": sorted(o.keys() - n.keys()),
        "changed": sorted(k for k in o.keys() & n.keys() if thumbprint(o[k]) != thumbprint(n[k])),
    }


def _no_duplicate_members(pairs):
    seen = {}
    for k, v in pairs:
        if k in seen:
            raise JwksError(f"duplicate member {k!r}")
        seen[k] = v
    return seen


def loads(text: str):
    """Parses JSON, rejecting duplicate member names (RFC 7517 §4). Blank text = empty set."""
    if not text.strip():
        return {"keys": []}
    try:
        return json.loads(text, object_pairs_hook=_no_duplicate_members)
    except json.JSONDecodeError as e:
        raise JwksError(f"not JSON: {e.msg} at line {e.lineno}") from None


def _read(path: str):
    if path == "-":
        return loads(sys.stdin.read())
    with open(path, encoding="utf-8") as f:
        return loads(f.read())


def main(argv: list[str]) -> int:
    usage = __doc__.split("CLI", 1)[1]
    cmd, args = (argv[0], argv[1:]) if argv else ("", [])
    arity = {"validate": 1, "add": 2, "remove": 2, "thumbprint": 1, "diff": 2, "list": 1, "enrol-file": 3, "slug": 1}
    if arity.get(cmd) != len(args):
        print("usage: CLI" + usage, file=sys.stderr, end="")
        return 2
    try:
        if cmd == "validate":
            obj = _read(args[0])
            (validate_set if isinstance(obj, dict) and "keys" in obj else validate)(obj)
            print("ok")
        elif cmd == "add":
            print(json.dumps(add(_read(args[0]), _read(args[1])), indent=2))
        elif cmd == "remove":
            print(json.dumps(remove(_read(args[0]), args[1]), indent=2))
        elif cmd == "thumbprint":
            jwk = _read(args[0])
            print(thumbprint(jwk), kid_suffix(jwk))
        elif cmd == "diff":
            d = diff(_read(args[0]), _read(args[1]))
            for sign, key in (("+", "added"), ("-", "removed"), ("~", "changed")):
                for kid in d[key]:
                    print(sign, kid)
        elif cmd == "list":
            keyset = _read(args[0])
            validate_set(keyset)
            for jwk in keyset["keys"]:
                print(f"{jwk['kid']}\t{thumbprint(jwk)}")
        elif cmd == "enrol-file":
            e = read_enrol(_read(args[0]), args[1])
            jwk = e["jwk"]
            with open(args[2], "w", encoding="utf-8") as f:
                json.dump(jwk, f)
            print("\t".join((jwk["kid"], e["model"], e["securityLevel"], e["appVersion"], thumbprint(jwk))))
        elif cmd == "slug":
            print(model_slug(args[0]))
    except JwksError as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1
    except OSError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
