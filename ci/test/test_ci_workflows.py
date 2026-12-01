from __future__ import annotations

import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]
PR_WORKFLOW = REPO_ROOT / ".github" / "workflows" / "pr-check.yml"
ANDROID_BUILD_WORKFLOW = REPO_ROOT / ".github" / "workflows" / "android-build.yml"
DEV_QUALITY_WORKFLOW = REPO_ROOT / ".github" / "workflows" / "dev-quality.yml"
ANDROID_ACTION = REPO_ROOT / ".github" / "actions" / "android-checks" / "action.yml"
ANDROID_RUNNER = REPO_ROOT / "ci" / "script" / "run_android_checks.sh"


class WorkflowContractTest(unittest.TestCase):
    def test_pr_jobs_use_precise_scope_conditions(self) -> None:
        workflow = PR_WORKFLOW.read_text(encoding="utf-8")

        self.assertIn("if: needs.plan.outputs.web == 'true'", workflow)
        self.assertIn("if: needs.plan.outputs.toolpkg == 'true'", workflow)
        self.assertNotIn("outputs.web == 'true' ||", workflow)
        self.assertNotIn("outputs.toolpkg == 'true' ||", workflow)
        self.assertNotIn("name: PR gate", workflow)

    def test_both_android_workflows_use_shared_implementation(self) -> None:
        pr_workflow = PR_WORKFLOW.read_text(encoding="utf-8")
        build_workflow = ANDROID_BUILD_WORKFLOW.read_text(encoding="utf-8")

        self.assertEqual(pr_workflow.count("uses: ./.github/actions/android-checks"), 2)
        self.assertIn("uses: ./.github/actions/android-checks", build_workflow)
        self.assertIn('bash ci/script/run_android_checks.sh "${flags[@]}"', build_workflow)
        self.assertIn("--lane build --task", build_workflow)
        self.assertIn("workflow_dispatch:", build_workflow)
        self.assertNotRegex(build_workflow, r"(?m)^  push:")

    def test_pr_dependency_caches_are_explicitly_read_only(self) -> None:
        workflow = PR_WORKFLOW.read_text(encoding="utf-8")
        action = ANDROID_ACTION.read_text(encoding="utf-8")

        self.assertEqual(workflow.count("dependency-cache-read-only: 'true'"), 2)
        self.assertIn("uses: actions/cache/restore@", action)
        self.assertIn("uses: actions/cache/save@", action)
        self.assertIn("dependency-cache-read-only: 'false'", ANDROID_BUILD_WORKFLOW.read_text(encoding="utf-8"))

    def test_external_actions_are_pinned_to_commits(self) -> None:
        for path in (PR_WORKFLOW, ANDROID_BUILD_WORKFLOW, DEV_QUALITY_WORKFLOW, ANDROID_ACTION):
            with self.subTest(path=path):
                for line in path.read_text(encoding="utf-8").splitlines():
                    match = re.match(r"\s*uses:\s+([^\s#]+)", line)
                    if not match or match.group(1).startswith("./"):
                        continue
                    self.assertRegex(match.group(1), r"@[0-9a-f]{40}$")

    def test_stable_android_build_has_no_github_oauth_configuration(self) -> None:
        workflow = ANDROID_BUILD_WORKFLOW.read_text(encoding="utf-8")
        action = ANDROID_ACTION.read_text(encoding="utf-8")

        for source in (workflow, action):
            self.assertNotIn("OPERIT_GITHUB_CLIENT_ID", source)
            self.assertNotIn("OPERIT_GITHUB_OAUTH_BROKER_BASE_URL", source)
            self.assertNotIn("GITHUB_CLIENT_ID", source)
            self.assertNotIn("GITHUB_OAUTH_BROKER_BASE_URL", source)
            self.assertNotIn("GITHUB_CLIENT_SECRET", source)


