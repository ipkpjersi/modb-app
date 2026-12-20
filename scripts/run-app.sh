#!/usr/bin/env bash
#
# Launch modb-app with the correct JDK and IPv6 JVM flags, and alert on a crash.
#
# Run it inside tmux so the JVM survives an SSH disconnect:
#   tmux new -s crawl
#   ./scripts/run-app.sh
#
# You'll be prompted for your sudo password once at startup (used for the
# `ip -6 addr` rotation), unless a NOPASSWD sudoers rule covers
# `/usr/sbin/ip -6 addr *`, in which case the prompt is skipped so the run can
# be started unattended (e.g. from cron in a detached tmux session). Stop the
# crawl with a SINGLE Ctrl+C and wait for the
# "Restored the original IPv6 address configuration." log line before assuming
# networking is back to normal. Never hard-kill it (kill -9 skips the restore).
#
# On a hard crash - the JVM exiting non-zero when it was NOT a manual Ctrl+C - an
# alert containing the tail of the run output is sent to Discord and by email. The
# same happens if the run cannot be started at all (missing JDK, config or jar). A
# manual Ctrl+C is treated as an expected stop and does NOT alert.
#
# scripts/run-auto-merge.sh looks for anime which the automatic merging missed, adds merge locks for the clear
# cases and updates the dataset. It is not part of a crawl by default, because it is meant to be run after the
# weekly release, so that its changes are published as a delta update with a delta report. It can be turned on
# for one run or permanently. If it fails, the dataset of the crawl is restored and an alert is sent:
#   ./scripts/run-app.sh --auto-merge
#   autoMergeLocksEnabled = true             # in the [modb.app] section of config.toml
#   ./scripts/run-app.sh --no-auto-merge     # turns it off for one run if config.toml turns it on
# The script is taken from the repository, MODB_REPO_DIR, which defaults to "$HOME/modb-app".
#
# Send a test alert through both channels without starting a crawl:
#   ./scripts/run-app.sh --test-alert
#
# Layout: the modb-app.jar and config.toml live in a run directory, which
# defaults to "$HOME/modb-run" and can be overridden:
#   MODB_RUN_DIR=/path/to/run-dir ./scripts/run-app.sh
#
# The Discord webhook URL is read from the MODB_DISCORD_WEBHOOK environment
# variable, or from a "discord-webhook.txt" file inside the run directory. The
# email recipient is read from MODB_ALERT_EMAIL or from "alert-email.txt" in the
# same place, and needs a working mail(1). A channel without configuration is
# skipped. Keep both files out of version control.
#
# The outcome of every alert is appended to "alerts.log" in the run directory. An
# unattended run has no terminal left to read it from once its tmux session ends.
#
# This script contains NO secrets and NO host-specific values (usernames, tokens,
# webhook URLs, IP prefixes, directories). Those are provided via the environment
# or files in the run directory at runtime.

set -euo pipefail

JAVA_HOME="${JAVA_HOME:-/opt/jdk-25}"
JAVA_BIN="$JAVA_HOME/bin/java"
RUN_DIR="${MODB_RUN_DIR:-$HOME/modb-run}"
REPO_DIR="${MODB_REPO_DIR:-$HOME/modb-app}"

# Not arguments of the app, so they must not be passed on. Without one of them config.toml decides.
AUTO_MERGE=""
case "${1:-}" in
    --auto-merge) AUTO_MERGE=1; shift ;;
    --no-auto-merge) AUTO_MERGE=0; shift ;;
esac

if [[ ! -d "$RUN_DIR" ]]; then
    echo "error: run directory not found: $RUN_DIR (set MODB_RUN_DIR)" >&2
    exit 1
fi

# Run from the run directory so config.toml and modb-app.jar are picked up there.
cd "$RUN_DIR"

# Resolve the alert targets (both optional). Environment variables win over the
# files so a one-off run can override them without editing anything on disk.
WEBHOOK_URL="${MODB_DISCORD_WEBHOOK:-}"
if [[ -z "$WEBHOOK_URL" && -f discord-webhook.txt ]]; then
    WEBHOOK_URL="$(< discord-webhook.txt)"
fi

ALERT_EMAIL="${MODB_ALERT_EMAIL:-}"
if [[ -z "$ALERT_EMAIL" && -f alert-email.txt ]]; then
    ALERT_EMAIL="$(< alert-email.txt)"
fi

ALERT_ATTEMPTS=5
ALERT_RETRY_DELAY_SECONDS=20

