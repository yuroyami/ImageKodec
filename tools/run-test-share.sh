#!/usr/bin/env bash
# Runs one share of the tests of a Kotlin/Native test program, so that several processes split the
# test classes. run-shards.sh alone splits the fuzz suite only, and every process runs all other tests.
#
#   tools/run-shards.sh 4 tools/run-test-share.sh <patterns to leave out> <test program> [argument...]
#
# run-shards.sh sets IMAGEKODEC_FUZZ_SHARD=i/<count>. Share i holds every <count>-th test class,
# from class i on, so the shares of one count hold every class once.
set -euo pipefail

[ "$#" -ge 2 ] || { echo "usage: $0 <patterns to leave out> <command> [argument...]" >&2; exit 2; }
without=$1
shift
index=${IMAGEKODEC_FUZZ_SHARD%/*}
count=${IMAGEKODEC_FUZZ_SHARD#*/}

# The list has a line for each class, such as "a.b.SomeTest.", and its tests below it, indented.
list=$("$@" --ktest_list_tests | tr -d '\r')
share=$(awk -v i="$index" -v n="$count" '/^[^ ].*\.$/ { if (k++ % n == i) printf "%s%s*", (c++ ? ":" : ""), $1 }' <<< "$list")
[ -n "$share" ] || { echo "no test class in share $index of $count" >&2; exit 1; }
exec "$@" "--ktest_filter=$share-$without"
