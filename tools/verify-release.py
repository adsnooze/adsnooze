"""Verify one flat GitHub release in a private staging directory, using only public keys."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def unique(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "Duplicate JSON key")
    return result


def integer(value, maximum=2**31 - 1):
    require(type(value) is int and 0 < value <= maximum, "Invalid release integer")
    return str(value)


def asset(name, entry, limit):
    url = f"https://releases.adsnooze.tv/{tag}/{name}"
    require(entry["url"] == url, f"Wrong URL for {name}")
    size = integer(entry["size_bytes"], limit)
    path = Path(name)
    require(path.is_file() and not path.is_symlink() and path.stat().st_size == int(size),
            f"Wrong size for {name}")
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(65536), b""):
            digest.update(block)
    require(digest.hexdigest() == entry["sha256"], f"SHA-256 mismatch for {name}")
    return [url, digest.hexdigest(), size]


def output(*command, data=None):
    return subprocess.check_output(command, input=data)


def verify():
    manifest = Path("latest.json")
    require(manifest.stat().st_size <= 65536, "Oversized manifest")
    release = json.loads(manifest.read_text("utf-8"), object_pairs_hook=unique)
    require(set(release) == {"apk", "models", "signature"}, "Unexpected release fields")
    apk, models = release["apk"], release["models"]
    name, code, sdk = apk["version_name"], integer(apk["version_code"]), integer(apk["min_sdk"])
    require(name == tag[1:] and len(name) <= 64, "Tag and APK version differ")
    notes = apk["release_notes"]
    require(len(notes.encode("utf-16-le")) <= 16384, "Release notes too long")
    version = models["version"]
    require(re.fullmatch(r"[0-9]{1,9}(\.[0-9]{1,9}){0,3}", version), "Invalid model version")
    files = ("detector.properties", "aeff_v21_i8.aeff")
    require(set(models["files"]) == set(files), "Unexpected model files")

    # UpdateManifest.signingBytes(), including the final LF and UTF-8 notes.
    fields = ["AdSnooze release v1", name, code, sdk]
    fields += asset("adsnooze.apk", apk, 64 << 20)
    fields += [base64.b64encode(notes.encode()).decode(), version,
               integer(models["min_app_version_code"], int(code))]
    for filename, limit in zip(files, (65536, 32 << 20)):
        fields.append(filename)
        fields += asset(filename, models["files"][filename], limit)
    payload = ("\n".join(fields) + "\n").encode()
    signature = base64.b64decode(release["signature"], validate=True)
    require(base64.b64encode(signature).decode() == release["signature"], "Bad signature encoding")

    certs_raw = output("apksigner", "verify", "--print-certs-pem", "adsnooze.apk")
    pem_blocks = re.findall(b"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", certs_raw, re.S)
    unique_pems = list(dict.fromkeys(pem_blocks))
    require(len(unique_pems) == 1, "Expected a single signer")
    certs = unique_pems[0] + b"\n"
    der = output("openssl", "x509", "-outform", "DER", data=certs)
    fingerprint = hashlib.sha256(der).hexdigest()
    pin = os.environ.get("RELEASE_CERT_SHA256")
    if pin is not None:
        require(pin.replace(":", "").lower() == fingerprint, "Unexpected APK signing certificate")
    key = output("openssl", "x509", "-pubkey", "-noout", data=certs)
    Path("public.pem").write_bytes(key)
    Path("signature.bin").write_bytes(signature)
    subprocess.run(["openssl", "rsa", "-pubin", "-in", "public.pem", "-noout"], check=True)
    subprocess.run(["openssl", "dgst", "-sha256", "-verify", "public.pem",
                    "-signature", "signature.bin"], input=payload, check=True)

    badge = output("aapt2", "dump", "badging", "adsnooze.apk").decode()
    require(badge.startswith(f"package: name='tv.adsnooze.app' versionCode='{code}' versionName='{name}'")
            and re.search(rf"^(minSdkVersion|sdkVersion):'{sdk}'$", badge, re.M),
            "APK metadata mismatch")
    props = Path(files[0]).read_text("latin1").splitlines()
    require(f"model_version={version}" in props and "engine=apex-eff-v2.1" in props
            and f"models={files[1]}" in props, "Model metadata mismatch")
    print(f"Verified {tag}, code {code}, models {version}, signer SHA-256 {fingerprint}")


if __name__ == "__main__":
    directory, tag = sys.argv[1:]
    os.chdir(directory)
    try:
        verify()
    except (KeyError, TypeError, ValueError, AttributeError, OSError, subprocess.CalledProcessError) as exc:
        raise SystemExit(f"Release verification failed ({type(exc).__name__})") from exc
