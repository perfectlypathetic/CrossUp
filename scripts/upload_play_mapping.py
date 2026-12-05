#!/usr/bin/env python3
"""Validates and optionally uploads R8/ProGuard deobfuscation mapping files to Google Play Developer API."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any


PLAY_SCOPE = "https://www.googleapis.com/auth/androidpublisher"
PLAY_API_BASE = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def build_mapping_upload_url(package_name: str, edit_id: str, version_code: int) -> str:
    return (
        f"https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications/"
        f"{package_name}/edits/{edit_id}/apks/{version_code}/deobfuscationFiles/proguard"
        f"?uploadType=media"
    )


def obtain_access_token(sa_info: dict[str, Any]) -> str:
    """Obtains an OAuth2 access token from a service-account JSON using google-auth or PyJWT if installed."""
    try:
        from google.oauth2 import service_account  # type: ignore
        from google.auth.transport.requests import Request  # type: ignore

        creds = service_account.Credentials.from_service_account_info(sa_info, scopes=[PLAY_SCOPE])
        creds.refresh(Request())
        if not creds.token:
            raise RuntimeError("Service account token refresh returned empty token.")
        return str(creds.token)
    except ImportError as exc:
        raise RuntimeError(
            "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON ayarli ancak google-auth paketi kurulu degil ('pip install google-auth')."
        ) from exc


def api_json(url: str, token: str, method: str = "POST", body: bytes | None = None) -> dict[str, Any]:
    req = urllib.request.Request(
        url,
        data=body if body is not None else b"{}",
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
        },
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        raw = resp.read().decode("utf-8")
        return json.loads(raw) if raw.strip() else {}


def upload_mapping_to_play(
    package_name: str,
    version_code: int,
    mapping_path: Path,
    sa_json_raw: str,
) -> dict[str, Any]:
    sa_info = json.loads(sa_json_raw)
    token = obtain_access_token(sa_info)
    edit = api_json(f"{PLAY_API_BASE}/{package_name}/edits", token, method="POST", body=b"{}")
    edit_id = edit["id"]

    upload_url = build_mapping_upload_url(package_name, edit_id, version_code)
    data = mapping_path.read_bytes()
    req = urllib.request.Request(
        upload_url,
        data=data,
        method="POST",
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/octet-stream",
        },
    )
    with urllib.request.urlopen(req, timeout=60) as resp:
        upload_resp = json.loads(resp.read().decode("utf-8"))

    commit = api_json(f"{PLAY_API_BASE}/{package_name}/edits/{edit_id}:commit", token, method="POST", body=b"")
    return {"editId": edit_id, "upload": upload_resp, "commit": commit}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Validate and optionally upload R8 mapping.txt to Google Play.")
    ap.add_argument("--package", required=True, help="Android applicationId")
    ap.add_argument("--version-code", type=int, required=True, help="APK versionCode")
    ap.add_argument("--mapping", type=Path, required=True, help="Path to mapping.txt")
    ap.add_argument(
        "--allow-skip-unconfigured",
        action="store_true",
        help="Exit 0 with notice when GOOGLE_PLAY_SERVICE_ACCOUNT_JSON is unset.",
    )
    args = ap.parse_args(argv)

    if not args.mapping.is_file() or args.mapping.stat().st_size == 0:
        print(f"::error::R8 mapping file missing or empty: {args.mapping}", file=sys.stderr)
        return 1

    digest = sha256_file(args.mapping)
    size_kb = max(1, args.mapping.stat().st_size // 1024)
    print(f"R8 mapping verified: {args.mapping} ({size_kb} KB, sha256={digest})")

    sa_raw = os.environ.get("GOOGLE_PLAY_SERVICE_ACCOUNT_JSON", "").strip()
    if not sa_raw:
        msg = "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON not configured; skipping Google Play upload."
        if args.allow_skip_unconfigured:
            print(msg)
            return 0
        print(f"::error::{msg}", file=sys.stderr)
        return 1

    try:
        res = upload_mapping_to_play(args.package, args.version_code, args.mapping, sa_raw)
        print(f"Google Play R8 mapping uploaded successfully (editId={res['editId']}).")
        return 0
    except (urllib.error.URLError, RuntimeError, KeyError, json.JSONDecodeError) as exc:
        print(f"::error::Play mapping upload failed: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
