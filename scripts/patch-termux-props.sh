#!/usr/bin/env bash
# Rewrite the Termux app package name in a termux-packages checkout so every
# package is built with our own prefix (/data/data/<package>/files/usr).
# Usage: patch-termux-props.sh <termux-packages-dir> <package-name>
set -euo pipefail

dir="${1:?termux-packages dir}"
pkg="${2:?new package name, e.g. com.codeclou.xampp}"
props="$dir/scripts/properties.sh"

if ! [[ "$pkg" =~ ^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$ ]]; then
	echo "invalid Android package name: $pkg" >&2
	exit 1
fi

grep -q '^TERMUX_APP__PACKAGE_NAME="com.termux"$' "$props" || {
	echo "TERMUX_APP__PACKAGE_NAME line not found in $props (upstream changed?)" >&2
	exit 1
}

sed -i.bak "s|^TERMUX_APP__PACKAGE_NAME=\"com.termux\"\$|TERMUX_APP__PACKAGE_NAME=\"$pkg\"|" "$props"
rm -f "$props.bak"
grep -n '^TERMUX_APP__PACKAGE_NAME=' "$props"
