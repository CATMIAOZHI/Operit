#!/usr/bin/env python3
"""Check the files introduced by a pull request merge candidate."""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

from check_output import Diagnostic, report

DIFF_CHECK_RE = re.compile(r"^(.*?):(\d+): (.*)$")
HUNK_RE = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@")
# A real account folder, not a placeholder such as C:\Users\<name>, %USERPROFILE% or /Users/$USER/.
PRIVATE_PATH_RE = re.compile(
    r"(?i:\b[a-z]:[\\/]+users[\\/]+(?!public\b|default\b)[^\\/\s\"'<>|*?%${}]+)"
    r"|(?<![\w.])/Users/(?!Shared/)[^/\s\"'<>|*?%${}]+/"
)
# Test fixtures need sample paths; they never describe this machine.
TEST_PATH_RE = re.compile(r"(^|/)(test|tests|androidTest)/")
FORBIDDEN_ADDED_PATHS = (
    (re.compile(r"(^|/)local\.properties$"), "machine-local Gradle settings"),
    (re.compile(r"(^|/)(?:models|jniLibs|libs|subpack)\.zip$"), "a downloaded dependency archive"),
    (re.compile(r"^app/libs/(?!\.keep$)"), "a downloaded Android dependency from libs.zip"),
    (re.compile(r"^app/src/main/jniLibs/"), "a downloaded native library from jniLibs.zip"),
    (re.compile(r"^app/src/main/assets/models/"), "a downloaded model from models.zip"),
    (re.compile(r"\.(?:jks|keystore|p12|pfx)$", re.IGNORECASE), "signing material"),
    (re.compile(r"(^|/)__pycache__/|\.pyc$"), "Python bytecode"),
)
DEFAULT_STRINGS_DIR = "app/src/main/res/values"
ENGLISH_STRINGS_DIR = "app/src/main/res/values-en"
# Resource folders for a language other than the two this fork maintains (values-ko, values-pt-rBR,
# values-ru-night, values-b+sr+Latn ...). `car` is the only 2-3 letter qualifier that is not a language.
OTHER_LOCALE_RE = re.compile(
    r"^app/src/main/res/values-(?!(?:en|car)(?:-|/))(?:[a-z]{2,3}(?:-r[A-Z]{2})?|b\+[^/-]+)(?:-[^/]*)?/"
)
C_ESCAPES = {"a": 7, "b": 8, "t": 9, "n": 10, "v": 11, "f": 12, "r": 13, '"': 34, "\\": 92}


def changed_files(base_sha: str, candidate_sha: str, diff_filter: str = "ACMRT") -> list[Path]:
    result = subprocess.run(
        [
            "git",
            "diff",
            "--name-only",
            "--no-renames",
            f"--diff-filter={diff_filter}",
            "-z",
            base_sha,
            candidate_sha,
        ],
        check=True,
        capture_output=True,
    )
    return [Path(os.fsdecode(value)) for value in result.stdout.split(b"\0") if value]


def whitespace_errors(base_sha: str, candidate_sha: str) -> list[Diagnostic]:
    result = subprocess.run(
        ["git", "diff", "--check", base_sha, candidate_sha],
        check=False,
        capture_output=True,
        text=True,
    )
    if result.returncode not in {0, 2}:
        raise subprocess.CalledProcessError(
            result.returncode,
            result.args,
            output=result.stdout,
            stderr=result.stderr,
        )

    diagnostics: list[Diagnostic] = []
    for line in result.stdout.splitlines():
        match = DIFF_CHECK_RE.match(line)
        if match:
            diagnostics.append(
                Diagnostic(
                    code="whitespace",
                    path=match.group(1),
                    line=int(match.group(2)),
                    message=match.group(3),
                )
            )
    return diagnostics


def forbidden_path_errors(base_sha: str, candidate_sha: str) -> list[Diagnostic]:
    errors: list[Diagnostic] = []
    for path in changed_files(base_sha, candidate_sha, diff_filter="A"):
        posix = path.as_posix()
        for pattern, reason in FORBIDDEN_ADDED_PATHS:
            if pattern.search(posix):
                errors.append(
                    Diagnostic(
                        code="forbidden-path",
                        path=posix,
                        message=f"do not commit {reason}; drop it with `git rm --cached -- <path>`",
                    )
                )
                break
    return errors


def unquote_git_path(text: str) -> str:
    """Decode a path Git printed in C-style quotes (special characters, or non-ASCII with quotePath)."""
    if not (len(text) >= 2 and text.startswith('"') and text.endswith('"')):
        return text
    body, raw, index = text[1:-1], bytearray(), 0
    while index < len(body):
        char = body[index]
        if char == "\\" and index + 1 < len(body):
            following = body[index + 1]
            if following in "01234567":
                raw.append(int(body[index + 1 : index + 4], 8))
                index += 4
                continue
            raw.append(C_ESCAPES.get(following, ord(following)))
            index += 2
            continue
        raw.extend(char.encode("utf-8"))
        index += 1
    return raw.decode("utf-8", errors="replace")