# Print an alert result and keep it in alerts.log. Never pass the webhook URL or
# the email address to this function.
log_alert() {
    local line
    line="$(date '+%Y-%m-%d %H:%M:%S %Z') $*"
    echo "$line" >&2
    echo "$line" >> alerts.log || true
}

# Run a send function until it succeeds. A crash ends with the IPv6 configuration
# being restored, so the network may need a moment before an alert gets through.
send_with_retry() {
    local channel="$1" attempt result
    shift

    for ((attempt = 1; attempt <= ALERT_ATTEMPTS; attempt++)); do
        if result="$("$@" 2>&1)"; then
            log_alert "$channel alert sent (attempt $attempt)."
            return 0
        fi
        log_alert "$channel alert failed (attempt $attempt of $ALERT_ATTEMPTS): ${result:-no output}"
        if ((attempt < ALERT_ATTEMPTS)); then
            sleep "$ALERT_RETRY_DELAY_SECONDS"
        fi
    done

    return 1
}

send_discord() {
    local content="$1" payload
    payload="$(jq -n --arg c "$content" '{content:$c}')" || return 1
    curl -sS --fail --max-time 15 -o /dev/null -H 'Content-Type: application/json' \
        --data-binary "$payload" "$WEBHOOK_URL"
}

send_email() {
    local subject="$1" body="$2"
    printf '%s\n' "$body" | mail -s "$subject" "$ALERT_EMAIL"
}

