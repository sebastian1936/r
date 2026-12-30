#!/usr/bin/env python3
"""构建期同步版本号：把仓库内硬编码的版本替换为 CI 解析出的官方最新版本。

仅在 CI runner 的工作区生效，不提交回仓库：
- Cargo.toml / libs/portable/Cargo.toml：Rust crate 版本（exe --version、MSI ProductVersion）
- flutter/pubspec.yaml：Flutter / Android 版本（Windows 文件版本、Android versionName/versionCode）
- res/rpm*.spec：RPM 包元数据版本及产物文件名
"""
import re
import sys
from pathlib import Path


def patch_file(path: str, pattern: str, replacement: str) -> None:
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    new_text, count = re.subn(pattern, replacement, text, count=1, flags=re.MULTILINE)
    if count != 1:
        raise SystemExit(f"failed to patch version in {path}")
    p.write_text(new_text, encoding="utf-8")
    print(f"{path}: {replacement.strip()}")


def main() -> None:
    if len(sys.argv) != 3:
        raise SystemExit(
            "usage: apply_dynamic_version.py <version> <android_build_number>"
        )
    version, build_number = sys.argv[1].strip(), sys.argv[2].strip()
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise SystemExit(f"invalid version: {version!r}")
    if not re.fullmatch(r"[1-9]\d*", build_number):
        raise SystemExit(f"invalid build number: {build_number!r}")

    patch_file("Cargo.toml", r'^version\s*=\s*"[^"]+"', f'version = "{version}"')
    patch_file(
        "libs/portable/Cargo.toml",
        r'^version\s*=\s*"[^"]+"',
        f'version = "{version}"',
    )
    patch_file(
        "flutter/pubspec.yaml",
        r"^version:\s*\S+",
        f"version: {version}+{build_number}",
    )
    for spec in (
        "res/rpm-flutter.spec",
        "res/rpm-flutter-suse.spec",
        "res/rpm.spec",
        "res/rpm-suse.spec",
    ):
        patch_file(spec, r"^Version:\s*\S+", f"Version:    {version}")


if __name__ == "__main__":
    main()
