#!/usr/bin/env python3
"""Resolve the accepted release across a privately recorded history rewrite."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess

SHA = re.compile(r"^[0-9a-f]{40}$")


def git(git_dir, *args):
    return subprocess.run(["git", f"--git-dir={git_dir}", *args],
                          env={**os.environ, "GIT_NO_REPLACE_OBJECTS": "1"},
                          text=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("git_dir")
    parser.add_argument("accepted")
    parser.add_argument("candidate")
    parser.add_argument("--bridge-file")
    parser.add_argument("--manifest")
    args = parser.parse_args()
    if not SHA.fullmatch(args.accepted) or not SHA.fullmatch(args.candidate):
        raise ValueError("invalid release SHA")
    if git(args.git_dir, "merge-base", "--is-ancestor", args.accepted, args.candidate).returncode == 0:
        print(args.accepted)
        return

    bridge = os.environ.get("MYSHOP_HISTORY_BRIDGE", "")
    if args.bridge_file:
        path = Path(args.bridge_file)
        if path.is_symlink() or not path.is_file():
            raise ValueError("private history bridge is unavailable")
        info = path.stat()
        if info.st_uid != os.geteuid() or info.st_mode & 0o077:
            raise ValueError("private history bridge permissions are unsafe")
        bridge = path.read_text(encoding="utf-8")
    data = json.loads(bridge)
    rewritten = data.get("rewritten_sha", "")
    tree = data.get("rewritten_tree", "")
    if (data.get("version") != 1 or data.get("accepted_sha") != args.accepted
            or not SHA.fullmatch(rewritten) or not SHA.fullmatch(tree) or rewritten == args.accepted):
        raise ValueError("private history bridge does not match the accepted release")
    actual_tree = git(args.git_dir, "rev-parse", "--verify", f"{rewritten}^{{tree}}")
    if (actual_tree.returncode or actual_tree.stdout.strip() != tree
            or git(args.git_dir, "merge-base", "--is-ancestor", rewritten, args.candidate).returncode):
        raise ValueError("rewritten baseline is not in the candidate history")
    if args.manifest:
        manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
        if (manifest.get("source_sha") != args.candidate or manifest.get("accepted_sha") != args.accepted
                or set(manifest.get("built_services", [])) != {"api", "web"}
                or any(manifest.get("images", {}).get(service, {}).get("source_sha") != args.candidate
                       for service in ("api", "web"))):
            raise ValueError("history transition requires both images from the candidate")
    print(rewritten)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, TypeError, AttributeError, json.JSONDecodeError):
        raise SystemExit("release history baseline could not be verified")
