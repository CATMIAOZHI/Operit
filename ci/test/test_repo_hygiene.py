from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "ci" / "script"))

from check_repo_hygiene import (  # noqa: E402
    forbidden_path_errors,
    line_ending_only_errors,
    missing_english_errors,
    other_locale_warnings,
    private_path_errors,
    workspace_errors,
)


def git(repository: Path, *args: str) -> str:
    result = subprocess.run(
        ["git", *args],
        cwd=repository,
        check=True,
        capture_output=True,
        text=True,
    )
    return result.stdout.strip()


class CandidateRepository:
    """A throwaway repository with a base commit, edited into a candidate commit."""

    def __init__(self, directory: str) -> None:
        self.root = Path(directory)
        git(self.root, "init", "-b", "main")
        git(self.root, "config", "user.name", "CI Test")
        git(self.root, "config", "user.email", "ci@example.com")
        git(self.root, "config", "core.autocrlf", "false")

    def write(self, relative: str, content: str | bytes) -> None:
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(content, bytes):
            path.write_bytes(content)
        else:
            path.write_bytes(content.encode("utf-8"))

    def commit(self, message: str) -> str:
        git(self.root, "add", "-A")
        git(self.root, "commit", "--allow-empty", "-m", message)
        return git(self.root, "rev-parse", "HEAD")

    def run(self, check, base: str, candidate: str) -> list[str]:
        previous_directory = Path.cwd()
        try:
            os.chdir(self.root)
            return [error.code + ":" + (error.path or "") for error in check(base, candidate)]
        finally:
            os.chdir(previous_directory)


def strings(*entries: str) -> str:
    return "<resources>\n" + "".join(f"    {entry}\n" for entry in entries) + "</resources>\n"


