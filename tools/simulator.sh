#!/usr/bin/env bash
# Prints the identifier of an installed simulator whose name starts with <name>, such as "Apple TV".
# It need not be booted: `xcrun simctl spawn --standalone` runs a program in one that is not.
#
#   tools/simulator.sh <name>
set -euo pipefail

[ "$#" -eq 1 ] || { echo "usage: $0 <name>" >&2; exit 2; }
id=$(xcrun simctl list devices available | sed -nE "s/^ +$1.*\(([0-9A-F]{8}(-[0-9A-F]{4}){3}-[0-9A-F]{12})\).*/\1/p" | sed -n 1p)
[ -n "$id" ] || { echo "::error::no $1 simulator on this runner" >&2; exit 1; }
echo "$id"
