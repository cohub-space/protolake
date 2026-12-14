#!/usr/bin/env python3
# GENERATED FILE — DO NOT EDIT. This file is overwritten on every protolake build.
"""Creates Python wheels for proto bundles"""

import argparse
import base64
import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

# Run from protolake's templates/, bytecode beside the helper would read as a template.
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from api_spec_files_generated import api_spec_files  # noqa: E402

# Where the wheel carries the bundle's API specs: its .dist-info directory,
# which importlib.metadata reads without the specs being an importable module.
API_SPECS_DIR = "api-specs"

BDIST_WHEEL_PROVIDER = "a bdist_wheel provider (setuptools.command.bdist_wheel or wheel)"

# A pip lookup can change setuptools' distutils finder for the rest of the
# process. Ask a fresh interpreter about each module, with pip's cwd and env.
TOOLCHAIN_PROBE = """
import importlib.util, json, os, sys

name = sys.argv[1]
try:
    present = importlib.util.find_spec(name) is not None
except ImportError:  # its parent package is missing
    present = False

report = {"modules": {name: present}}
if name == "setuptools":
    details = None
    if present:
        import setuptools
        details = [getattr(setuptools, "__version__", "unknown"), os.path.dirname(setuptools.__file__)]
    report["setuptools"] = details
print(json.dumps(report))
"""


