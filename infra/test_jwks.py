"""Tests for infra/jwks.py. Run from the repo root: python3 -m unittest -v infra/test_jwks.py"""

import contextlib
import io
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import jwks  # noqa: E402

# P-256 domain parameters (SEC 2), for making real public keys in tests without any crypto library.
P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
GX = 0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296
GY = 0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5


def _add(a, b):
    if a is None:
        return b
    if b is None:
        return a
    (x1, y1), (x2, y2) = a, b
    if x1 == x2 and (y1 + y2) % P == 0:
        return None
    if a == b:
        m = (3 * x1 * x1 - 3) * pow(2 * y1, -1, P) % P
    else:
        m = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (m * m - x1 - x2) % P
    return x3, (m * (x1 - x3) - y1) % P


def _mul(k, pt=(GX, GY)):
    acc = None
    while k:
        if k & 1:
            acc = _add(acc, pt)
        pt = _add(pt, pt)
        k >>= 1
    return acc


def coord(n: int) -> str:
    return jwks.b64url_encode(n.to_bytes(32, "big"))


def make_jwk(scalar: int, model: str = "phone-8", **extra) -> dict:
    x, y = _mul(scalar)
    jwk = {"kty": "EC", "crv": "P-256", "alg": "ES256", "use": "sig", "x": coord(x), "y": coord(y)}
    jwk["kid"] = f"{model}-{jwks.kid_suffix(jwk)}"
    jwk.update(extra)
    return jwk


# RFC 7638 §3.1 example key and its thumbprint.
RFC7638_JWK = {
    "kty": "RSA",
    "n": "0vx7agoebGcQSuuPiLJXZptN9nndrQmbXEps2aiAFbWhM78LhWx4cbbfAAtVT86zwu1RK7aPFFxuhDR1L6tSoc_BJECPebWKRXjBZCiFV4n3"
    "oknjhMstn64tZ_2W-5JsGY4Hc5n9yBXArwl93lqt7_RN5w6Cf0h4QyQ5v-65YGjQR0_FDW2QvzqY368QQMicAtaSqzs8KJZgnYb9c7d0zgdAZHz"
    "u6qMQvRL5hajrn1n91CbOpbISD08qNLyrdkt-bFTWhAI4vMQFh6WeZu0fM4lFd2NcRwr3XPksINHaQ-G_xBniIqbw0Ls1jF44-csFCur-kEgU8a"
    "wapJzKnqDKgw",
    "e": "AQAB",
    "alg": "RS256",
    "kid": "2011-04-29",
}
RFC7638_THUMBPRINT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"


class ThumbprintTest(unittest.TestCase):
    def test_rfc7638_vector(self):
        self.assertEqual(jwks.thumbprint(RFC7638_JWK), RFC7638_THUMBPRINT)

    def test_rfc7638_digest_bytes(self):
        want = bytes([55, 54, 203, 177, 120, 124, 184, 48, 156, 119, 238, 140, 55, 5, 197, 225,
                      111, 251, 158, 133, 151, 21, 144, 31, 30, 76, 89, 177, 17, 130, 245, 123])
        self.assertEqual(jwks.b64url_decode(jwks.thumbprint(RFC7638_JWK)), want)

    def test_ignores_optional_members_and_order(self):
        a = make_jwk(7)
        b = {k: a[k] for k in reversed(list(a))}
        b["kid"] = "something-else"
        del b["alg"], b["use"]
        self.assertEqual(jwks.thumbprint(a), jwks.thumbprint(b))

    def test_differs_per_key(self):
        self.assertNotEqual(jwks.thumbprint(make_jwk(7)), jwks.thumbprint(make_jwk(8)))

    def test_kid_suffix_is_hex_prefix_of_thumbprint(self):
        jwk = make_jwk(7)
        self.assertEqual(jwks.kid_suffix(jwk), jwks.b64url_decode(jwks.thumbprint(jwk)).hex()[:10])
        self.assertRegex(jwks.kid_suffix(jwk), r"^[0-9a-f]{10}$")

    def test_missing_member(self):
        with self.assertRaises(jwks.JwksError):
            jwks.thumbprint({"kty": "EC", "crv": "P-256", "x": "AA"})


