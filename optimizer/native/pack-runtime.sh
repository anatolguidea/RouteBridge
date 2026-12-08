#!/bin/sh
set -eu

cd /app
mkdir -p lib
cp /build/bin/routebridge-optimizer /build/bin/routebridge-optimize .
cp -r /build/licenses .
cp /build/sources.tsv .

linkage=$(mktemp)
dependencies=$(mktemp)
trap 'rm -f "$linkage" "$dependencies"' EXIT
LD_LIBRARY_PATH=/build/ortools/lib LD_TRACE_LOADED_OBJECTS=1 ./routebridge-optimize > "$linkage"
if grep -q 'not found' "$linkage"; then
  cat "$linkage" >&2
  exit 1
fi
awk '$2 == "=>" && $3 ~ /^\/build\/ortools\/lib\// {print $1, $3}' "$linkage" > "$dependencies"
test -s "$dependencies"

record() {
  hash=$(sha256sum "$1")
  printf '%s\t%s\t%s\n' "$1" "$2" "${hash%% *}"
}
{
  record routebridge-optimizer routebridge
  record routebridge-optimize routebridge
  while read -r name file; do
    case "$name" in
      libortools.so.*) component=ortools ;;
      libabsl_*.so.*) component=absl ;;
      libprotobuf.so.*|libutf8_validity.so.*|libutf8_range.so.*) component=protobuf ;;
      libre2.so.*) component=re2 ;;
      *) printf 'Unknown native library %s\n' "$name" >&2; exit 1 ;;
    esac
    cp "$file" "lib/$name"
    record "lib/$name" "$component"
  done < "$dependencies"
} > native-files.tsv

for bin in routebridge-optimizer routebridge-optimize; do
  LD_TRACE_LOADED_OBJECTS=1 "./$bin" > "$linkage"
  if grep -Eq 'not found|/build/' "$linkage"; then
    cat "$linkage" >&2
    exit 1
  fi
done