class CandidateRulesTest(unittest.TestCase):
    def test_machine_local_and_downloaded_files_cannot_be_added(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repo = CandidateRepository(directory)
            repo.write("app/libs/.keep", "")
            base = repo.commit("base")
            repo.write("local.properties", "sdk.dir=/sdk\n")
            repo.write("app/libs/.keep", "kept\n")
            repo.write("app/libs/foo.aar", "aar")
            repo.write("app/release.jks", "key")
            repo.write("cert/dev.pfx", "key")
            repo.write("models.zip", "zip")
            repo.write("tools/x/__pycache__/a.cpython-312.pyc", "pyc")
            repo.write("app/src/main/kotlin/Ok.kt", "class Ok\n")
            candidate = repo.commit("candidate")

            self.assertEqual(
                sorted(repo.run(forbidden_path_errors, base, candidate)),
                [
                    "forbidden-path:app/libs/foo.aar",
                    "forbidden-path:app/release.jks",
                    "forbidden-path:cert/dev.pfx",
                    "forbidden-path:local.properties",
                    "forbidden-path:models.zip",
                    "forbidden-path:tools/x/__pycache__/a.cpython-312.pyc",
                ],
            )

    def test_only_added_lines_with_a_real_user_folder_are_reported(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repo = CandidateRepository(directory)
            repo.write("old.md", "built at C:\\Users\\alice\\repo\n")
            base = repo.commit("base")
            repo.write("old.md", "built at C:\\Users\\alice\\repo\nsecond line\n")
            repo.write(
                "new.md",
                "use C:\\Users\\<name>\\.gradle\n"
                "or %USERPROFILE%\\.gradle and C:\\Users\\Public\\x\n"
                "and D:/Users/bob/cache\n"
                "and /Users/carol/src\n",
            )
            repo.write("文档/说明.md", "c:\\users\\张三\\repo\n")
            repo.write("with space/a b.md", "++ C:\\Users\\dave\\x\n")
            repo.write("app/src/test/Fixture.kt", "val p = \"C:\\\\Users\\\\tester\\\\x\"\n")
            candidate = repo.commit("candidate")

            self.assertEqual(
                sorted(repo.run(private_path_errors, base, candidate)),
                [
                    "private-path:new.md",
                    "private-path:new.md",
                    "private-path:with space/a b.md",
                    "private-path:文档/说明.md",
                ],
            )

    def test_renames_keep_old_paths_unless_they_leave_a_test_folder(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repo = CandidateRepository(directory)
            fixture = "val p = \"C:\\\\Users\\\\tester\\\\x\"\n" + "".join(f"val v{i} = {i}\n" for i in range(20))
            repo.write("docs/old.md", "built at C:\\Users\\alice\\repo\n" + "line\n" * 20)
            repo.write("app/src/test/Fixture.kt", fixture)
            base = repo.commit("base")
            git(repo.root, "mv", "docs/old.md", "docs/renamed.md")
            (repo.root / "app/src/main").mkdir(parents=True)
            git(repo.root, "mv", "app/src/test/Fixture.kt", "app/src/main/Fixture.kt")
            candidate = repo.commit("candidate")

            self.assertEqual(
                repo.run(private_path_errors, base, candidate),
                ["private-path:app/src/main/Fixture.kt"],
            )

    def test_a_file_that_only_switched_line_endings_is_reported(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repo = CandidateRepository(directory)
            repo.write("eol.txt", b"a\nb\n")
            repo.write("real.txt", b"a\nb\n")
            repo.write("mode.sh", b"a\n")
            base = repo.commit("base")
            repo.write("eol.txt", b"a\r\nb\r\n")
            repo.write("real.txt", b"a\r\nc\r\n")
            repo.write("mode.sh", b"a\r\n")
            git(repo.root, "update-index", "--add", "--chmod=+x", "mode.sh")
            git(repo.root, "add", "eol.txt", "real.txt")
            git(repo.root, "commit", "-q", "-m", "candidate")
            candidate = git(repo.root, "rev-parse", "HEAD")

            self.assertEqual(
                repo.run(line_ending_only_errors, base, candidate),
                ["line-ending-only:eol.txt"],
            )

    def test_edits_to_other_languages_are_flagged(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repo = CandidateRepository(directory)
            folders = ("values", "values-en", "values-en-night", "values-ko", "values-pt-rBR", "values-ru-night",
                       "values-night", "values-sw600dp", "values-car")
            for folder in folders:
                repo.write(f"app/src/main/res/{folder}/strings.xml", strings('<string name="a">x</string>'))
            base = repo.commit("base")
            for folder in folders:
                repo.write(f"app/src/main/res/{folder}/strings.xml", strings('<string name="a">y</string>'))
            candidate = repo.commit("candidate")

            self.assertEqual(
                sorted(repo.run(other_locale_warnings, base, candidate)),
                [
                    "other-locale:app/src/main/res/values-ko/strings.xml",
                    "other-locale:app/src/main/res/values-pt-rBR/strings.xml",
                    "other-locale:app/src/main/res/values-ru-night/strings.xml",
                ],
            )

    def test_new_chinese_strings_need_english_text_in_the_same_file(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repo = CandidateRepository(directory)
            repo.write("app/src/main/res/values/strings.xml", strings('<string name="old">旧</string>'))
            repo.write("app/src/main/res/values-en/strings.xml", strings('<string name="old">Old</string>'))
            base = repo.commit("base")
            repo.write(
                "app/src/main/res/values/strings.xml",
                strings(
                    '<string name="old">旧</string>',
                    '<string name="done">完成</string>',
                    '<string name="blank">空</string>',
                ),
            )
            repo.write(
                "app/src/main/res/values-en/strings.xml",
                strings('<string name="old">Old</string>', '<string name="blank">  </string>'),
            )
            repo.write(
                "app/src/main/res/values/feature.xml",
                strings(
                    '<plurals name="items"><item quantity="other">%d 项</item></plurals>',
                    '<string name="brand" translatable="false">Orbit</string>',
                    '<string-array name="modes"><item>快</item></string-array>',
                    '<item name="label" type="string">标签</item>',
                ),
            )
            repo.write(
                "app/src/main/res/values-en/feature.xml",
                strings(
                    '<string name="items">%d items</string>',
                    '<string-array name="modes"><item>Fast</item></string-array>',
                    '<item name="label" type="string">Label</item>',
                ),
            )
            candidate = repo.commit("candidate")

            previous_directory = Path.cwd()
            try:
                os.chdir(repo.root)
                errors = missing_english_errors(base, candidate)
            finally:
                os.chdir(previous_directory)
            self.assertEqual(
                [(error.path, error.line, error.message.split(";")[0]) for error in errors],
                [
                    ("app/src/main/res/values/feature.xml", 2, "new plurals `items` has no English text"),
                    ("app/src/main/res/values/strings.xml", 3, "new string `done` has no English text"),
                    ("app/src/main/res/values/strings.xml", 4, "new string `blank` has no English text"),
                ],
            )

    def test_english_check_is_skipped_when_default_strings_are_untouched(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repo = CandidateRepository(directory)
            repo.write("app/src/main/res/values/strings.xml", strings('<string name="old">旧</string>'))
            base = repo.commit("base")
            repo.write("README.md", "docs\n")
            candidate = repo.commit("candidate")
            self.assertEqual(repo.run(missing_english_errors, base, candidate), [])


class WorkspaceStateTest(unittest.TestCase):
    def test_workspace_changes_are_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory)
            git(repository, "init", "-b", "main")
            git(repository, "config", "user.name", "CI Test")
            git(repository, "config", "user.email", "ci@example.com")
            tracked = repository / "tracked.txt"
            tracked.write_text("candidate\n", encoding="utf-8")
            git(repository, "add", "tracked.txt")
            git(repository, "commit", "-m", "candidate")
            candidate = git(repository, "rev-parse", "HEAD")
            tracked.write_text("different\n", encoding="utf-8")

            previous_directory = Path.cwd()
            try:
                os.chdir(repository)
                errors = workspace_errors(candidate)
            finally:
                os.chdir(previous_directory)

            self.assertEqual([error.code for error in errors], ["workspace-dirty"])

            tracked.write_text("candidate\n", encoding="utf-8")
            (repository / "untracked.txt").write_text("extra\n", encoding="utf-8")
            try:
                os.chdir(repository)
                errors = workspace_errors(candidate)
            finally:
                os.chdir(previous_directory)

            self.assertEqual([error.code for error in errors], ["workspace-dirty"])


if __name__ == "__main__":
    unittest.main()