def new_side_path(header: str) -> str | None:
    """Path of a `+++ ` file header, or None for a deleted file."""
    value = header[4:].rstrip("\n")
    if value.endswith("\t"):  # Git appends a tab after paths that contain spaces.
        value = value[:-1]
    value = unquote_git_path(value)
    return value[2:] if value.startswith("b/") else None


def renamed_out_of_tests(base_sha: str, candidate_sha: str) -> list[str]:
    """New paths of files moved from a test directory to a checked one; their whole content is new here."""
    fields = subprocess.run(
        ["git", "diff", "--name-status", "-M", "--diff-filter=R", "-z", base_sha, candidate_sha],
        check=True,
        capture_output=True,
    ).stdout.split(b"\0")
    moved: list[str] = []
    for index in range(0, len(fields) - 2, 3):
        old, new = os.fsdecode(fields[index + 1]), os.fsdecode(fields[index + 2])
        if TEST_PATH_RE.search(old) and not TEST_PATH_RE.search(new):
            moved.append(new)
    return moved


def other_locale_warnings(base_sha: str, candidate_sha: str) -> list[Diagnostic]:
    """Only values/ and values-en/ are maintained here; other languages change only when syncing upstream."""
    return [
        Diagnostic(
            code="other-locale",
            path=path.as_posix(),
            message="this fork maintains only values/ and values-en/; keep other languages unchanged "
            "unless you are syncing an upstream translation (name the upstream PR in the PR description)",
        )
        for path in changed_files(base_sha, candidate_sha, diff_filter="ACMRD")
        if OTHER_LOCALE_RE.match(path.as_posix())
    ]


def private_path_diagnostic(path: str, line: int, found: str) -> Diagnostic:
    return Diagnostic(
        code="private-path",
        path=path,
        line=line,
        message=f"machine-specific user path {found}; use a placeholder such as <user> or a repository-relative path",
    )


def private_path_errors(base_sha: str, candidate_sha: str) -> list[Diagnostic]:
    errors: list[Diagnostic] = []
    moved = renamed_out_of_tests(base_sha, candidate_sha)
    for path in moved:
        # Stream each file so a large moved fixture is never held in memory at once.
        with subprocess.Popen(["git", "cat-file", "blob", f"{candidate_sha}:{path}"], stdout=subprocess.PIPE) as blob:
            assert blob.stdout is not None
            for number, raw in enumerate(blob.stdout, start=1):
                match = PRIVATE_PATH_RE.search(raw.decode("utf-8", errors="replace"))
                if match:
                    errors.append(private_path_diagnostic(path, number, match.group(0)))
        if blob.returncode != 0:
            raise subprocess.CalledProcessError(blob.returncode, blob.args)
    with subprocess.Popen(
        # -M: a plain rename adds no lines, so paths already in the old file are not re-flagged
        # (files moved out of test directories are scanned in full above).
        ["git", "-c", "core.quotePath=false", "diff", "-U0", "--no-color", "--no-ext-diff", "-M",
         "--src-prefix=a/", "--dst-prefix=b/", base_sha, candidate_sha],
        stdout=subprocess.PIPE,
    ) as process:
        path: str | None = None
        in_hunk = False
        line_number = 0
        assert process.stdout is not None
        for raw in process.stdout:
            line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
            if line.startswith("diff --git "):
                path, in_hunk = None, False
                continue
            if not in_hunk:
                if line.startswith("+++ "):
                    path = new_side_path(line)
                    if path is not None and (TEST_PATH_RE.search(path) or path in moved):
                        path = None
                hunk = HUNK_RE.match(line)
                if hunk:
                    in_hunk = True
                    line_number = int(hunk.group(1))
                continue
            hunk = HUNK_RE.match(line)
            if hunk:
                line_number = int(hunk.group(1))
                continue
            if not line.startswith("+"):
                continue
            if path is not None:
                match = PRIVATE_PATH_RE.search(line)
                if match:
                    errors.append(private_path_diagnostic(path, line_number, match.group(0)))
            line_number += 1
        if process.wait() != 0:
            raise subprocess.CalledProcessError(process.returncode, process.args)
    return errors


def numstat_paths(base_sha: str, candidate_sha: str, *options: str) -> set[str]:
    output = subprocess.run(
        ["git", "diff", "--numstat", "--no-renames", "-z", *options, base_sha, candidate_sha],
        check=True,
        capture_output=True,
    ).stdout
    paths: set[str] = set()
    for record in output.split(b"\0"):
        if not record:
            continue
        added, deleted, name = record.split(b"\t", 2)
        if added != b"0" or deleted != b"0":
            paths.add(os.fsdecode(name))
    return paths