class ValidateTest(unittest.TestCase):
    def test_generator_is_on_curve(self):  # guards the test helper itself
        self.assertEqual((GY * GY - (GX ** 3 - 3 * GX + jwks._P256_B)) % P, 0)

    def test_valid(self):
        jwks.validate(make_jwk(12345))
        jwks.validate(make_jwk(2 ** 200 + 17, model="tp-100f"))

    def test_rejects_private_d(self):
        with self.assertRaisesRegex(jwks.JwksError, r"private key material \(d\)"):
            jwks.validate(make_jwk(5, d=coord(5)))

    def test_rejects_other_private_members(self):
        for m in ("p", "q", "dp", "dq", "qi", "k"):
            with self.subTest(m=m), self.assertRaisesRegex(jwks.JwksError, "private"):
                jwks.validate(make_jwk(5, **{m: "AQAB"}))

    def test_rejects_unknown_member(self):
        with self.assertRaisesRegex(jwks.JwksError, "unexpected"):
            jwks.validate(make_jwk(5, x5c=["MII"]))

    def test_rejects_wrong_params(self):
        for member, bad in (("kty", "RSA"), ("crv", "P-384"), ("alg", "RS256"), ("use", "enc")):
            with self.subTest(member=member), self.assertRaisesRegex(jwks.JwksError, member):
                jwks.validate({**make_jwk(5), member: bad})
        for member in ("kty", "crv", "alg", "use"):
            jwk = make_jwk(5)
            del jwk[member]
            with self.subTest(missing=member), self.assertRaises(jwks.JwksError):
                jwks.validate(jwk)

    def test_rejects_bad_coordinates(self):
        good = make_jwk(5)
        for bad in (good["x"][:-1], good["x"] + "A", good["x"][:-1] + "=", good["x"][:-1] + "+", 5):
            with self.subTest(bad=bad), self.assertRaises(jwks.JwksError):
                jwks.validate({**good, "x": bad})

    def test_rejects_point_not_on_curve(self):
        jwk = make_jwk(5)
        jwk["y"] = coord((int.from_bytes(jwks.b64url_decode(jwk["y"]), "big") + 1) % P)
        jwk["kid"] = "phone-8-" + jwks.kid_suffix(jwk)
        with self.assertRaisesRegex(jwks.JwksError, "not a point on P-256"):
            jwks.validate(jwk)

    def test_rejects_bad_kids(self):
        good = make_jwk(5)
        suffix = jwks.kid_suffix(good)
        for kid in (
            "Phone-" + suffix,            # uppercase
            "phone_8-" + suffix,          # underscore
            suffix,                       # no model part
            "-" + suffix,                 # empty model part
            "phone-8-0000000000",         # wrong suffix
            "phone-8",                    # no suffix
            "a" * 30 + "-" + suffix,      # 41 chars
            7,
        ):
            with self.subTest(kid=kid), self.assertRaisesRegex(jwks.JwksError, "kid"):
                jwks.validate({**good, "kid": kid})
        jwks.validate({**good, "kid": "a" * 29 + "-" + suffix})  # 40 chars is fine

    def test_rejects_non_object(self):
        with self.assertRaises(jwks.JwksError):
            jwks.validate(["kty", "EC"])


def key_set(*ks):
    return {"keys": [make_jwk(k) for k in ks]}


