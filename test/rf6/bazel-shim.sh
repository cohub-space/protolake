#!/bin/bash
# The rf6 harness's stand-in for bazel (PROTO_LAKE_BAZEL_CMD), inside the image under test.
#
# For every invocation ProtoLake makes it records the arguments exactly as ProtoLake passed
# them (inv-<n>.argv, one per line). For an invocation that can build it then writes the
# rf6 aspect's salts (rf6/hit.txt from the command and its targets, the same in every pass;
# rf6/miss.txt fresh), tags the invocation's cache requests with x-rf6-invocation and writes
# its build events (inv-<n>.bep.json), both right after the command word so ProtoLake's own
# options keep their order and the last word. In warm-up mode it appends --remote_cache= last,
# so the warm-up pass, which fills the repository cache, reaches no cache at all.
set -u

out=/rf6-out
real=/usr/local/bin/bazel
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

extra=("--remote_cache_header=x-rf6-invocation=$pass_id.$n" "--build_event_json_file=$out/inv-$seq.bep.json")
last=()
if [ "${RF6_MODE:-}" = warmup ]; then
    last=("--remote_cache=")
fi

new=("${args[@]:0:at+1}" "${extra[@]}")
placed=0
for a in "${args[@]:at+1}"; do
    if [ "$placed" = 0 ] && [ "$a" = "--" ]; then
        new+=("${last[@]}")
        placed=1
    fi
    new+=("$a")
done
if [ "$placed" = 0 ]; then
    new+=("${last[@]}")
fi
exec "$real" "${new[@]}"