class AndroidRunnerContractTest(unittest.TestCase):
    def run_with_fake_gradle(self, *arguments: str) -> tuple[subprocess.CompletedProcess[str], list[str]]:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory)
            runner = workspace / "run_android_checks.sh"
            shutil.copyfile(ANDROID_RUNNER, runner)
            (workspace / "gradlew").write_text(
                "#!/usr/bin/env bash\nprintf '%s\\n' \"$@\" > gradle-arguments.txt\n",
                encoding="utf-8",
                newline="\n",
            )
            result = subprocess.run(
                ["bash", runner.name, *arguments],
                cwd=workspace,
                capture_output=True,
                text=True,
            )
            arguments_path = workspace / "gradle-arguments.txt"
            gradle_arguments = arguments_path.read_text(encoding="utf-8").splitlines() if arguments_path.exists() else []
            return result, gradle_arguments

    def test_full_lane_uses_app_tasks_and_profile_flags(self) -> None:
        result, arguments = self.run_with_fake_gradle("--lane", "full", "--profile", "--console", "plain")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            arguments,
            [
                ":app:assembleDebug",
                ":app:testDebugUnitTest",
                ":app:lintDebug",
                "--stacktrace",
                "--no-daemon",
                "--profile",
                "--console=plain",
            ],
        )

    def test_build_lane_preserves_selected_task_and_optional_checks(self) -> None:
        result, arguments = self.run_with_fake_gradle(
            "--lane",
            "build",
            "--task",
            ":app:assembleNightly",
            "--unit-tests",
            "--lint",
            "--continue",
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            arguments,
            [
                ":app:assembleNightly",
                ":app:testDebugUnitTest",
                ":app:lintDebug",
                "--stacktrace",
                "--no-daemon",
                "--continue",
            ],
        )

    def test_invalid_lane_is_rejected_before_gradle(self) -> None:
        result, arguments = self.run_with_fake_gradle("--lane", "invalid")

        self.assertEqual(result.returncode, 2)
        self.assertEqual(arguments, [])

    def test_build_lane_requires_a_task(self) -> None:
        result, arguments = self.run_with_fake_gradle("--lane", "build")

        self.assertEqual(result.returncode, 2)
        self.assertEqual(arguments, [])

    def test_ci_only_retries_a_maven_central_download_rate_limit_once(self) -> None:
        download_error = (
            "> Could not GET 'https://repo.maven.apache.org/maven2/org/example/example.jar'. "
            "Received status code 429 from server: Too Many Requests"
        )
        dependency_failure = (
            "FAILURE: Build failed with an exception.\n"
            "* What went wrong:\n"
            "> Could not resolve all artifacts for configuration 'classpath'.\n"
            f"    {download_error}\n"
            "* Try:\n"
        )
        lint_failure = (
            "FAILURE: Build failed with an exception.\n"
            "* What went wrong:\n"
            "Execution failed for task ':app:lintDebug'.\n"
            "> Lint found an error.\n"
            "* Try:\n"
        )
        plugin_resolution_failure = dependency_failure.replace(
            f"    {download_error}",
            "   > Could not resolve org.example:example-plugin:1.0.\n"
            "     Required by:\n"
            "         buildscript of root project 'Operit'\n"
            "      > Could not resolve org.example:example-plugin:1.0.\n"
            "         > Could not get resource 'https://repo.maven.apache.org/maven2/org/example/example.jar'.\n"
            f"            {download_error}",
        )
        cases = (
            ("recover", dependency_failure, 0, 2, 0, True),
            ("plugin resolution with requester", plugin_resolution_failure, 0, 2, 0, True),
            ("second failure keeps exit status", dependency_failure, 17, 2, 17, True),
            ("local build", dependency_failure, 0, 1, 1, False),
            ("lint failure", f"{download_error}\n{lint_failure}", 0, 1, 1, True),
            ("unrelated HTTP task", lint_failure.replace("> Lint found an error.", download_error), 0, 1, 1, True),
            ("other host", dependency_failure.replace("repo.maven.apache.org", "mirror.example"), 0, 1, 1, True),
            ("mixed download errors", dependency_failure.replace(
                "* Try:", f"    {download_error.replace('code 429', 'code 404')}\n* Try:"
            ), 0, 1, 1, True),
            ("missing dependency", dependency_failure.replace(
                "* Try:", "    > Could not find org.example:missing:1.0.\n* Try:"
            ), 0, 1, 1, True),
            ("resolution failure without a cause", dependency_failure.replace(
                "* Try:", "    > Could not resolve org.example:broken:1.0.\n* Try:"
            ), 0, 1, 1, True),
            ("multiple failures", (
                "FAILURE: Build completed with 2 failures.\n"
                "1: Task failed with an exception.\n"
                + dependency_failure.split("\n", 1)[1]
                + "2: Task failed with an exception.\n"
                + lint_failure.split("\n", 1)[1]
            ), 0, 1, 1, True),
        )
        for label, first_output, second_exit, calls, exit_status, github_actions in cases:
            with self.subTest(case=label), tempfile.TemporaryDirectory() as directory:
                workspace = Path(directory)
                shutil.copyfile(ANDROID_RUNNER, workspace / ANDROID_RUNNER.name)
                (workspace / "gradlew").write_text(
                    "#!/usr/bin/env bash\n"
                    "printf '%s\\n' \"$*\" >> calls.txt\n"
                    "if [[ -f attempted ]]; then exit \"$SECOND_EXIT\"; fi\n"
                    "touch attempted\n"
                    "cat gradle-error.txt >&2\n"
                    "exit 1\n",
                    encoding="utf-8",
                    newline="\n",
                )
                (workspace / "gradle-error.txt").write_text(first_output, encoding="utf-8", newline="\n")
                (workspace / "sleep").write_text(
                    "#!/usr/bin/env bash\nprintf '%s\\n' \"$@\" >> sleeps.txt\n",
                    encoding="utf-8",
                    newline="\n",
                )
                result = subprocess.run(
                    [
                        "bash", "-c",
                        'chmod +x sleep; export PATH="$PWD:$PATH" GITHUB_ACTIONS="$1" SECOND_EXIT="$2"; '
                        'exec bash run_android_checks.sh --lane full --console plain',
                        "--", str(github_actions).lower(), str(second_exit),
                    ],
                    cwd=workspace,
                    capture_output=True,
                    text=True,
                    timeout=20,
                )
                attempts = (workspace / "calls.txt").read_text(encoding="utf-8").splitlines()
                sleeps = workspace / "sleeps.txt"
                self.assertEqual(result.returncode, exit_status, result.stdout + result.stderr)
                self.assertEqual(len(attempts), calls)
                if calls == 2:
                    self.assertEqual(attempts[0], attempts[1])
                    self.assertEqual(sleeps.read_text(encoding="utf-8").splitlines(), ["60"])
                    self.assertIn("Retrying Gradle once", result.stdout)
                else:
                    self.assertFalse(sleeps.exists())


if __name__ == "__main__":
    unittest.main()
