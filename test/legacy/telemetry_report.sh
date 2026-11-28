#!/usr/bin/env bash
#
# Prints the state of the usage report Aspect's tools_telemetry wrote in a
# lake's Bazel output base, on one line, and exits by it:
#
#   REPORT {}            0  one report.json, an empty JSON object: nothing collected
#   REPORT full <json>   1  one report.json, an object holding tools_telemetry
#   REPORT absent        3  the output base holds no report repository
#   REPORT unread <why>  2  anything else: no such volume, a Docker error, more
#                           than one report, an empty file, bytes that are not
#                           JSON, any other JSON value
#
# Usage: telemetry_report.sh <volume> <image>   the output base a protolakew run
#                                                left in a Docker volume, read in
#                                                a throwaway container of <image>
#        telemetry_report.sh --file <path>       a report.json on this host
#
# rules_js brings tools_telemetry into every lake; its repository rule writes
# external/<repo>aspect_tools_telemetry_report/report.json, then posts it unless
# DO_NOT_TRACK is set. Only {} passes: an answer this script cannot read is
# never taken for one. It starts no Bazel, and its container has no network.
# Runs under macOS's bash 3.2 and on Linux.

set -u

say() { echo "REPORT $*"; }
unread() { say "unread $*"; exit 2; }

# The report as a jq answer on one line: "empty", "full <json>" or "other <what>".
JUDGE='if length == 1 and .[0] == {} then "empty"
elif length == 1 and (.[0] | type) == "object" and (.[0] | has("tools_telemetry")) then "full " + (.[0] | tojson)
elif length != 1 then "other \(length) JSON values"
else "other a JSON \(.[0] | type)" + (if (.[0] | type) == "object" then " with keys \(.[0] | keys | tojson)" else "" end)
end'

judge() {
    local file="$1" answer rc bytes
    [ -s "$file" ] || unread "empty report file"
    command -v jq >/dev/null 2>&1 || unread "jq not found"
    answer=$(jq -s -r "$JUDGE" < "$file" 2>/dev/null)
    rc=$?
    [ $rc -eq 0 ] || unread "not JSON (jq exit $rc)"
    case "$answer" in
        *$'\n'*) unread "jq answered on more than one line" ;;
        empty)
            # jq's parser is laxer than the rule's encoder: take {} only in the
            # bytes json.encode_indent writes, give or take JSON whitespace.
            bytes=$(LC_ALL=C tr -d ' \t\r\n' < "$file" | od -An -tx1 | tr -d ' \n')
            [ "$bytes" = "7b7d" ] || unread "an empty object in other bytes ($bytes)"
            say "{}"
            exit 0
            ;;
        "full "*) say "$answer"; exit 1 ;;
        "other "*) unread "not an empty object or a report: ${answer#other }" ;;
        *) unread "jq gave an answer this script does not know" ;;
    esac
}

# In the container: count the report repositories, then print the one report.
# A report repository without a readable report.json, or an output base it
# cannot list, is an error, never "no report".
PROBE='[ -d /ob ] && [ -r /ob ] && [ -x /ob ] || exit 6
if [ -e /ob/external ] || [ -L /ob/external ]; then
    [ -d /ob/external ] && [ -r /ob/external ] && [ -x /ob/external ] || exit 6
fi
set -- /ob/external/*aspect_tools_telemetry_report
if [ "$#" -eq 1 ] && [ ! -e "$1" ] && [ ! -L "$1" ]; then echo "COUNT 0"; exit 0; fi
echo "COUNT $#"
[ "$#" -eq 1 ] || exit 0
[ -d "$1" ] && [ -x "$1" ] || exit 7
[ -f "$1/report.json" ] && [ -r "$1/report.json" ] || exit 8
exec cat "$1/report.json"'

read_volume() {
    local volume="$1" image="$2" found rc header
    # A name Docker would not take as a volume (a path, an option) is refused:
    # `docker run -v` would bind-mount a path.
    case "$volume" in
        ""|[!A-Za-z0-9]*|*[!A-Za-z0-9_.-]*) unread "not a volume name: '$volume'" ;;
    esac
    case "$image" in ""|-*) unread "not an image: '$image'" ;; esac
    command -v docker >/dev/null 2>&1 || unread "docker not found"
    # `docker run -v` would create a missing volume and read it as empty.
    found=$(docker volume inspect --format '{{.Name}}' "$volume" 2>&1)
    rc=$?
    [ $rc -eq 0 ] || unread "no such volume $volume (docker volume inspect exit $rc: $(echo "$found" | head -n 1))"
    [ "$found" = "$volume" ] || unread "docker volume inspect $volume answered '$(echo "$found" | head -n 1)'"

    TMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/telemetry_report.XXXXXX") || unread "mktemp failed"
    trap 'rm -f "$TMP_DIR/out" "$TMP_DIR/err" "$TMP_DIR/report.json"; rmdir "$TMP_DIR"' EXIT
    docker run --rm --pull never --network none --entrypoint /bin/sh \
        -v "$volume:/ob:ro" "$image" -c "$PROBE" > "$TMP_DIR/out" 2> "$TMP_DIR/err"
    rc=$?
    case $rc in
        0) ;;
        6) unread "the output base in $volume cannot be listed" ;;
        7) unread "the report repository in $volume is not a searchable directory" ;;
        8) unread "the report repository in $volume holds no readable report.json" ;;
        *) unread "docker run exit $rc: $(head -n 1 "$TMP_DIR/err")" ;;
    esac
    header=$(head -n 1 "$TMP_DIR/out")
    case "$header" in
        "COUNT 0")
            [ "$(tail -n +2 "$TMP_DIR/out" | wc -c | tr -d ' ')" = 0 ] || unread "the probe printed more than its count"
            say "absent"
            exit 3
            ;;
        "COUNT 1")
            tail -n +2 "$TMP_DIR/out" > "$TMP_DIR/report.json"
            judge "$TMP_DIR/report.json"
            ;;
        "COUNT "[0-9]*) unread "${header#COUNT } report repositories in $volume" ;;
        *) unread "the probe's answer is not a count: '$header'" ;;
    esac
}

if [ $# -eq 2 ] && [ "$1" = "--file" ]; then
    [ -e "$2" ] || unread "no such file: $2"
    [ -f "$2" ] || unread "not a regular file: $2"
    [ -r "$2" ] || unread "cannot read $2"
    judge "$2"
elif [ $# -eq 2 ]; then
    read_volume "$1" "$2"
else
    unread "usage: telemetry_report.sh <volume> <image> | --file <path>"
fi
# judge and read_volume exit with the answer; reaching here is a bug.
unread "no answer"
