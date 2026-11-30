#!/bin/bash
# The rf6 harness's stand-in for bazel, inside the image under test. container.py installs it
# twice: as PROTO_LAKE_BAZEL_CMD, for the Bazel ProtoLake starts, and as `bazel` first on
# ProtoLake's PATH, for a Bazel that a process ProtoLake started finds by name (a script's own
# `bazel run`). It records which in inv-<n>.via: protolake, or path.
#
# For every invocation it records the arguments exactly as they were passed (inv-<n>.argv,
# one per line). For an invocation that can build it then writes the rf6 aspect's salts
# (rf6/hit.txt from the command and its targets, the same in every pass; rf6/miss.txt fresh).
# It inserts the remote header x-rf6-invocation for the HTTP cache recorder and the build-event
# path (inv-<n>.bep.json) right after the command word so the caller's own options keep
# their order and the last word. In warm-up mode it appends --remote_cache= last, so no
# invocation of the warm-up pass, which fills the repository cache, reaches a remote cache.
#
# RF6_OUT and RF6_REAL are for selftest.py, which runs this file outside the image against a
# stub; the harness sets neither. Empty arrays are expanded with the + form so the file also
# runs under bash 3.2 (macOS), where set -u refuses a bare expansion of one.
set -u

out="${RF6_OUT:-/rf6-out}"
real="${RF6_REAL:-/usr/local/bin/bazel}"
run_id="${RF6_RUN:-rf6}"
pass_id="${RF6_PASS:-p}"

args=("$@")
cmd=""
at=-1
for i in "${!args[@]}"; do
    case "${args[$i]}" in
        -*) ;;
        *) cmd="${args[$i]}"; at=$i; break ;;
    esac
done

seq=$(( $(cat "$out/.seq" 2>/dev/null || echo 0) + 1 ))
echo "$seq" > "$out/.seq"
printf '%s\n' "${args[@]}" > "$out/inv-$seq.argv"
case "${0##*/}" in
    bazel) echo path > "$out/inv-$seq.via" ;;
    *) echo protolake > "$out/inv-$seq.via" ;;
esac

case "$cmd" in
    build|run|test|coverage) ;;
    *) exec "$real" "$@" ;;
esac

n=$(( $(cat "$out/.builds" 2>/dev/null || echo 0) + 1 ))
echo "$n" > "$out/.builds"
echo "$n" > "$out/inv-$seq.ordinal"

# The words after the command that are not options: the targets, and what follows "--".
words=()
for a in "${args[@]:at+1}"; do
    case "$a" in
        --) words+=("--") ;;
        -*) ;;
        *) words+=("$a") ;;
    esac
done
if [ -d rf6 ]; then
    printf '%s hit %s %s\n' "$run_id" "$cmd" "${words[*]:-}" > rf6/hit.txt
    printf '%s miss %s %s\n' "$run_id" "$pass_id" "$seq" > rf6/miss.txt
fi

extra=("--remote_header=x-rf6-invocation=$pass_id.$n" "--build_event_json_file=$out/inv-$seq.bep.json")
last=()
if [ "${RF6_MODE:-}" = warmup ]; then
    last=("--remote_cache=")
fi

new=("${args[@]:0:at+1}" "${extra[@]}")
placed=0
for a in "${args[@]:at+1}"; do
    if [ "$placed" = 0 ] && [ "$a" = "--" ]; then
        new+=(${last[@]+"${last[@]}"})
        placed=1
    fi
    new+=("$a")
done
if [ "$placed" = 0 ]; then
    new+=(${last[@]+"${last[@]}"})
fi
exec "$real" "${new[@]}"