# Send an alert to every configured channel. One failing channel never keeps the
# other from being tried.
notify() {
    local title="$1" details="$2" output="$3"
    local pids=()

    if [[ -n "$WEBHOOK_URL" ]]; then
        # Keep only the end of the output so the message stays under Discord's
        # 2000 character limit (leaving headroom for the surrounding text).
        local short="$output"
        if ((${#short} > 1500)); then
            short="${short: -1500}"
        fi
        send_with_retry "Discord" send_discord \
            "$(printf ':rotating_light: **%s**\n%s\n```\n%s\n```' "$title" "$details" "$short")" &
        pids+=("$!")
    else
        log_alert "No Discord webhook configured (MODB_DISCORD_WEBHOOK or discord-webhook.txt), skipping."
    fi

    if [[ -n "$ALERT_EMAIL" ]]; then
        send_with_retry "Email" send_email "[$(hostname)] $title" \
            "$(printf '%s\n\n%s\n' "$details" "$output")" &
        pids+=("$!")
    else
        log_alert "No alert email configured (MODB_ALERT_EMAIL or alert-email.txt), skipping."
    fi

    local pid failed=0
    for pid in ${pids[@]+"${pids[@]}"}; do
        wait "$pid" || failed=1
    done

    return "$failed"
}

# Alert about a crashed run with the tail of the captured run output.
notify_crash() {
    local status="$1" logfile="$2"

    # Strip the carriage returns and the header/footer lines that script(1) adds.
    local tail_txt
    tail_txt="$(tr -d '\r' < "$logfile" 2>/dev/null | grep -vE '^Script (started|done) on ' | tail -n 60 || true)"

    notify "modb-app crashed" \
        "$(printf 'host: %s\nexit status: %s\ntime: %s' "$(hostname)" "$status" "$(date '+%Y-%m-%d %H:%M:%S %Z')")" \
        "$tail_txt" || true
}

if [[ "${1:-}" == "--test-alert" ]]; then
    notify "modb-app TEST alert" \
        "$(printf 'host: %s\ntime: %s' "$(hostname)" "$(date '+%Y-%m-%d %H:%M:%S %Z')")" \
        "This is only a test. No run crashed."
    exit
fi

# Abort before the crawl could start. Alerts as well, since nobody is watching the
# terminal of an unattended run.
die() {
    echo "error: $1" >&2
    notify "modb-app could not be started" "host: $(hostname)" "$1" || true
    exit 1
}

[[ -x "$JAVA_BIN" ]] || die "no JDK at $JAVA_BIN (set JAVA_HOME or install JDK 25)"
[[ -f config.toml ]] || die "config.toml not found in $RUN_DIR"
[[ -f modb-app.jar ]] || die "modb-app.jar not found in $RUN_DIR"

# Track manual interruption so a deliberate stop is not reported as a crash.
#
# This trap only covers a signal aimed at THIS script (e.g. `kill %1`). It does NOT catch a typed Ctrl+C:
# script(1) below puts the terminal into raw mode, so the ^C is forwarded as a byte into the inner pty and
# raises SIGINT there, reaching the JVM only - this shell never sees the signal. That case is recognised
# from the JVM's exit status instead, see STOPPED_BY_SIGNAL below.
INTERRUPTED=0
trap 'INTERRUPTED=1' INT TERM

# Capture the run output so it can be attached to a crash alert, while still
# streaming it to the terminal. Kept on any unclean exit, discarded on a clean one.
#
# It used to be removed unconditionally, which cost an investigation: on 2026-10-16 run 3 stopped mid-crawl
# at 2,057 of 15,454 entries with no error in the app's own log and no JVM crash file, and this capture - the
# only record of what the JVM wrote to the console on its way out - had already been deleted by the time
# anyone looked.
#
# Discarded for a clean exit and for a deliberate stop (130/143, see STOPPED_BY_SIGNAL below), because those
# need no post-mortem and would otherwise leave a file behind on every Ctrl+C. STATUS is set only after
# script(1) returns, so an empty STATUS means the shell died earlier: unclean, so keep the file.
CAPTURE="$(mktemp -t modb-app.XXXXXX.log)"
KEPT_CAPTURE_DIR="$(dirname "$0")"
keep_or_discard_capture() {
    case "${STATUS:-unset}" in
        0|130|143)
            rm -f "$CAPTURE"
            return
            ;;
    esac

    local kept
    kept="$KEPT_CAPTURE_DIR/console-$(date +%Y%m%d-%H%M%S)-exit${STATUS:-unknown}.log"
    if mv "$CAPTURE" "$kept" 2>/dev/null; then
        printf 'Console output of this run kept at %s\n' "$kept" >&2
    fi
}
trap keep_or_discard_capture EXIT

# Run the JVM under a pseudo-terminal via script(1), not a pipe. The app shells
# out to `sudo` for the IPv6 rotation; piping the JVM's stdout/stderr would leave
# sudo without a tty on those fds, so it could not disable echo and would print
# the typed password. script(1) gives the child a real pty (sudo hides the
# password) while still capturing all console output to CAPTURE for the crash
# alert. errexit is lifted so a non-zero exit does not abort before we can react;
# `-e` makes script return the child's own exit status.
set +e
run_cmd="$(printf '%q ' "$JAVA_BIN" \
    -Djava.net.preferIPv6Addresses=true \
    -Djava.net.preferIPv4Stack=false \
    -jar modb-app.jar "$@")"
script -q -e -c "$run_cmd" "$CAPTURE"
STATUS=$?
set -e

# A process killed by a signal exits with 128 + signal number. 130 (SIGINT) is the documented single Ctrl+C
# stop, and 143 (SIGTERM) is an equally deliberate `kill`. Neither is a crash, and neither reaches the trap
# above when the JVM runs under script(1) - so they have to be recognised here or every manual stop pages you.
# A hard kill -9 (137) still alerts: it skips the JVM's shutdown hook, so the IPv6 restore did not run.
STOPPED_BY_SIGNAL=0
if [[ "$STATUS" -eq 130 || "$STATUS" -eq 143 ]]; then
    STOPPED_BY_SIGNAL=1
fi

if [[ "$STATUS" -ne 0 && "$INTERRUPTED" -eq 0 && "$STOPPED_BY_SIGNAL" -eq 0 ]]; then
    notify_crash "$STATUS" "$CAPTURE"
fi

# A problem in here never changes the exit status, because the crawl itself was successful.
if [[ "$STATUS" -eq 0 ]]; then
    if [[ -z "$AUTO_MERGE" ]] && grep -qE '^[[:space:]]*autoMergeLocksEnabled[[:space:]]*=[[:space:]]*true' config.toml; then
        AUTO_MERGE=1
    fi
    if [[ "$AUTO_MERGE" != 1 ]]; then
        echo "Not looking for missed merges. Run scripts/run-auto-merge.sh after the weekly release."
    else
        echo "Looking for missed merges ..."
        MERGE_OUTPUT="$(mktemp -t modb-auto-merge.XXXXXX.log)"
        # Like above, a manual Ctrl+C does not alert. run-auto-merge.sh restores everything in that case too.
        if ! MODB_RUN_DIR="$RUN_DIR" "$REPO_DIR/scripts/run-auto-merge.sh" 2>&1 | tee "$MERGE_OUTPUT" && [[ "$INTERRUPTED" -eq 0 ]]; then
            notify "modb-app finished, but the automatic merge locks failed" \
                "$(printf 'host: %s\ntime: %s\nThe dataset of the crawl is still usable.' "$(hostname)" "$(date '+%Y-%m-%d %H:%M:%S %Z')")" \
                "$(tail -n 40 "$MERGE_OUTPUT")" || true
        fi
        rm -f "$MERGE_OUTPUT"
    fi
fi

exit "$STATUS"
