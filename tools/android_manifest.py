"""从已签名的 Next 管理器 APK 生成可部署的 android/ 目录。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request

APP = "cc.iccmc.epassnext.manager"
BASE = "https://epmanifest.iccmc.cc/android/"
LINKS = "https://epnext.iccmc.cc/.well-known/assetlinks.json"


def approved_certificate(cert, statements):
    for entry in statements:
        target = entry.get("target", {})
        if ("delegate_permission/common.handle_all_urls" in entry.get("relation", [])
                and target.get("namespace") == "android_app" and target.get("package_name") == APP
                and any(value.replace(":", "").lower() == cert for value in target.get("sha256_cert_fingerprints", []))):
            return True
    return False


def build(apk, tools, statements, changelog):
    verification = subprocess.check_output(
        [tools / "apksigner", "verify", "--print-certs", apk], text=True)
    cert, = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", verification, re.M)
    if not approved_certificate(cert, statements):
        raise ValueError("APK 签名证书与 Next 站点关联文件不一致")
    info = subprocess.check_output([tools / "aapt", "dump", "badging", apk], text=True)
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='(\d+\.\d+\.\d+)'", info, re.M)
    if not package or package[1] != APP or "application-debuggable" in info or "native-code: 'arm64-v8a'" not in info:
        raise ValueError("需要 Next 的 ARM64 非调试版安装包")
    name = f"ePass-Next-{package[3]}.apk"
    with apk.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return dict(applicationId=APP, available=True, versionCode=int(package[2]), versionName=package[3],
                apkUrl=BASE + name, bytes=apk.stat().st_size, sha256=digest,
                certificateSha256=cert, changelog=changelog)


def append_history(release, previous):
    if (previous["applicationId"] != APP or previous["certificateSha256"] != release["certificateSha256"]
            or not 0 < previous["versionCode"] < release["versionCode"]):
        raise ValueError("请使用同一签名且版本号更低的管理器清单")
    history = []
    boundary = release["versionCode"]
    for old in [previous, *previous.get("history", [])]:
        if not 0 < old["versionCode"] < boundary or not re.fullmatch(r"\d+\.\d+\.\d+", old["versionName"]):
            raise ValueError("管理器历史版本无效")
        boundary = old["versionCode"]
        if old.get("changelog"):
            history.append({k: old[k] for k in ("versionCode", "versionName", "changelog")})
    release["history"] = history


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("output", type=Path)
    notes = parser.add_mutually_exclusive_group(required=True)
    notes.add_argument("--changelog")
    notes.add_argument("--changelog-file", type=Path)
    parser.add_argument("--previous", type=Path, help="上一版 Android 清单，用于保留更新日志")
    parser.add_argument("--build-tools", type=Path,
                        default=Path(os.environ.get("ANDROID_HOME", "")) / "build-tools/36.1.0")
    parser.add_argument("--assetlinks", type=Path, help="离线时使用已核实的站点关联文件")
    args = parser.parse_args()
    if args.assetlinks:
        statements = json.loads(args.assetlinks.read_text())
    else:
        with urllib.request.urlopen(LINKS, timeout=15) as response:
            statements = json.load(response)
    text = (args.changelog_file.read_text(encoding="utf-8-sig") if args.changelog_file else args.changelog).strip()
    if not text or len(text) > 4096:
        parser.error("更新日志应为 1 到 4096 个字符")
    release = build(args.apk, args.build_tools, statements, text)
    if args.previous:
        append_history(release, json.loads(args.previous.read_bytes()))
    dest = args.output / "android"
    dest.mkdir(parents=True, exist_ok=True)
    target = dest / release["apkUrl"].split("/")[-1]
    if target.exists() and hashlib.sha256(target.read_bytes()).hexdigest() != release["sha256"]:
        raise ValueError("同一版本已存在其他内容，请提升版本号")
    if not target.exists():
        shutil.copyfile(args.apk, target)
    if hashlib.sha256(target.read_bytes()).hexdigest() != release["sha256"]:
        raise ValueError("复制后 APK 摘要不一致")
    manifest = dest / "manifest.json"
    temp = manifest.with_suffix(".tmp")
    temp.write_text(json.dumps(release, ensure_ascii=False, indent=2) + "\n")
    temp.replace(manifest)
    print(manifest)


if __name__ == "__main__":
    main()
