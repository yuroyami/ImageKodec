#!/usr/bin/env python3
"""Link the Apple frameworks and XCFrameworks from the klibs that `./kotlin build` writes.

The Kotlin Toolchain compiles a library to klibs but links no Apple framework. This script runs the
toolchain's own Kotlin/Native compiler on those klibs, as the Kotlin Gradle plugin does:

  debug frameworks   <module>/build/bin/<platform>/debugFramework/<Name>.framework
  release frameworks <module>/build/bin/<platform>/releaseFramework/<Name>.framework
  XCFrameworks       <module>/build/XCFrameworks/<debug|release>/<Name>.xcframework

Run `./kotlin build -p <platform> ...` first, for every platform you link.
The script finds the repo root from its own path, one level up.
"""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
CACHE = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")

# Framework name -> module, the platforms it links for, and the libraries whose API it re-exports to
# Swift. An export entry is a module name, or "group:artifact" without the platform suffix.
FRAMEWORKS = {
    "ImageKodec": {"module": "imagekodec", "platforms": ["iosArm64", "iosSimulatorArm64", "iosX64"], "export": []},
    "ImageKodecCompose": {"module": "imagekodec-compose", "platforms": ["iosArm64", "iosSimulatorArm64"], "export": []},
    "ImageKodecCoil": {"module": "imagekodec-coil", "platforms": ["iosArm64", "iosSimulatorArm64"], "export": []},
    # An app cannot share Kotlin state across two frameworks, so the HEIC framework carries the core
    # and its registry with it, and an app links this framework instead of ImageKodec.
    "ImageKodecHeic": {"module": "imagekodec-heic", "platforms": ["iosArm64", "iosSimulatorArm64", "iosX64"], "export": ["imagekodec"]},
}
# The file that holds settings.kotlin.version.
KOTLIN_VERSION_FILE = "library.module-template.yaml"
# Toolchain platform -> Kotlin/Native target, and the XCFramework slice that lipo merges it into.
PLATFORMS = {
    "iosArm64": ("ios_arm64", "ios"),
    "iosSimulatorArm64": ("ios_simulator_arm64", "ios-simulator"),
    "iosX64": ("ios_x64", "ios-simulator"),
    "macosArm64": ("macos_arm64", "macos"),
    "tvosArm64": ("tvos_arm64", "tvos"),
    "tvosSimulatorArm64": ("tvos_simulator_arm64", "tvos-simulator"),
    "watchosArm64": ("watchos_arm64", "watchos"),
    "watchosDeviceArm64": ("watchos_device_arm64", "watchos"),
    "watchosSimulatorArm64": ("watchos_simulator_arm64", "watchos-simulator"),
}


def run(*args, capture=False):
    print("Running " + " ".join(str(a) for a in args[:4]) + (" ..." if len(args) > 4 else ""), flush=True)
    return subprocess.run([str(a) for a in args], cwd=ROOT, check=True, text=True,
                          stdout=subprocess.PIPE if capture else None).stdout


def kotlin_version():
    text = (ROOT / KOTLIN_VERSION_FILE).read_text()
    return re.search(r"(?m)^\s+version:\s*([0-9][^\s#]*)\s*(?:#.*)?$", text.split("kotlin:", 1)[1]).group(1)


def konanc(version):
    found = sorted(d for d in (CACHE / "extract.cache").glob(f"*kotlin-native-prebuilt-{version}-macos-*") if d.is_dir())
    if not found:
        raise RuntimeError(f"No Kotlin/Native {version} in {CACHE}/extract.cache. Run `./kotlin build -p iosArm64` first.")
    return found[-1] / "bin/konanc"


def module_klib(module, platform):
    task = platform[0].upper() + platform[1:]
    klib = ROOT / f"build/tasks/_{module}_compile{task}Debug/{module}.klib"
    if not klib.exists():
        raise RuntimeError(f"No klib at {klib}. Run `./kotlin build -p {platform}` first.")
    return klib


