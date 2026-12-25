#!/usr/bin/env python3
"""Hand the release key on this computer to this repository's GitHub Actions secrets.

Run once, by the owner of the key, in the checkout that builds the signed releases:

    python3 tools/register-release-key.py

It reads the signing settings this project already uses, checks that the key is the one the
published releases were signed with, and stores four encrypted secrets with the GitHub CLI
(`gh auth login` first). It prints the names of the secrets and never a value, and it writes
nothing to disk. `--check` stops before anything is stored.

Whoever can push to this repository can then use the key through a workflow, so keep write
access to people you trust.
"""

import base64
import hashlib
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def fail(message):
    sys.exit("error: " + message)


def settings_file(path):
    """The public release.env: NAME="value" lines."""
    lines = path.read_text(encoding="utf-8").splitlines()
    pairs = (line.split("=", 1) for line in lines if "=" in line and not line.startswith("#"))
    return {name: value.strip('"') for name, value in pairs}


def properties_file(path):
    """A Java properties file, read the way Gradle reads it: a backslash escapes."""
    values = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.lstrip()
            if line and line[0] not in "#!" and "=" in line:
                name, value = line.split("=", 1)
                values[name.strip()] = re.sub(r"\\(.)", r"\1", value.lstrip())
    return values


def keytool(arguments, secrets):
    environment = dict(os.environ, **secrets)
    try:
        result = subprocess.run(["keytool", *arguments], env=environment, capture_output=True)
    except FileNotFoundError:
        fail("keytool was not found. It comes with the JDK.")
    return result.stdout if result.returncode == 0 else None


def main():
    config = settings_file(ROOT / "release.env")
    prefix = config["SECRET_PREFIX"]
    properties = ROOT / config["SIGNING_PROPERTIES"]
    local = properties_file(properties)

    def setting(property_name, *names):
        for name in names:
            if os.environ.get(name, "").strip():
                return os.environ[name]
        for name in (property_name, *names):
            if local.get(name):
                return local[name]
        fail(f"{property_name} is missing. Put it in {config['SIGNING_PROPERTIES']} or set {names[0]}.")

    store = setting("storeFile", f"{prefix}_KEYSTORE_FILE", f"{prefix}_KEYSTORE")
    store_password = setting("storePassword", f"{prefix}_KEYSTORE_PASSWORD")
    alias = setting("keyAlias", f"{prefix}_KEY_ALIAS")
    key_password = setting("keyPassword", f"{prefix}_KEY_PASSWORD")

    candidates = [Path(store).expanduser()]
    if not candidates[0].is_absolute():
        candidates = [base / store for base in (ROOT, ROOT / "android", ROOT / "app", properties.parent)]
    keystore = next((path for path in candidates if path.is_file()), None)
    if keystore is None:
        fail("the keystore file that the signing settings name is not on this computer.")

    secrets = {"RELEASE_STORE_PASS": store_password, "RELEASE_KEY_PASS": key_password}
    opened = ["-keystore", str(keystore), "-alias", alias, "-storepass:env", "RELEASE_STORE_PASS"]
    certificate = keytool(["-exportcert", *opened], secrets)
    if not certificate:
        fail("the keystore did not open with this password and alias.")
    if hashlib.sha256(certificate).hexdigest() != config["SIGNER_SHA256"]:
        fail("this is not the key the published releases were signed with. Nothing was stored.")
    if keytool(["-certreq", *opened, "-keypass:env", "RELEASE_KEY_PASS"], secrets) is None:
        fail("the key password does not open the key.")
    print("The key matches the published releases.")
    if "--check" in sys.argv[1:]:
        return

    values = {
        f"{prefix}_KEYSTORE_BASE64": base64.b64encode(keystore.read_bytes()).decode("ascii"),
        f"{prefix}_KEYSTORE_PASSWORD": store_password,
        f"{prefix}_KEY_ALIAS": alias,
        f"{prefix}_KEY_PASSWORD": key_password,
    }
    for name, value in values.items():
        try:
            result = subprocess.run(
                ["gh", "secret", "set", name, "--repo", config["REPOSITORY"]], input=value.encode("utf-8")
            )
        except FileNotFoundError:
            fail("the GitHub CLI (gh) was not found.")
        if result.returncode != 0:
            fail(f"GitHub did not take {name}. Run `gh auth login` as the owner and try again.")
    print("Stored:", ", ".join(values))
    print(f"Next: https://github.com/{config['REPOSITORY']}/actions/workflows/release.yml -> Run workflow")


if __name__ == "__main__":
    main()
