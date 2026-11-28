#!/usr/bin/env bash
# Runs LLM-lane test classes against an ordered list of model tiers and
# records, per attempt: result, wall time, calls, tokens, max context, cost.
#
# Tiers are given cheapest first, each as name:settings-file:price-in:price-out
# (prices in USD per 1M tokens):
#   --tier simple:/abs/qwen.yaml:0.03:0.13 --tier complex:/abs/ds.yaml:0.043:0.30 ...
#
# Routing per class:
#   - start tier = the class's entry in scripts/qa-llm-tiers.txt, else the first
#     tier (or --min-tier, whichever is higher).
#   - FAIL on the start tier -> one retry on the same tier (flake check), then
#     each higher tier once. A pass on a tier above the recorded one is written
#     to scripts/qa-llm-tiers.txt, so the next run starts the class there; a
#     passing class is also removed from scripts/qa-llm-skip.txt.
#   - a class listed in scripts/qa-llm-own-settings.txt runs with its own settings
#     file and prices on every attempt instead of the tier's (classes that need
#     specific, distinct models, e.g. ModelPickerAiTest).
#   - --max-cost <USD> stops the run before the next attempt once the summed
#     cost has reached the limit (an attempt already running is not interrupted).
#   - FAIL on every tier is reported as FAIL_ALL (with --auto-skip it is also
#     appended to the skip list; without, you decide).
#
# usage: scripts/qa-llm-usage.sh --tier <spec> [--tier <spec> ...] \
#          [--min-tier <name>] [--auto-skip] [--max-cost <USD>] [--out <dir>] [TestClass ...]
#
# Environment: QA_MAVEN_ARGS is passed on to scripts/qa.sh (e.g.
# "-Dserver.port=18090"). QA_LLM_SETTINGS_ROOT is the folder relative paths of
# qa-llm-own-settings.txt start at (default: this repository). Build the product
# first (mvn install).
#
# Without TestClass arguments every @Tag("llm") class of qa/ai-test is run
# (classes tagged "manual" or listed in scripts/qa-llm-skip.txt are skipped).
# Explicitly named classes always run. brain.log is deleted before each attempt
# and copied afterwards, so a test that never boots the brain measures as zero
# calls instead of reusing the previous class's log. Costs are computed from
# token counts and the given prices. Starts real model calls and costs money.
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SKIP_FILE="$ROOT/scripts/qa-llm-skip.txt"
TIER_FILE="$ROOT/scripts/qa-llm-tiers.txt"
OWN_FILE="$ROOT/scripts/qa-llm-own-settings.txt"
T_NAME=(); T_SET=(); T_IN=(); T_OUT=()
MIN_TIER="" ; AUTO_SKIP=0 ; OUT="" ; MAX_COST="" ; BUDGET_HIT=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tier)
      IFS=: read -r n s i o <<< "$2"
      T_NAME+=("$n"); T_SET+=("$s"); T_IN+=("$i"); T_OUT+=("$o"); shift 2;;
    --min-tier) MIN_TIER="$2"; shift 2;;
    --auto-skip) AUTO_SKIP=1; shift;;
    --max-cost) MAX_COST="$2"; shift 2;;
    --out) OUT="$2"; shift 2;;
    *) break;;
  esac
