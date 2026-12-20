#!/usr/bin/env bash
#
# Create merge locks for anime which the automatic merging missed, and update the dataset with them.
#
# Runs scripts/auto-merge-locks.py (see there for the rules of a match) and then scripts/run-reprocess.sh,
# because new merge locks only show up in the dataset after a reprocess. Run it after the weekly release and
# publish the result as a delta update. run-app.sh only calls this after a crawl if it is turned on (see "Finding
# missed merges automatically" in the README).
#
# The dataset, the merge locks and the journal are backed up first. If anything fails, all of them are
# restored, so the result of the crawl is never lost. The backup of the latest run stays in
# "auto-merge-backup" in the run directory.
#
# Usage:
#   ./run-auto-merge.sh                      # find matches, add merge locks, update and verify the dataset
#   ./run-auto-merge.sh --preview            # only log the matches, change nothing
#   ./run-auto-merge.sh --undo last          # undo the latest run and update the dataset
#   ./run-auto-merge.sh --undo <run id>|all  # undo a certain run or all of them
#   ./run-auto-merge.sh --undo-source URL    # undo only the match which contains this URL
#   MODB_RUN_DIR=/path ./run-auto-merge.sh
#
# Everything is logged to "auto-merge-logs" in the run directory, in one file per run which is named
# <year>-<week>_<date>_<time>-auto-merge-report-log.txt. It contains the output of every step and every match with
# its evidence, both the accepted ones and those which need a review. Undone matches are logged as well.
#
# This script contains NO secrets and NO host-specific values.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN_DIR="${MODB_RUN_DIR:-$HOME/modb-run}"
export MODB_RUN_DIR="$RUN_DIR"
LOG_DIR="$RUN_DIR/auto-merge-logs"
LOG="$LOG_DIR/$(date +%G-%V_%Y-%m-%d_%H-%M-%S)-auto-merge-report-log.txt"
BACKUP_DIR="$RUN_DIR/auto-merge-backup"
REVIEW_DATA_DIR="$SCRIPT_DIR/../review-data"
MATCHER=(python3 "$SCRIPT_DIR/auto-merge-locks.py")

case "${1:-}" in
    "") ACTION=(--apply) ;;
    --preview) ACTION=() ;;
    --undo|--undo-source)
        [[ $# -eq 2 ]] || { echo "error: $1 needs a value" >&2; exit 2; }
        ACTION=("$1" "$2")
        ;;
    -h|--help) sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; exit 2 ;;
esac

mkdir -p "$LOG_DIR"
REPORT="$(mktemp -t auto-merge-report.XXXXXX)"
trap 'rm -f "$REPORT"' EXIT

# Show everything on the terminal and append it to the log.
exec > >(tee -a "$LOG") 2>&1
echo "=== $(date '+%Y-%m-%d %H:%M:%S %Z') run-auto-merge.sh $*"
echo "log: $LOG"

# Runs the matcher and adds the list of matches to the log, but not to the terminal because it is very long.
run_matcher() {
    "${MATCHER[@]}" "$@" --report "$REPORT"
    cat "$REPORT" >> "$LOG"
}

if [[ "${1:-}" == "--preview" ]]; then
    run_matcher
    exit 0
fi

# A crawl writes the same files.
if pgrep -f -- '-jar modb-app\.jar' > /dev/null; then
    echo "error: modb-app is still running" >&2
    exit 1
fi

config_value() {
    sed -n 's/^[[:space:]]*'"$1"'[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$RUN_DIR/config.toml" | head -1
}
DCS_DIR="$(config_value downloadControlStateDirectory)"
OUTPUT_DIR="$(config_value outputDirectory)"
[[ -d "$DCS_DIR" && -d "$OUTPUT_DIR" ]] || { echo "error: could not resolve the directories from $RUN_DIR/config.toml" >&2; exit 1; }

DATASET_FILES=(README.md anime-offline-database-minified.json anime-offline-database-minified.json.zst anime-offline-database.jsonl anime-offline-database.jsonl.zst)
LOCK_FILES=(merge.lock auto-merge-journal.json)

number_of_entries() {
    # The first line of the *.jsonl file is the header.
    echo $(($(grep -c '' "$OUTPUT_DIR/anime-offline-database.jsonl") - 1))
}

mkdir -p "$BACKUP_DIR/dead-entries"
for f in "${DATASET_FILES[@]}"; do cp -p "$OUTPUT_DIR/$f" "$BACKUP_DIR/$f"; done
cp -p "$OUTPUT_DIR"/dead-entries/* "$BACKUP_DIR/dead-entries/"
cp -p "$DCS_DIR/merge.lock" "$BACKUP_DIR/merge.lock"
# Without a previous run there is no journal yet. Restoring an empty one is the same.
if [[ -f "$DCS_DIR/auto-merge-journal.json" ]]; then
    cp -p "$DCS_DIR/auto-merge-journal.json" "$BACKUP_DIR/auto-merge-journal.json"
else
    echo '{"runs": [], "undone": []}' > "$BACKUP_DIR/auto-merge-journal.json"
fi

FINISHED=0
restore_unless_finished() {
    rm -f "$REPORT"
    [[ "$FINISHED" -eq 1 ]] && return
    echo "error: failed, restoring the dataset and the merge locks from $BACKUP_DIR" >&2
    for f in "${LOCK_FILES[@]}"; do cp -p "$BACKUP_DIR/$f" "$DCS_DIR/$f"; done
    for f in "${DATASET_FILES[@]}"; do cp -p "$BACKUP_DIR/$f" "$OUTPUT_DIR/$f"; done
    cp -p "$BACKUP_DIR"/dead-entries/* "$OUTPUT_DIR/dead-entries/"
    echo "restored" >&2
}
trap restore_unless_finished EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

BEFORE="$(number_of_entries)"
run_matcher "${ACTION[@]}"

if cmp -s "$DCS_DIR/merge.lock" "$BACKUP_DIR/merge.lock"; then
    echo "merge.lock has not changed, the dataset is up to date"
    FINISHED=1
    exit 0
fi

# The locks are captured into review-data/ below, after everything has been checked.
"$SCRIPT_DIR/run-reprocess.sh" --no-update-review-data

# Merge locks only join or split a small number of entries. A big difference means something else is wrong.
AFTER="$(number_of_entries)"
DIFFERENCE=$((AFTER > BEFORE ? AFTER - BEFORE : BEFORE - AFTER))
echo "entries: $BEFORE -> $AFTER"
if ((DIFFERENCE * 20 > BEFORE)); then
    echo "error: the number of entries changed by more than 5%" >&2
    exit 1
fi
FINISHED=1

if [[ -d "$REVIEW_DATA_DIR" ]]; then
    for f in merge.lock checked-isolated-entries.txt; do
        cp -p "$DCS_DIR/$f" "$REVIEW_DATA_DIR/$f"
        echo "captured $f -> review-data/$f"
    done
fi
echo "done"
