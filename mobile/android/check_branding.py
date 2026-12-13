#!/usr/bin/env python3
"""Verify cross-platform display names and upgrade-compatible identities."""
import json
from pathlib import Path

root=Path(__file__).resolve().parents[2]
read=lambda p:(root/p).read_text(encoding="utf-8")
android=json.loads(read("src-tauri/tauri.android.conf.json"))
windows=json.loads(read("src-tauri/tauri.conf.json"))
assert android["productName"]=="Codex Credits"
assert android["identifier"]=="com.christorng.androidcodextools"
assert windows["identifier"]=="com.christorng.codexcredits"
assert windows["productName"]=="CodexCredits"
version=json.loads(read("package.json"))["version"]
major,minor,patch=map(int,version.split("."))
assert android["version"]==windows["version"]==version
assert android["bundle"]["android"]["versionCode"]==major*1000000+minor*1000+patch
assert f'version = "{version}"' in read("src-tauri/Cargo.toml")
assert windows["app"]["windows"][0]["title"]=="Codex Credits"
assert windows["bundle"]["windows"]["nsis"]["installerHooks"]=="nsis/install-hooks.nsh"
assert windows["bundle"]["windows"]["nsis"]["installerIcon"]=="icons/icon.ico"
assert windows["bundle"]["windows"]["nsis"]["uninstallerIcon"]=="icons/icon.ico"
assert windows["bundle"]["windows"]["nsis"]["template"]=="nsis/installer.nsi"
assert 'StrCpy $UpdateMode 1' in read("src-tauri/nsis/installer.nsi")
hooks=read("src-tauri/nsis/install-hooks.nsh")
assert 'WriteRegStr SHCTX "${UNINSTKEY}" "DisplayName" "Codex Credits"' in hooks
assert "Codex Credits.lnk" in hooks
assert "<h1>Codex Credits</h1>" in read("src/main.ts")
assert "<title>Codex Credits</title>" in read("index.html")
for path in ("src/main.ts","src-tauri/src/lib.rs","mobile/android/UsageHistory.java"):
    assert "Codex Tools" not in read(path), f"Old visible name: {path}"
assert 'app.set(A("label"),"Codex Credits")' in read("mobile/android/prepare.py")
print("Shared branding and application identities OK")