done
if [[ ${#T_NAME[@]} -eq 0 ]]; then
  sed -n '/^# usage:/,/^#          \[--min-tier/p' "$0" | sed 's/^# \{0,1\}//' >&2
  exit 2
fi
export VANCE_AITEST_CHAT_TIMEOUT_S="${VANCE_AITEST_CHAT_TIMEOUT_S:-600}"

tier_index() {  # name -> index, or -1
  local i
  for i in "${!T_NAME[@]}"; do [[ "${T_NAME[$i]}" == "$1" ]] && { echo "$i"; return; }; done
  echo -1
}
MIN_IDX=0
if [[ -n "$MIN_TIER" ]]; then
  MIN_IDX=$(tier_index "$MIN_TIER")
  [[ $MIN_IDX -lt 0 ]] && { echo "unknown --min-tier $MIN_TIER" >&2; exit 2; }
fi
recorded_idx() {  # class -> recorded tier index (0 if none/unknown)
  local t idx
  t=$(awk -v c="$1" '$1==c {print $2; exit}' "$TIER_FILE" 2>/dev/null)
  [[ -z "$t" ]] && { echo 0; return; }
  idx=$(tier_index "$t")
  [[ $idx -lt 0 ]] && idx=0
  echo "$idx"
}
upsert_tier() {  # class tierName note
  local tmp; tmp=$(mktemp)
  grep -vE "^$1( |$)" "$TIER_FILE" > "$tmp" 2>/dev/null
  echo "$1 $2 # $3 ($(date +%Y-%m-%d))" >> "$tmp"
  cat "$tmp" > "$TIER_FILE"; rm -f "$tmp"
}
drop_skip() {  # class
  local tmp; tmp=$(mktemp)
  grep -vE "^$1( |$)" "$SKIP_FILE" > "$tmp" 2>/dev/null
  cat "$tmp" > "$SKIP_FILE"; rm -f "$tmp"
}

CLASSES=("$@")
if [[ ${#CLASSES[@]} -eq 0 ]]; then
  while IFS= read -r f; do
    grep -q '@Tag("manual")' "$f" && continue
    name="$(basename "$f" .java)"
    grep -qE "^${name}( |$)" "$SKIP_FILE" 2>/dev/null && continue
    CLASSES+=("$name")
  done < <(grep -rl '@Tag("llm")' "$ROOT/qa/ai-test/src/test/java" | sort)
fi
OUT="${OUT:-$ROOT/qa/ai-test/target/llm-usage/$(date +%Y%m%d-%H%M%S)}"
mkdir -p "$OUT"
SUMMARY="$OUT/summary.tsv"
printf 'class\ttier\tattempt\tresult\tseconds\tcalls\ttokens_in\ttokens_out\tmax_context\tmax_total\tcost_usd\n' > "$SUMMARY"
cd "$ROOT" || exit 1

total_cost() {
  awk -F'\t' 'NR>1 {s+=$11} END {printf "%.6f", s+0}' "$SUMMARY"
}
over_budget() {
  [[ -n "$MAX_COST" ]] && python3 -c "import sys; sys.exit(0 if float(sys.argv[1]) >= float(sys.argv[2]) else 1)" "$(total_cost)" "$MAX_COST"
}

# attempt <class> <tier-index> <n>  -> sets RESULT; appends a summary row
attempt() {
  local c="$1" ti="$2" n="$3" start rc secs m tag settings pin pout own
  tag="$c.${T_NAME[$ti]}.$n"
  if over_budget; then BUDGET_HIT=1; RESULT=FAIL; echo "$c [${T_NAME[$ti]} #$n] not started: --max-cost $MAX_COST reached"; return; fi
  settings="${T_SET[$ti]}"; pin="${T_IN[$ti]}"; pout="${T_OUT[$ti]}"
  own=$(awk -v c="$c" '$1==c {print $2" "$3" "$4; exit}' "$OWN_FILE" 2>/dev/null)
  if [[ -n "$own" ]]; then
    read -r settings pin pout <<< "$own"
    [[ "$settings" = /* ]] || settings="${QA_LLM_SETTINGS_ROOT:-$ROOT}/$settings"
  fi
  rm -f qa/ai-test/target/ai-test/brain.log
  start=$(date +%s)
  # shellcheck disable=SC2086
  VANCE_INIT_SETTINGS_FILE="$settings" scripts/qa.sh "$c" ${QA_MAVEN_ARGS:-} > "$OUT/$tag.log" 2>&1
  rc=$?
  secs=$(( $(date +%s) - start ))
  cp qa/ai-test/target/ai-test/brain.log "$OUT/$tag.brain.log" 2>/dev/null
  RESULT=$([[ $rc -eq 0 ]] && echo PASS || echo FAIL)
  m='{"calls":0,"in":0,"out":0,"max_context":0,"max_total":0,"cost_usd":0}'
  [[ -f "$OUT/$tag.brain.log" ]] && m=$(python3 "$ROOT/scripts/llm_usage.py" "$OUT/$tag.brain.log" "$pin" "$pout" --json 2>/dev/null || echo "$m")
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$c" "${T_NAME[$ti]}" "$n" "$RESULT" "$secs" "$(python3 -c "
import json,sys; d=json.loads(sys.argv[1]); print('\t'.join(str(d[k]) for k in ('calls','in','out','max_context','max_total','cost_usd')))" "$m")" >> "$SUMMARY"
  echo "$c [${T_NAME[$ti]} #$n] $RESULT ${secs}s $m"
}

for c in "${CLASSES[@]}"; do
  rec=$(recorded_idx "$c")
  start=$rec
  [[ $MIN_IDX -gt $start ]] && start=$MIN_IDX
  passed=-1
  attempt "$c" "$start" 1
  if [[ "$RESULT" == PASS ]]; then passed=$start
  else
    attempt "$c" "$start" 2
    if [[ "$RESULT" == PASS ]]; then passed=$start
    else
      for ((t = start + 1; t < ${#T_NAME[@]}; t++)); do
        attempt "$c" "$t" 1
        [[ "$RESULT" == PASS ]] && { passed=$t; break; }
      done
    fi
  fi
  if [[ $BUDGET_HIT -eq 1 && $passed -lt 0 ]]; then
    echo "$c BUDGET_STOP"
    break
  fi
  if [[ $passed -ge 0 ]]; then
    if [[ $passed -gt $rec ]]; then
      upsert_tier "$c" "${T_NAME[$passed]}" "passed only on ${T_NAME[$passed]}"
      echo "$c -> recorded as ${T_NAME[$passed]} in scripts/qa-llm-tiers.txt"
    fi
    drop_skip "$c"
  else
    echo "$c FAIL_ALL"
    printf '%s\tall\t0\tFAIL_ALL\t0\t0\t0\t0\t0\t0\t0\n' "$c" >> "$SUMMARY"
    if [[ $AUTO_SKIP -eq 1 ]] && ! grep -qE "^$c( |$)" "$SKIP_FILE" 2>/dev/null; then
      echo "$c # failed on all tiers ($(date +%Y-%m-%d)): handle separately" >> "$SKIP_FILE"
    fi
  fi
done

python3 - "$SUMMARY" <<'PY'
import csv, sys
rows = list(csv.DictReader(open(sys.argv[1]), delimiter="\t"))
real = [r for r in rows if r["tier"] != "all"]
classes = {r["class"] for r in rows}
failed = {r["class"] for r in rows if r["result"] == "FAIL_ALL"}
passed = {r["class"] for r in real if r["result"] == "PASS"}
print("TOTAL classes=%d pass=%d fail_all=%d attempts=%d calls=%d in=%d out=%d cost=$%.4f" % (
    len(classes), len(passed), len(failed), len(real),
    sum(int(r["calls"]) for r in real), sum(int(r["tokens_in"]) for r in real),
    sum(int(r["tokens_out"]) for r in real), sum(float(r["cost_usd"]) for r in real)))
if real:
    p = max(real, key=lambda r: int(r["max_context"]))
    q = max(real, key=lambda r: int(r["max_total"]))
    print("CONTEXT max input of one call=%s (%s, %s); max input+output of one call=%s (%s, %s)" % (
        p["max_context"], p["class"], p["tier"], q["max_total"], q["class"], q["tier"]))
for tier in dict.fromkeys(r["tier"] for r in real):
    t = [r for r in real if r["tier"] == tier]
    print("  %-8s attempts=%d cost=$%.4f max_context=%d max_in+out=%d" % (
        tier, len(t), sum(float(r["cost_usd"]) for r in t),
        max(int(r["max_context"]) for r in t), max(int(r["max_total"]) for r in t)))
PY
echo "summary: $SUMMARY"