def mode_changed_paths(base_sha: str, candidate_sha: str) -> set[str]:
    fields = subprocess.run(
        ["git", "diff", "--raw", "--no-renames", "-z", base_sha, candidate_sha],
        check=True,
        capture_output=True,
    ).stdout.split(b"\0")
    paths: set[str] = set()
    for meta, name in zip(fields[0::2], fields[1::2]):
        parts = meta.lstrip(b":").split(b" ")
        if len(parts) >= 2 and parts[0] != parts[1] and parts[0] != b"000000" and parts[1] != b"000000":
            paths.add(os.fsdecode(name))
    return paths


def line_ending_only_errors(base_sha: str, candidate_sha: str) -> list[Diagnostic]:
    changed = numstat_paths(base_sha, candidate_sha)
    real = numstat_paths(base_sha, candidate_sha, "--ignore-cr-at-eol")
    only_endings = changed - real - mode_changed_paths(base_sha, candidate_sha)
    return [
        Diagnostic(
            code="line-ending-only",
            path=path,
            message="only line endings changed; restore it with "
            "`git restore --source=<base> --staged --worktree -- <path>` and amend the commit",
        )
        for path in sorted(only_endings)
    ]


def read_blobs(specs: list[str]) -> dict[str, bytes]:
    """Read many `rev:path` blobs through one `git cat-file --batch` process."""
    if not specs:
        return {}
    output = subprocess.run(
        ["git", "cat-file", "--batch"],
        input="".join(f"{spec}\n" for spec in specs).encode("utf-8"),
        check=True,
        capture_output=True,
    ).stdout
    blobs: dict[str, bytes] = {}
    offset = 0
    for spec in specs:
        end = output.index(b"\n", offset)
        header = output[offset:end].split(b" ")
        offset = end + 1
        if header[-1] == b"missing":
            continue
        size = int(header[2])
        blobs[spec] = output[offset : offset + size]
        offset += size + 1
    return blobs


def xml_names(commit: str, directory: str) -> list[str]:
    listing = subprocess.run(
        ["git", "ls-tree", "-z", "--name-only", f"{commit}:{directory}"],
        check=False,
        capture_output=True,
    )
    if listing.returncode != 0:
        return []
    return [os.fsdecode(name) for name in listing.stdout.split(b"\0") if name.endswith(b".xml")]


def string_resources(content: bytes) -> dict[tuple[str, str], bool]:
    """Translatable string resources as {(kind, name): has_text}."""
    try:
        root = ET.fromstring(content)
    except ET.ParseError:
        return {}  # Reported by the XML syntax check.
    resources: dict[tuple[str, str], bool] = {}
    for element in root:
        kind = element.tag
        if kind == "item" and element.get("type") in {"string", "plurals"}:
            kind = element.get("type")
        if kind not in {"string", "plurals", "string-array"} or element.get("translatable") == "false":
            continue
        name = element.get("name")
        if not name:
            continue
        if kind == "string":
            has_text = bool("".join(element.itertext()).strip())
        else:
            has_text = any("".join(child.itertext()).strip() for child in element)
        resources[(kind, name)] = has_text
    return resources


NAME_ATTRIBUTE_RE = re.compile(rb"""\bname\s*=\s*(["'])(.*?)\1""")


def name_lines(content: bytes) -> dict[str, int]:
    """First line of each name="..." attribute, built once per file."""
    lines: dict[str, int] = {}
    for number, line in enumerate(content.splitlines(), start=1):
        for match in NAME_ATTRIBUTE_RE.finditer(line):
            lines.setdefault(match.group(2).decode("utf-8", errors="replace"), number)
    return lines


