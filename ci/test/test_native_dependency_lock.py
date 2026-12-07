from __future__ import annotations

import re
import subprocess
import unittest
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]
LOCK_PATH = REPO_ROOT / "cmake" / "NATIVE_DEPENDENCY_LOCK.md"
SOURCE_CALL_RE = re.compile(r"operit_(?P<kind>prepare|declare)_git_source\s*\((?P<args>[^)]*)\)", re.IGNORECASE)
# Position of the repository argument; the ref follows it.
REPOSITORY_INDEX = {"declare": 1, "prepare": 3}
BRACKET_COMMENT_RE = re.compile(r"#\[(=*)\[.*?\]\1\]", re.DOTALL)
LINE_COMMENT_RE = re.compile(r"#[^\n]*")
ARGUMENT_RE = re.compile(r'"([^"]*)"|([^\s"]+)')
LOCK_ROW_RE = re.compile(r"^\|[^|]+\|\s*(https://\S+?)\s*\|\s*`([^`]+)`\s*\|", re.MULTILINE)
SHA_RE = re.compile(r"^[0-9a-f]{40}$")


def tracked_cmake_files() -> list[Path]:
    output = subprocess.run(
        ["git", "ls-files", "-z", "--", "*CMakeLists.txt", "*.cmake"],
        cwd=REPO_ROOT,
        check=True,
        capture_output=True,
    ).stdout
    return [REPO_ROOT / name.decode() for name in output.split(b"\0") if name]


def declared_sources() -> list[tuple[str, str, str]]:
    """Every (repository, ref, file) passed to the source helpers, one entry per call."""
    sources: list[tuple[str, str, str]] = []
    for path in tracked_cmake_files():
        if path.name == "operit_git_source.cmake":
            continue  # The helper defines these functions; it does not call them.
        text = LINE_COMMENT_RE.sub("", BRACKET_COMMENT_RE.sub("", path.read_text(encoding="utf-8")))
        relative = path.relative_to(REPO_ROOT).as_posix()
        for call in SOURCE_CALL_RE.finditer(text):
            arguments = [quoted or bare for quoted, bare in ARGUMENT_RE.findall(call.group("args"))]
            index = REPOSITORY_INDEX[call.group("kind").lower()]
            repository = arguments[index] if index < len(arguments) else ""
            ref = arguments[index + 1] if index + 1 < len(arguments) else ""
            sources.append((repository, ref, relative))
    return sources


class NativeDependencyLockTest(unittest.TestCase):
    def test_cmake_pins_every_native_source_to_a_commit(self) -> None:
        sources = declared_sources()
        self.assertTrue(sources, "no operit_*_git_source calls found")
        for repository, ref, file in sources:
            self.assertTrue(
                repository.startswith("https://"),
                f"{file}: write the repository URL literally (got {repository!r}) so the lock can be checked",
            )
            self.assertRegex(ref, SHA_RE, f"{file}: {repository} must be pinned to a full commit SHA")

    def test_lock_file_matches_cmake(self) -> None:
        locked = set(LOCK_ROW_RE.findall(LOCK_PATH.read_text(encoding="utf-8")))
        self.assertEqual(
            locked,
            {(repository, ref) for repository, ref, _ in declared_sources()},
            "update cmake/NATIVE_DEPENDENCY_LOCK.md together with the CMake pin",
        )


if __name__ == "__main__":
    unittest.main()