def read_toolchain_report(name, cwd, timeout):
    """Return the module's presence and, for setuptools, its version and location."""
    def refuse(reason):
        print(f"Error: cannot check {sys.executable} for pip, setuptools and {BDIST_WHEEL_PROVIDER}: {reason}. "
              "Repair the Python toolchain so the check can report its installed modules, then rerun the build.",
              file=sys.stderr)
        sys.exit(1)

    try:
        # A script on stdin has a __file__ for older setuptools' pip stack inspection.
        probe = subprocess.run([sys.executable, "-", name], input=TOOLCHAIN_PROBE.encode(), cwd=cwd,
                               capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired as e:
        output = e.stdout or e.stderr
        refuse("the check timed out after 60 seconds and "
               + (f"printed {output!a}" if output else "printed nothing"))
    except (OSError, subprocess.SubprocessError) as e:
        reason = str(e)
        refuse(f"could not run the check ({reason!a})")

    if probe.returncode != 0:
        output = b"\n".join(part.rstrip(b"\r\n") for part in (probe.stdout, probe.stderr) if part)
        refuse(f"the check exited {probe.returncode} and "
               + (f"printed {output!a}" if output else "printed nothing"))
    if not probe.stdout:
        refuse("the check printed nothing on stdout" + (f" (stderr: {probe.stderr!a})" if probe.stderr else ""))
    lines = probe.stdout.split(b"\n")
    line = lines[-1] if lines[-1] else lines[-2]
    try:
        report = json.loads(line.decode("utf-8"))
        present = report["modules"][name]
        if not isinstance(present, bool):
            raise ValueError(f"modules.{name} must be a boolean")
        if name != "setuptools":
            return present, None
        details = report["setuptools"]
        if present:
            if not (isinstance(details, list) and len(details) == 2
                    and all(isinstance(value, str) and value for value in details)):
                raise ValueError("setuptools must give its version and location")
        elif details is not None:
            raise ValueError("setuptools must be null when the module is missing")
        return present, details
    except (ValueError, KeyError, TypeError, RecursionError) as e:
        reason = str(e)
        refuse(f"the check printed {line!a} ({reason!a})")


def check_offline_toolchain(cwd):
    """Exits 1 unless this interpreter has what pip needs to build the wheel offline.

    pip runs with --no-build-isolation and --no-index, so pip, setuptools and
    a bdist_wheel provider (setuptools' own, from 70.1, or the wheel package)
    must already be installed. Prints the setuptools the wheel builds with.
    """
    from time import monotonic
    deadline = monotonic() + 60

    def probe(name):
        return read_toolchain_report(name, cwd, max(0, deadline - monotonic()))

    pip, _ = probe("pip")
    setuptools, details = probe("setuptools")
    bdist_wheel, _ = probe("setuptools.command.bdist_wheel")
    wheel, _ = probe("wheel")
    missing = [name for name, present in (
        ("pip", pip),
        ("setuptools", setuptools),
        (BDIST_WHEEL_PROVIDER, bdist_wheel or wheel),
    ) if not present]
    if missing:
        print(f"Error: cannot build the wheel offline: {sys.executable} (Python {platform.python_version()}) "
              f"is missing {', '.join(missing)}. protolake builds wheels with the Python toolchain's own "
              "setuptools and never downloads one. Fix: keep the lake's Python toolchain (python.toolchain in "
              "protolake's MODULE.bazel template) on a version whose python-build-standalone build carries "
              "setuptools, as 3.11's does, or move the wheel build off setuptools.", file=sys.stderr)
        sys.exit(1)
    version, location = (value if value.isprintable() else ascii(value) for value in details)
    print(f"Building the wheel offline with setuptools {version} from {location}")


def read_bundle_version(bundle_yaml_path):
    """Read the top-level `version:` from a bundle.yaml.

    Minimal line parser on purpose — this tool runs under bazel py runtimes
    with stdlib only, so no yaml library. Fails loudly when the file is
    unreadable, no version line is found, or the version is malformed.
    """
    version = None
    try:
        with open(bundle_yaml_path, encoding='utf-8') as f:
            for line in f:
                match = re.match(r"^version:\s*['\"]?([^'\"\s]+)", line)
                if match:
                    version = match.group(1)
                    break
    except OSError as e:
        print(f"Error: cannot read bundle.yaml at {bundle_yaml_path}: {e}",
              file=sys.stderr)
        sys.exit(1)
    if version is None:
        print(f"Error: no top-level 'version:' line found in {bundle_yaml_path}",
              file=sys.stderr)
        sys.exit(1)
    if not re.fullmatch(r'[0-9A-Za-z.+~-]+', version):
        print(f"Error: malformed version {version!r} in {bundle_yaml_path}",
              file=sys.stderr)
        sys.exit(1)
    return version


def create_setup_py(package_name, version):
    """Create setup.py content for the wheel"""
    # Use double braces to escape them in f-string
    return f"""
from setuptools import setup, find_packages

setup(
    name="{package_name}",
    version="{version}",
    packages=find_packages(),
    include_package_data=True,
    package_data={{"": ["*.proto", "*.pyi"]}},
    install_requires=[
        "protobuf>=3.20.0",
        "grpcio>=1.50.0",
    ],
    python_requires=">=3.7",
    description="Proto Bundle for {package_name}",
    author="Proto Lake",
    classifiers=[
        "Programming Language :: Python :: 3",
        "Programming Language :: Python :: 3.7",
        "Programming Language :: Python :: 3.8",
        "Programming Language :: Python :: 3.9",
        "Programming Language :: Python :: 3.10",
        "Programming Language :: Python :: 3.11",
    ],
)
"""


def create_manifest_in():
    """Create MANIFEST.in to include proto files"""
    return """
# Include all proto files
recursive-include * *.proto

# Include all generated Python files
recursive-include * *.py *.pyi

# Exclude build artifacts
global-exclude __pycache__
global-exclude *.pyc
global-exclude *.pyo
"""


def add_dist_info_files(wheel_path, files):
    """Adds files under the wheel's .dist-info/api-specs/ and records them in RECORD.

    A wheel's RECORD lists every file with its hash, and installers check it,
    so the wheel is rewritten with the new entries and a new RECORD.
    """
    if not files:
        return []
    with zipfile.ZipFile(wheel_path) as wheel:
        infos = wheel.infolist()
        contents = {info.filename: wheel.read(info.filename) for info in infos}
    records = [name for name in contents if name.endswith(".dist-info/RECORD") and name.count("/") == 1]
    if len(records) != 1:
        print(f"Error: {wheel_path} has {len(records)} .dist-info/RECORD files, not one", file=sys.stderr)
        sys.exit(1)
    record = records[0]
    dist_info = record[:-len("RECORD")]
    added = [(dist_info + API_SPECS_DIR + "/" + name, data) for name, data in files]
    lines = [line for line in contents[record].decode("utf-8").splitlines()
             if line and not line.startswith(record + ",")]
    for name, data in added:
        digest = base64.urlsafe_b64encode(hashlib.sha256(data).digest()).rstrip(b"=").decode("ascii")
        lines.append(f"{name},sha256={digest},{len(data)}")
    lines.append(record + ",,")
    rewritten = wheel_path + ".tmp"
    with zipfile.ZipFile(rewritten, "w", zipfile.ZIP_DEFLATED) as wheel:
        for info in infos:
            if info.filename != record:
                wheel.writestr(info, contents[info.filename])
        for name, data in added:
            wheel.writestr(name, data)
        wheel.writestr(record, "\n".join(lines) + "\n")
    os.replace(rewritten, wheel_path)
    return [name for name, _ in added]


def strip_bazel_path(path):
    """Strip Bazel-specific prefixes from paths to get clean proto paths"""
    original = path

    # Handle bazel-out paths (e.g., bazel-out/k8-fastbuild/bin/...)
    if path.startswith('bazel-out/'):
        # Find /bin/ and skip past it
        bin_idx = path.find('/bin/')
        if bin_idx > 0:
            path = path[bin_idx + 5:]  # Skip past "/bin/"

    # Handle external repository paths
    elif path.startswith('external/'):
        # Skip the external/ prefix
        path = path[9:]

    # Handle ../ prefixes that might come from external repos
    while path.startswith('../'):
        path = path[3:]

    # Handle _virtual_imports paths for proto files
    if '_virtual_imports/' in path:
        # Extract the actual proto path after _virtual_imports/*/
        parts = path.split('_virtual_imports/')
        if len(parts) > 1:
            after_virtual = parts[1]
            # Skip the first directory (import name)
            slash_idx = after_virtual.find('/')
            if slash_idx > 0:
                path = after_virtual[slash_idx + 1:]

    print(f"  Path mapping: {original} -> {path}")
    return path


def main():
    parser = argparse.ArgumentParser(description='Bundle Python proto libraries into wheel')
    parser.add_argument('--output', required=True, help='Output wheel path')
    parser.add_argument('--package-name', required=True, help='PyPI package name')
    parser.add_argument('--bundle-yaml', required=True,
                        help="Path to the bundle's bundle.yaml; the version is read from it at build time")
    parser.add_argument('--py-files', nargs='*', default=[], help='Python files')
    parser.add_argument('--proto-sources', nargs='*', default=[], help='Proto source files')
    parser.add_argument('--api-specs-dir', nargs='*', default=[],
                        help="Directories holding the bundle's API specs, packed in the .dist-info directory")

    args = parser.parse_args()

    # bundle.yaml is the single source of truth for the bundle version.
    args.version = read_bundle_version(args.bundle_yaml)

    # Debug: Show what we received
    print(f"Received {len(args.py_files)} Python files")
    print(f"Received {len(args.proto_sources)} proto sources")

    with tempfile.TemporaryDirectory() as tmpdir:
        print(f"Creating Python wheel for {args.package_name}...")

        # Copy Python files maintaining structure
        print("Copying Python files...")
        for py_file in args.py_files:
            if os.path.exists(py_file):
                # Determine relative path with proper stripping
                dest = strip_bazel_path(py_file)

                dest_path = Path(tmpdir) / dest
                dest_path.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(py_file, dest_path)

                # Create __init__.py files for all parent directories
                current = dest_path.parent
                while current != Path(tmpdir):
                    init_file = current / "__init__.py"
                    if not init_file.exists():
                        init_file.touch()
                    current = current.parent
            else:
                print(f"  WARNING: Python file not found: {py_file}")

        # Copy proto sources to root (same as Java JAR structure)
        print("Copying proto sources...")
        proto_count = 0
        for proto_spec in args.proto_sources:
            if '=' in proto_spec:
                src, dest = proto_spec.split('=', 1)
            else:
                src = proto_spec
                dest = strip_bazel_path(src)

            if os.path.exists(src):
                # Copy directly to tmpdir root, not a subdirectory
                dest_path = Path(tmpdir) / dest
                dest_path.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dest_path)
                proto_count += 1
            else:
                print(f"  WARNING: Proto source file not found: {src}")

        print(f"  Copied {proto_count} proto files")

        # Create setup.py
        setup_content = create_setup_py(args.package_name, args.version)
        (Path(tmpdir) / "setup.py").write_text(setup_content)

        # Create MANIFEST.in
        manifest_content = create_manifest_in()
        (Path(tmpdir) / "MANIFEST.in").write_text(manifest_content)

        # Debug: Show what's in the temp directory
        print("\nContents of wheel staging directory:")
        for root, dirs, files in os.walk(tmpdir):
            level = root.replace(tmpdir, '').count(os.sep)
            indent = ' ' * 2 * level
            print(f"{indent}{os.path.basename(root)}/")
            subindent = ' ' * 2 * (level + 1)
            for file in files[:10]:  # Limit to first 10 files per dir
                if file.endswith('.proto'):
                    print(f"{subindent}{file} (PROTO)")
                elif file.endswith('.py'):
                    print(f"{subindent}{file}")

        # Build the wheel. --no-build-isolation builds with the toolchain's own
        # setuptools, not one pip would download into a fresh environment;
        # --no-index also stops pip's self-version check, so no index is read.
        check_offline_toolchain(tmpdir)
        print("\nBuilding wheel...")
        result = subprocess.run(
            [sys.executable, "-m", "pip", "wheel", ".", "--wheel-dir", ".", "--no-deps",
             "--no-build-isolation", "--no-index"],
            cwd=tmpdir,
            capture_output=True,
            text=True
        )

        if result.returncode != 0:
            print(f"Error building wheel: {result.stderr}", file=sys.stderr)
            sys.exit(1)

        # Find the generated wheel
        wheels = list(Path(tmpdir).glob("*.whl"))
        if not wheels:
            print("Error: No wheel file generated", file=sys.stderr)
            sys.exit(1)

        # Pack the API specs in the .dist-info directory, stamped with the bundle version
        for name in add_dist_info_files(str(wheels[0]), api_spec_files(args.api_specs_dir, args.version)):
            print(f"  Packed API spec {name}")

        # Copy to output location
        output_path = Path(args.output)
        output_path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(wheels[0], output_path)

        print(f"\nSuccessfully created {args.output}")
        print(f"  Package: {args.package_name}")
        print(f"  Version: {args.version}")


if __name__ == '__main__':
    main()