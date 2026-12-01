#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'EOF' >&2
Usage: run_android_checks.sh --lane <jvm|full|build> [options]

Run the shared Android Gradle task set for the given lane.

Options:
  --lane <lane>         required: select jvm, full, or build
  --task <task>         add a Gradle task (required for the build lane)
  --unit-tests          add :app:testDebugUnitTest
  --lint                add :app:lintDebug
  --instrumentation     also compile Android instrumentation tests
  --continue            pass --continue to Gradle so the build doesn't stop on first failure
  --profile             pass --profile to Gradle (generates build reports)
  --console <mode>      pass --console=<mode> to Gradle (e.g. plain)

The runner always passes --stacktrace and --no-daemon.
EOF
    exit 2
}

LANE=""
INSTRUMENTATION=false
RUN_UNIT_TESTS=false
RUN_LINT=false
CONTINUE_FLAG=""
PROFILE_FLAG=""
CONSOLE_FLAG=""
CUSTOM_TASKS=()

while [[ $# -gt 0 ]]; do
    case "$1" in
        --lane)
            [[ $# -ge 2 ]] || usage
            LANE="$2"
            shift 2
            ;;
        --task)
            [[ $# -ge 2 ]] || usage
            CUSTOM_TASKS+=("$2")
            shift 2
            ;;
        --unit-tests) RUN_UNIT_TESTS=true; shift ;;
        --lint) RUN_LINT=true; shift ;;
        --instrumentation) INSTRUMENTATION=true; shift ;;
        --continue) CONTINUE_FLAG="--continue"; shift ;;
        --profile) PROFILE_FLAG="--profile"; shift ;;
        --console)
            [[ $# -ge 2 ]] || usage
            CONSOLE_FLAG="--console=$2"
            shift 2
            ;;
        *) usage ;;
    esac
done

tasks=()
case "$LANE" in
    jvm)
        # Lint is opt-in here (--lint); the full lane still runs it.
        tasks=(":app:testDebugUnitTest")
        ;;
    full)
        tasks=(":app:assembleDebug" ":app:testDebugUnitTest" ":app:lintDebug")
        ;;
    build)
        if (( ${#CUSTOM_TASKS[@]} == 0 )); then
            echo "run_android_checks.sh: build lane requires at least one --task" >&2
            exit 2
        fi
        tasks=("${CUSTOM_TASKS[@]}")
        ;;
    *)
        echo "run_android_checks.sh: invalid lane '$LANE' (expected jvm, full, or build)" >&2
        exit 2
        ;;
esac

if [[ "$RUN_UNIT_TESTS" == "true" ]]; then
    tasks+=(":app:testDebugUnitTest")
fi
if [[ "$RUN_LINT" == "true" ]]; then
    tasks+=(":app:lintDebug")
fi
if [[ "$INSTRUMENTATION" == "true" ]]; then
    tasks+=(":app:compileDebugAndroidTestKotlin" ":app:compileDebugAndroidTestJavaWithJavac")
fi

gradle_flags=("--stacktrace" "--no-daemon")
[[ -n "$CONTINUE_FLAG" ]] && gradle_flags+=("$CONTINUE_FLAG")
[[ -n "$PROFILE_FLAG" ]] && gradle_flags+=("$PROFILE_FLAG")
[[ -n "$CONSOLE_FLAG" ]] && gradle_flags+=("$CONSOLE_FLAG")

chmod +x ./gradlew
echo "run_android_checks.sh: lane=$LANE tasks=${tasks[*]}"
if [[ "${GITHUB_ACTIONS:-}" != "true" ]]; then
    exec ./gradlew "${tasks[@]}" "${gradle_flags[@]}"
fi

log_file="$(mktemp)"
trap 'rm -f -- "$log_file"' EXIT

if ./gradlew "${tasks[@]}" "${gradle_flags[@]}" 2>&1 | tee "$log_file"; then
    exit 0
else
    statuses=("${PIPESTATUS[@]}")
fi
if (( statuses[1] != 0 )); then
    exit "${statuses[1]}"
fi

# Read Gradle's single-failure summary, not incidental task output or stack traces.
# Require every branch of the reported cause tree to end in a Maven Central 429.
if (( statuses[0] != 1 )) || ! awk '
    /^FAILURE: Build failed with an exception\.$/ { single_failure++ }
    /^\* What went wrong:$/ { summary_count++; in_summary = 1; next }
    /^\* (Try|Exception is|Get more help at):/ { in_summary = 0 }
    in_summary && !/^[[:space:]]*$/ {
        if (needs_cause && in_resolution && match($0, /^[[:space:]]+Required by:$/) &&
            RLENGTH - length("Required by:") > previous_depth) {
            required_by_indent = RLENGTH - length("Required by:")
            next
        }
        if (required_by_indent && match($0, /^[[:space:]]+(project |buildscript of )/)) {
            match($0, /^[[:space:]]+/)
            if (RLENGTH > required_by_indent) next
        }
        required_by_indent = 0
        depth = -1
        message = $0
        if (match(message, /^[[:space:]]*> /)) {
            depth = RLENGTH - 2
            message = substr(message, RLENGTH + 1)
        }
        if (needs_cause && depth <= previous_depth) unexpected_error = 1
        if (in_resolution && depth <= resolution_depth) in_resolution = 0
        previous_depth = depth
        if (in_resolution && depth >= 0 &&
            message ~ /^Could not (GET|HEAD) \047https:\/\/repo\.maven\.apache\.org\/maven2\/[^\047]+\047\. Received status code 429 from server:/) {
            rate_limit = 1
            needs_cause = 0
        } else if (message ~ /^Could not (resolve|download) /) {
            if (!in_resolution) resolution_depth = depth
            in_resolution = needs_cause = 1
        } else if (message ~ /^Could not get resource / ||
                   (depth == -1 && message ~ /^(A problem occurred (configuring|evaluating) |Execution failed for task )/)) {
            needs_cause = 1
        } else {
            unexpected_error = 1
        }
    }
    END {
        exit !(single_failure == 1 && summary_count == 1 &&
               rate_limit && !needs_cause && !unexpected_error)
    }
' "$log_file"; then
    exit "${statuses[0]}"
fi

echo "::warning::Maven Central returned HTTP 429 while resolving dependencies. Retrying Gradle once in 60 seconds."
sleep 60
./gradlew "${tasks[@]}" "${gradle_flags[@]}"
