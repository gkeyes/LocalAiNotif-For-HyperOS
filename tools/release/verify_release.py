#!/usr/bin/env python3
"""Strict, dependency-free checks for locally produced release APK metadata.

The caller is responsible for running ``aapt2 dump badging`` and
``apksigner verify -v --print-certs``.  This module deliberately parses only
those command outputs; it never reads a keystore, password, or GitHub secret.
"""

from __future__ import annotations

import argparse
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable


CANONICAL_PACKAGE = "io.github.internetbugs.localainotif"
UPSTREAM_CERT_SHA256 = (
    "89034f48bdf131455ede17c3608729367295d3533a73fa23181585143081cecc"
)


class VerificationError(ValueError):
    """Raised when release evidence does not match its declared identity."""


@dataclass(frozen=True)
class ManifestIdentity:
    package_name: str
    version_code: str
    version_name: str
    debuggable: bool


_SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
_SIGNER_SHA256_RE = re.compile(
    r"^Signer #(\d+) certificate SHA-256 digest:\s*([0-9a-fA-F:]+)\s*$",
    re.MULTILINE,
)
_SIGNER_DN_RE = re.compile(
    r"^Signer #(\d+) certificate DN:\s*(.+?)\s*$",
    re.MULTILINE,
)
_BAD_CERT_DN_RE = re.compile(
    r"(?:^|,)\s*CN\s*=\s*(?:Android Debug|Android Test|Debug|Test|Testkey)\s*(?:,|$)",
    re.IGNORECASE,
)


def normalize_sha256(
    value: str,
    label: str = "certificate SHA-256",
    *,
    allow_colons: bool = False,
) -> str:
    """Return a lowercase digest; configured identities must be plain 64-hex."""

    normalized = value.strip()
    if allow_colons:
        normalized = normalized.replace(":", "")
    if not _SHA256_RE.fullmatch(normalized):
        raise VerificationError(f"{label} must be exactly 64 hexadecimal characters")
    return normalized.lower()


def _single_attribute(line: str, name: str) -> str:
    matches = re.findall(rf"(?:^|\s){re.escape(name)}='([^']*)'", line)
    if len(matches) != 1 or not matches[0]:
        raise VerificationError(f"aapt2 badging must contain exactly one non-empty {name}")
    return matches[0]


def parse_badging(output: str) -> ManifestIdentity:
    package_lines = [line.strip() for line in output.splitlines() if line.startswith("package:")]
    if len(package_lines) != 1:
        raise VerificationError("aapt2 badging must contain exactly one package line")
    package_line = package_lines[0]
    return ManifestIdentity(
        package_name=_single_attribute(package_line, "name"),
        version_code=_single_attribute(package_line, "versionCode"),
        version_name=_single_attribute(package_line, "versionName"),
        debuggable=any(line.strip() == "application-debuggable" for line in output.splitlines()),
    )


def verify_manifest_identity(
    output: str,
    *,
    expected_package: str,
    expected_version_code: str,
    expected_version_name: str,
    expected_debuggable: bool,
) -> ManifestIdentity:
    identity = parse_badging(output)
    expected = ManifestIdentity(
        package_name=expected_package,
        version_code=str(expected_version_code),
        version_name=expected_version_name,
        debuggable=expected_debuggable,
    )
    if identity != expected:
        raise VerificationError(
            "APK manifest identity mismatch: "
            f"actual={identity!r}, expected={expected!r}"
        )
    return identity


def _single_signer_one_digest(output: str) -> str:
    signers = [
        (
            int(number),
            normalize_sha256(
                digest, f"Signer #{number} SHA-256", allow_colons=True
            ),
        )
        for number, digest in _SIGNER_SHA256_RE.findall(output)
    ]
    if len(signers) != 1 or signers[0][0] != 1:
        rendered = ", ".join(f"Signer #{number}" for number, _ in signers) or "none"
        raise VerificationError(
            "apksigner output must describe exactly one real signer, Signer #1; "
            f"found {rendered}"
        )
    return signers[0][1]


def _signer_one_dn(output: str) -> str:
    dns = [(int(number), dn.strip()) for number, dn in _SIGNER_DN_RE.findall(output)]
    signer_one_dns = [dn for number, dn in dns if number == 1]
    if len(signer_one_dns) != 1 or not signer_one_dns[0]:
        raise VerificationError("apksigner output must contain exactly one Signer #1 certificate DN")
    return signer_one_dns[0]