def dependency_klibs(module, platform):
    """Klibs of the module's dependencies on one platform, as `./kotlin show dependencies` resolves them."""
    tree = run("./kotlin", "show", "dependencies", "-m", module, "-p", platform, capture=True)
    # Keyed with the group: androidx and org.jetbrains.compose both have a runtime-saveable, and both are needed.
    klibs = {}
    for name in re.findall(r"─── Module (\S+)", tree):
        if name != module:
            klibs[name] = module_klib(name, platform)
    suffix = platform.lower()
    # "a -> b" means the build resolved version b. A folder can hold cinterop klibs next to the main one.
    pattern = rf"([\w.\-]+):([\w.\-]+)-{suffix}:([\w.\-]+)(?: -> ([\w.\-]+))?"
    for group, artifact, declared, resolved in re.findall(pattern, tree):
        version = resolved or declared
        jar_dir = CACHE / ".m2.cache" / group.replace(".", "/") / f"{artifact}-{suffix}" / version
        files = sorted(jar_dir.glob("*.klib"))
        if not files:
            raise RuntimeError(f"No klib for {group}:{artifact}-{suffix}:{version} in {jar_dir}")
        for klib in files:
            name = klib.name.removesuffix(".klib").removeprefix(f"{artifact}-{suffix}-{version}")
            klibs[f"{group}:{artifact}{name}"] = klib
    # A Kotlin Archive (KAR) is one artifact for all platforms, so its name has no platform suffix.
    # The toolchain unpacks the klib of each platform into a folder of its own.
    for group, artifact, declared, resolved in re.findall(r"(?m)([\w.\-]+):([\w.\-]+):([\w.\-]+)(?: -> ([\w.\-]+))?(?=$|[ ,])", tree):
        version = resolved or declared
        if not any((CACHE / ".m2.cache" / group.replace(".", "/") / artifact / version).glob("*.kar*")):
            continue
        files = sorted((CACHE / "kotlin/kotlinArchives" / group / artifact / version).glob(f"*/*/{platform}/*.klib"),
                       key=lambda f: f.stat().st_mtime)
        if not files:
            raise RuntimeError(f"No {platform} klib for {group}:{artifact}:{version}. Run `./kotlin build -p {platform}` first.")
        for klib in files:
            name = klib.name.removesuffix(".klib").removeprefix(f"{artifact}-{version}-{platform}")
            klibs[f"{group}:{artifact}{name}"] = klib
    return klibs


def link(name, spec, platform, build_type, compiler):
    module = spec["module"]
    target, _ = PLATFORMS[platform]
    out_dir = ROOT / f"{module}/build/bin/{platform}/{build_type}Framework"
    shutil.rmtree(out_dir / f"{name}.framework", ignore_errors=True)
    out_dir.mkdir(parents=True, exist_ok=True)
    deps = dependency_klibs(module, platform)
    missing = [e for e in spec["export"] if e not in deps]
    if missing:
        raise RuntimeError(f"{name} exports {missing}, which {module} does not depend on for {platform}")
    args = [compiler, "-produce", "framework", "-target", target, "-o", out_dir / name,
            f"-Xinclude={module_klib(module, platform)}", "-Xexport-kdoc",
            # By default a missing library links without a word, and the app crashes when it calls it.
            "-Xpartial-linkage-loglevel=error"]
    for library in deps.values():
        args += ["-library", library]
    args += [f"-Xexport-library={deps[e]}" for e in spec["export"]]
    args += ["-g"] if build_type == "debug" else ["-opt"]
    run(*args)
    return out_dir / f"{name}.framework"


def fat_framework(frameworks, destination):
    """Merges the frameworks of one slice, such as iosSimulatorArm64 and iosX64, with lipo."""
    first = frameworks[0]
    shutil.rmtree(destination, ignore_errors=True)
    shutil.copytree(first, destination, symlinks=True)
    if len(frameworks) == 1:
        return destination
    binary = first.name.removesuffix(".framework")
    headers = {(f / "Headers" / f"{binary}.h").read_text() for f in frameworks}
    if len(headers) != 1:
        raise RuntimeError(f"The {binary} headers differ between {[f.parent.parent.name for f in frameworks]}")
    # macOS frameworks keep the binary under Versions/A; the others keep it at the root.
    relative = Path(os.path.relpath(os.path.realpath(first / binary), first))
    run("lipo", "-create", *[f / relative for f in frameworks], "-output", destination / relative)
    return destination


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--platforms", default=",".join(PLATFORMS), help="comma-separated toolchain platforms")
    parser.add_argument("--frameworks", default=",".join(FRAMEWORKS), help="comma-separated framework names")
    parser.add_argument("--build-type", choices=("debug", "release"), default="release")
    parser.add_argument("--no-xcframework", action="store_true", help="only link the per-platform frameworks")
    args = parser.parse_args()
    platforms = [p for p in args.platforms.split(",") if p]
    compiler = konanc(kotlin_version())
    for name in [f for f in args.frameworks.split(",") if f]:
        spec = FRAMEWORKS[name]
        linked = {p: link(name, spec, p, args.build_type, compiler) for p in platforms if p in spec["platforms"]}
        if not linked:
            continue
        if args.no_xcframework:
            continue
        slices = {}
        for platform, framework in linked.items():
            slices.setdefault(PLATFORMS[platform][1], []).append(framework)
        work = ROOT / f"{spec['module']}/build/XCFrameworks/{args.build_type}/slices"
        shutil.rmtree(work, ignore_errors=True)
        merged = [fat_framework(fs, work / slice_name / f"{name}.framework") for slice_name, fs in slices.items()]
        output = ROOT / f"{spec['module']}/build/XCFrameworks/{args.build_type}/{name}.xcframework"
        shutil.rmtree(output, ignore_errors=True)
        command = ["xcodebuild", "-create-xcframework"]
        for framework in merged:
            command += ["-framework", framework]
        run(*command, "-output", output)
        shutil.rmtree(work)
        print(f"Wrote {output.relative_to(ROOT)}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