def missing_english_errors(base_sha: str, candidate_sha: str) -> list[Diagnostic]:
    touched = [
        path.as_posix()
        for path in changed_files(base_sha, candidate_sha, diff_filter="ACMR")
        if path.parent.as_posix() == DEFAULT_STRINGS_DIR and path.suffix == ".xml"
    ]
    if not touched:
        return []
    specs = [f"{rev}:{DEFAULT_STRINGS_DIR}/{name}" for rev in (base_sha, candidate_sha) for name in
             (xml_names(rev, DEFAULT_STRINGS_DIR))]
    base_names: set[tuple[str, str]] = set()
    blobs = read_blobs(specs)
    for spec, content in blobs.items():
        if spec.startswith(f"{base_sha}:"):
            base_names.update(string_resources(content))

    errors: list[Diagnostic] = []
    english_cache: dict[str, dict[tuple[str, str], bool]] = {}
    for path in sorted(touched):
        content = blobs.get(f"{candidate_sha}:{path}")
        if content is None:
            continue
        added = [key for key in string_resources(content) if key not in base_names]
        if not added:
            continue
        file_name = path.rsplit("/", 1)[-1]
        english_path = f"{ENGLISH_STRINGS_DIR}/{file_name}"
        if english_path not in english_cache:
            english_blob = read_blobs([f"{candidate_sha}:{english_path}"]).get(f"{candidate_sha}:{english_path}")
            english_cache[english_path] = string_resources(english_blob) if english_blob else {}
        english = english_cache[english_path]
        lines = name_lines(content)
        for kind, name in added:
            if english.get((kind, name)):
                continue
            errors.append(
                Diagnostic(
                    code="missing-english",
                    path=path,
                    line=lines.get(name),
                    message=f"new {kind} `{name}` has no English text; add a non-empty <{kind} name=\"{name}\"> "
                    f"to {english_path}",
                )
            )
    return errors


def workspace_errors(candidate_sha: str) -> list[Diagnostic]:
    expected = subprocess.run(
        ["git", "rev-parse", f"{candidate_sha}^{{commit}}"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    actual = subprocess.run(
        ["git", "rev-parse", "HEAD^{commit}"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    errors: list[Diagnostic] = []
    if actual != expected:
        errors.append(
            Diagnostic(
                code="workspace-commit",
                message=f"workspace HEAD is {actual}, expected candidate {expected}",
            )
        )

    status = subprocess.run(
        [
            "git",
            "status",
            "--porcelain=v1",
            "-z",
            "--untracked-files=all",
            "--ignore-submodules=all",
        ],
        check=True,
        capture_output=True,
    ).stdout
    if status:
        errors.append(
            Diagnostic(
                code="workspace-dirty",
                message="workspace files differ from the checked-out candidate",
            )
        )
    return errors


def check_text_file(path: Path, errors: list[Diagnostic]) -> None:
    try:
        text = path.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        return

    conflict_start: int | None = None
    conflict_separator = False
    for line_number, line in enumerate(text.splitlines(), start=1):
        if line.startswith("<<<<<<< "):
            conflict_start = line_number
            conflict_separator = False
        elif conflict_start is not None and line.startswith("======="):
            conflict_separator = True
        elif conflict_start is not None and conflict_separator and line.startswith(">>>>>>> "):
            errors.append(
                Diagnostic(
                    code="merge-conflict",
                    path=str(path),
                    line=conflict_start,
                    message="merge conflict marker",
                )
            )
            conflict_start = None
            conflict_separator = False


def check_json_file(path: Path, errors: list[Diagnostic]) -> None:
    try:
        with path.open(encoding="utf-8") as stream:
            json.load(stream)
    except (OSError, json.JSONDecodeError) as error:
        errors.append(
            Diagnostic(
                code="json",
                path=str(path),
                line=getattr(error, "lineno", None),
                message=f"invalid JSON: {error}",
            )
        )


def check_xml_file(path: Path, errors: list[Diagnostic]) -> None:
    try:
        ET.parse(path)
    except (OSError, ET.ParseError) as error:
        line = error.position[0] if isinstance(error, ET.ParseError) else None
        errors.append(
            Diagnostic(
                code="xml",
                path=str(path),
                line=line,
                message=f"invalid XML: {error}",
            )
        )


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True)
    parser.add_argument("--candidate", required=True)
    args = parser.parse_args()

    repo_root = Path.cwd()
    errors = whitespace_errors(args.base, args.candidate)
    errors.extend(forbidden_path_errors(args.base, args.candidate))
    errors.extend(private_path_errors(args.base, args.candidate))
    errors.extend(line_ending_only_errors(args.base, args.candidate))
    errors.extend(missing_english_errors(args.base, args.candidate))
    state_errors = workspace_errors(args.candidate)
    errors.extend(state_errors)
    files = changed_files(args.base, args.candidate)

    if not state_errors:
        for relative_path in files:
            path = repo_root / relative_path
            if path.is_symlink():
                errors.append(
                    Diagnostic(
                        code="symlink",
                        path=str(relative_path),
                        message="changed symbolic links require explicit repository review",
                    )
                )
                continue
            if not path.is_file():
                continue

            check_text_file(relative_path, errors)

            if relative_path.suffix.lower() == ".json":
                check_json_file(relative_path, errors)
            elif relative_path.suffix.lower() == ".xml":
                check_xml_file(relative_path, errors)

    return report(
        "Repository hygiene",
        errors,
        warnings=other_locale_warnings(args.base, args.candidate),
        notes=[f"Checked {len(files)} added or modified candidate file(s)."],
    )


if __name__ == "__main__":
    raise SystemExit(main())