def verify_signer_identity(
    output: str,
    *,
    expected_sha256: str,
    forbidden_sha256: Iterable[str] = (),
    reject_development_certificate: bool = False,
    reject_upstream_identity: bool = False,
) -> str:
    expected = normalize_sha256(expected_sha256, "expected signer SHA-256")
    forbidden = {
        normalize_sha256(value, "forbidden signer SHA-256") for value in forbidden_sha256
    }
    if expected in forbidden:
        raise VerificationError("configured signer SHA-256 is explicitly forbidden")

    actual = _single_signer_one_digest(output)
    if actual != expected:
        raise VerificationError(
            f"Signer #1 SHA-256 mismatch: actual={actual}, expected={expected}"
        )
    if actual in forbidden:
        raise VerificationError("actual Signer #1 SHA-256 is explicitly forbidden")

    if reject_development_certificate or reject_upstream_identity:
        dn = _signer_one_dn(output)
        compact_dn = re.sub(r"\s+", " ", dn).strip()
        lower_dn = compact_dn.lower()
        if reject_development_certificate and (
            _BAD_CERT_DN_RE.search(compact_dn) or "android@android.com" in lower_dn
        ):
            raise VerificationError(
                "development/test certificate DN is not allowed for a fixed personal release"
            )
        if reject_upstream_identity and (
            re.search(r"(?:^|,)\s*cn\s*=\s*localainotif\s*(?:,|$)", lower_dn)
            and re.search(r"(?:^|,)\s*o\s*=\s*internetbugs\s*(?:,|$)", lower_dn)
        ):
            raise VerificationError(
                "upstream certificate identity must not be reused by a personal release"
            )
    return actual


def verify_release_outputs(
    *,
    badging_output: str,
    signer_output: str,
    expected_package: str,
    expected_version_code: str,
    expected_version_name: str,
    expected_debuggable: bool,
    expected_sha256: str,
    forbidden_sha256: Iterable[str] = (),
    reject_development_certificate: bool = False,
    reject_upstream_identity: bool = False,
) -> tuple[ManifestIdentity, str]:
    identity = verify_manifest_identity(
        badging_output,
        expected_package=expected_package,
        expected_version_code=expected_version_code,
        expected_version_name=expected_version_name,
        expected_debuggable=expected_debuggable,
    )
    digest = verify_signer_identity(
        signer_output,
        expected_sha256=expected_sha256,
        forbidden_sha256=forbidden_sha256,
        reject_development_certificate=reject_development_certificate,
        reject_upstream_identity=reject_upstream_identity,
    )
    return identity, digest


def _parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--badging-file", required=True, type=Path)
    parser.add_argument("--signer-output-file", required=True, type=Path)
    parser.add_argument("--expected-package", required=True)
    parser.add_argument("--expected-version-code", required=True)
    parser.add_argument("--expected-version-name", required=True)
    parser.add_argument("--debuggable", required=True, choices=("yes", "no"))
    parser.add_argument("--expected-cert-sha256", required=True)
    parser.add_argument("--forbid-cert-sha256", action="append", default=[])
    parser.add_argument("--reject-development-certificate", action="store_true")
    parser.add_argument(
        "--personal-signer",
        action="store_true",
        help=(
            "offline fork policy: reject the upstream certificate and Android "
            "development/test certificate identities"
        ),
    )
    return parser.parse_args()


def main() -> int:
    args = _parse_args()
    forbidden_sha256 = list(args.forbid_cert_sha256)
    reject_development_certificate = args.reject_development_certificate
    reject_upstream_identity = False
    if args.personal_signer:
        forbidden_sha256.append(UPSTREAM_CERT_SHA256)
        reject_development_certificate = True
        reject_upstream_identity = True
    identity, digest = verify_release_outputs(
        badging_output=args.badging_file.read_text(encoding="utf-8", errors="replace"),
        signer_output=args.signer_output_file.read_text(encoding="utf-8", errors="replace"),
        expected_package=args.expected_package,
        expected_version_code=args.expected_version_code,
        expected_version_name=args.expected_version_name,
        expected_debuggable=args.debuggable == "yes",
        expected_sha256=args.expected_cert_sha256,
        forbidden_sha256=forbidden_sha256,
        reject_development_certificate=reject_development_certificate,
        reject_upstream_identity=reject_upstream_identity,
    )
    kind = "debug" if identity.debuggable else "release"
    print(
        "Verified APK identity: "
        f"package={identity.package_name}, version={identity.version_name} "
        f"({identity.version_code}), mode={kind}, signer#1={digest}"
    )
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except VerificationError as error:
        raise SystemExit(f"ERROR: {error}")