class SetTest(unittest.TestCase):
    def test_add(self):
        s = key_set(1, 2)
        new = make_jwk(3)
        out = jwks.add(s, new)
        self.assertEqual([k["kid"] for k in out["keys"]], [k["kid"] for k in s["keys"]] + [new["kid"]])
        self.assertEqual(len(s["keys"]), 2, "input set must not be changed")

    def test_add_to_empty(self):
        self.assertEqual(len(jwks.add({"keys": []}, make_jwk(1))["keys"]), 1)

    def test_add_refuses_duplicate_kid(self):
        s = key_set(1)
        with self.assertRaisesRegex(jwks.JwksError, "already enrolled"):
            jwks.add(s, make_jwk(1))

    def test_add_refuses_same_key_new_kid(self):
        s = key_set(1)
        renamed = make_jwk(1, model="other-phone")
        with self.assertRaisesRegex(jwks.JwksError, "already enrolled as"):
            jwks.add(s, renamed)

    def test_add_refuses_ninth_key(self):
        s = key_set(*range(1, 9))
        self.assertEqual(len(s["keys"]), 8)
        with self.assertRaisesRegex(jwks.JwksError, "maximum"):
            jwks.add(s, make_jwk(9))

    def test_add_refuses_private_key(self):
        with self.assertRaisesRegex(jwks.JwksError, "private"):
            jwks.add(key_set(1), make_jwk(2, d=coord(2)))

    def test_add_refuses_invalid_existing_set(self):
        bad = key_set(1)
        bad["keys"][0]["d"] = coord(1)
        with self.assertRaisesRegex(jwks.JwksError, "private"):
            jwks.add(bad, make_jwk(2))

    def test_remove(self):
        s = key_set(1, 2, 3)
        kid = s["keys"][1]["kid"]
        out = jwks.remove(s, kid)
        self.assertNotIn(kid, [k["kid"] for k in out["keys"]])
        self.assertEqual(len(out["keys"]), 2)
        self.assertEqual(len(s["keys"]), 3, "input set must not be changed")

    def test_remove_last_gives_empty_set(self):
        s = key_set(1)
        self.assertEqual(jwks.remove(s, s["keys"][0]["kid"]), {"keys": []})

    def test_remove_unknown(self):
        with self.assertRaisesRegex(jwks.JwksError, "not enrolled"):
            jwks.remove(key_set(1), "phone-8-0000000000")

    def test_validate_set(self):
        jwks.validate_set(key_set(*range(1, 9)))
        jwks.validate_set({"keys": []})
        with self.assertRaisesRegex(jwks.JwksError, "at most 8"):
            jwks.validate_set(key_set(*range(1, 10)))
        with self.assertRaisesRegex(jwks.JwksError, "twice"):
            jwks.validate_set({"keys": [make_jwk(1), make_jwk(1)]})
        with self.assertRaisesRegex(jwks.JwksError, "same key"):
            jwks.validate_set({"keys": [make_jwk(1), make_jwk(1, model="other")]})
        for bad in ({}, {"keys": {}}, {"keys": [], "extra": 1}, []):
            with self.subTest(bad=bad), self.assertRaises(jwks.JwksError):
                jwks.validate_set(bad)

    def test_diff(self):
        a, b, c = make_jwk(1), make_jwk(2), make_jwk(3)
        swapped = {**b, "x": c["x"], "y": c["y"]}  # same kid as b, different key
        d = jwks.diff({"keys": [a, b]}, {"keys": [swapped, c]})
        self.assertEqual(d, {"added": [c["kid"]], "removed": [a["kid"]], "changed": [b["kid"]]})
        self.assertEqual(jwks.diff({"keys": [a]}, {"keys": [a]}), {"added": [], "removed": [], "changed": []})


def make_enrol(scalar: int = 1, model: str = "TP-100F", target: str = "test", **extra) -> dict:
    enrol = {"version": 1, "target": target, "model": model, "securityLevel": "STRONGBOX",
             "appVersion": "0.3.0-test", "jwk": make_jwk(scalar, jwks.model_slug(model))}
    enrol.update(extra)
    return enrol


class EnrolFileTest(unittest.TestCase):
    def test_slug(self):
        self.assertEqual(jwks.model_slug("TP-100F"), "tp-100f")
        self.assertEqual(jwks.model_slug("Phone 8 Pro"), "phone-8-pro")
        self.assertEqual(jwks.model_slug("  --Generic g(60)__ "), "generic-g-60")
        self.assertEqual(jwks.model_slug("日本"), "phone")
        long = jwks.model_slug("x" * 28 + " yz")
        self.assertEqual(long, "x" * 28)  # cut at 29 chars, trailing "-" trimmed
        self.assertLessEqual(len(jwks.model_slug("a" * 100)), jwks.SLUG_MAX)

    def test_long_model_gives_valid_kid(self):
        e = make_enrol(model="A" * 64)
        jwks.read_enrol(e, "test")
        self.assertLessEqual(len(e["jwk"]["kid"]), 40)

    def test_valid(self):
        e = make_enrol()
        self.assertIs(jwks.read_enrol(e, "test"), e)
        jwks.read_enrol(make_enrol(target="debug"), "debug")
        jwks.read_enrol(make_enrol(securityLevel="SOFTWARE", model="laptop"), "test")

    def test_wrong_target(self):
        with self.assertRaisesRegex(jwks.JwksError, "made for 'live', not 'test'"):
            jwks.read_enrol(make_enrol(target="live"), "test")
        with self.assertRaisesRegex(jwks.JwksError, "target must be"):
            jwks.read_enrol(make_enrol(target="prod"), "prod")

    def test_members(self):
        e = make_enrol()
        del e["appVersion"]
        with self.assertRaisesRegex(jwks.JwksError, "missing appVersion"):
            jwks.read_enrol(e, "test")
        with self.assertRaisesRegex(jwks.JwksError, "unexpected serial"):
            jwks.read_enrol(make_enrol(serial="123"), "test")
        with self.assertRaisesRegex(jwks.JwksError, "JSON object"):
            jwks.read_enrol([], "test")

    def test_bad_values(self):
        for bad, msg in (({"version": 2}, "version 2"), ({"version": True}, "version True"),
                         ({"securityLevel": "strongbox"}, "securityLevel"),
                         ({"appVersion": ""}, "appVersion"), ({"appVersion": "1\x1b[2J"}, "appVersion"),
                         ({"model": 7}, "model"), ({"model": "x" * 65}, "model")):
            e = make_enrol()
            e.update(bad)
            with self.subTest(bad=bad), self.assertRaisesRegex(jwks.JwksError, msg):
                jwks.read_enrol(e, "test")

    def test_kid_must_match_model(self):
        e = make_enrol(model="Phone 8")
        e["model"] = "TP-100F"
        with self.assertRaisesRegex(jwks.JwksError, "expected 'tp-100f-"):
            jwks.read_enrol(e, "test")

    def test_private_key_refused(self):
        e = make_enrol()
        e["jwk"]["d"] = coord(1)
        with self.assertRaisesRegex(jwks.JwksError, "private"):
            jwks.read_enrol(e, "test")


class ParseAndCliTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)

    def write(self, name, obj):
        path = os.path.join(self.dir.name, name)
        with open(path, "w", encoding="utf-8") as f:
            f.write(obj if isinstance(obj, str) else json.dumps(obj))
        return path

    def run_cli(self, *argv):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = jwks.main(list(argv))
        return code, out.getvalue(), err.getvalue()

    def test_loads_rejects_duplicate_members(self):
        with self.assertRaisesRegex(jwks.JwksError, "duplicate member 'x'"):
            jwks.loads('{"x": "a", "x": "b"}')

    def test_loads_blank_is_empty_set(self):
        self.assertEqual(jwks.loads("  \n"), {"keys": []})

    def test_cli_validate(self):
        self.assertEqual(self.run_cli("validate", self.write("k.json", make_jwk(1)))[:2], (0, "ok\n"))
        self.assertEqual(self.run_cli("validate", self.write("s.json", key_set(1, 2)))[0], 0)
        code, _, err = self.run_cli("validate", self.write("p.json", make_jwk(1, d=coord(1))))
        self.assertEqual(code, 1)
        self.assertIn("private", err)

    def test_cli_add_remove_diff_thumbprint(self):
        old = self.write("old.json", key_set(1))
        new_key = make_jwk(2)
        code, out, _ = self.run_cli("add", old, self.write("k.json", new_key))
        self.assertEqual(code, 0)
        new = self.write("new.json", out)
        self.assertEqual(self.run_cli("diff", old, new)[1], f"+ {new_key['kid']}\n")
        code, out, _ = self.run_cli("remove", new, new_key["kid"])
        self.assertEqual((code, json.loads(out)), (0, key_set(1)))
        code, out, _ = self.run_cli("thumbprint", self.write("rfc.json", RFC7638_JWK))
        self.assertEqual(out.split()[0], RFC7638_THUMBPRINT)
        self.assertEqual(self.run_cli("add", self.write("empty.json", ""), self.write("k1.json", make_jwk(1)))[0], 0)

    def test_cli_list_slug_enrol_file(self):
        s = key_set(1, 2)
        code, out, _ = self.run_cli("list", self.write("s.json", s))
        self.assertEqual(code, 0)
        self.assertEqual(out.splitlines(), [f"{k['kid']}\t{jwks.thumbprint(k)}" for k in s["keys"]])
        self.assertEqual(self.run_cli("list", self.write("e.json", ""))[:2], (0, ""))
        self.assertEqual(self.run_cli("slug", "Phone 8")[1], "phone-8\n")

        e = make_enrol()
        jwk_out = os.path.join(self.dir.name, "out.json")
        code, out, _ = self.run_cli("enrol-file", self.write("enrol.json", e), "test", jwk_out)
        self.assertEqual(code, 0)
        self.assertEqual(out, "\t".join((e["jwk"]["kid"], "TP-100F", "STRONGBOX", "0.3.0-test",
                                         jwks.thumbprint(e["jwk"]))) + "\n")
        with open(jwk_out, encoding="utf-8") as f:
            self.assertEqual(json.load(f), e["jwk"])
        code, out, err = self.run_cli("enrol-file", self.write("enrol.json", e), "live", jwk_out + "2")
        self.assertEqual((code, out), (1, ""))
        self.assertIn("made for 'test'", err)
        self.assertFalse(os.path.exists(jwk_out + "2"))

    def test_cli_refusal_and_usage(self):
        s = self.write("s.json", key_set(*range(1, 9)))
        code, out, err = self.run_cli("add", s, self.write("k.json", make_jwk(9)))
        self.assertEqual((code, out), (1, ""))
        self.assertIn("maximum", err)
        self.assertEqual(self.run_cli()[0], 2)
        self.assertEqual(self.run_cli("add", s)[0], 2)


if __name__ == "__main__":
    unittest.main()
