#!/usr/bin/env bash
set -euo pipefail

source_dir=$(cd "$(dirname "$0")" && pwd)
work=/build
sdk=/out/ortools
mkdir -p "$work/sources" /out/bin /out/licenses
export GIT_TERMINAL_PROMPT=0
export GIT_CONFIG_COUNT=2 GIT_CONFIG_KEY_0=credential.helper GIT_CONFIG_VALUE_0=
export GIT_CONFIG_KEY_1=http.version GIT_CONFIG_VALUE_1=HTTP/1.1

while IFS=$'\t' read -r component repository tag commit; do
  case "$component" in json|httplib) continue ;; esac
  git init -q "$work/sources/$component"
  repo=(git -C "$work/sources/$component")
  "${repo[@]}" fetch -q --depth=1 "$repository" "$commit" ||
    "${repo[@]}" fetch -q --depth=1 "$repository" "refs/tags/$tag"
  "${repo[@]}" checkout -q --detach FETCH_HEAD
  test "$("${repo[@]}" rev-parse HEAD)" = "$commit"
done < "$source_dir/sources.tsv"

patch_dependency() {
  git -C "$work/sources/$1" apply --ignore-whitespace "$work/sources/ortools/patches/$2"
}
patch_dependency absl abseil-cpp-20250814.1.patch
patch_dependency protobuf protobuf-v33.1.patch
patch_dependency re2 re2-2025-08-12.patch
patch_dependency eigen3 eigen3-3.4.0.patch
git -C "$work/sources/ortools" apply "$source_dir/gurobi-off.patch"

cross=()
protoc=()
if [[ "$BUILDARCH" != "$TARGETARCH" ]]; then
  case "$TARGETARCH" in
    amd64) triplet=x86_64-linux-gnu; emulator=qemu-x86_64 ;;
    arm64) triplet=aarch64-linux-gnu; emulator=qemu-aarch64 ;;
    *) exit 1 ;;
  esac
  case "$BUILDARCH" in
    arm64) protoc_arch=aarch_64; protoc_hash=6018147740548e0e0f764408c87f4cd040e6e1c1203e13aeacaf811892b604f3 ;;
    amd64) protoc_arch=x86_64; protoc_hash=f3340e28a83d1c637d8bafdeed92b9f7db6a384c26bca880a6e5217b40a4328b ;;
    *) exit 1 ;;
  esac
  mkdir -p "$work/host-tools"
  curl -fsSL --retry 3 "https://github.com/protocolbuffers/protobuf/releases/download/v33.1/protoc-33.1-linux-$protoc_arch.zip" \
    -o "$work/protoc.zip"
  printf '%s  %s\n' "$protoc_hash" "$work/protoc.zip" | sha256sum -c -
  unzip -q "$work/protoc.zip" bin/protoc -d "$work/host-tools"
  protoc=(-DOR_TOOLS_PROTOC_EXECUTABLE="$work/host-tools/bin/protoc")
  target_lib="/target-deps/usr/lib/$triplet"
  cat > "$work/toolchain.cmake" <<EOF
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR ${triplet%%-*})
set(CMAKE_C_COMPILER $triplet-gcc)
set(CMAKE_CXX_COMPILER $triplet-g++)
set(CMAKE_CROSSCOMPILING_EMULATOR $emulator)
set(CMAKE_FIND_ROOT_PATH /target-deps /usr/$triplet)
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_EXE_LINKER_FLAGS_INIT "-Wl,-rpath-link,$target_lib")
set(ZLIB_LIBRARY $target_lib/libz.so CACHE FILEPATH "Target zlib")
set(ZLIB_INCLUDE_DIR /target-deps/usr/include CACHE PATH "Target zlib headers")
set(BZIP2_LIBRARY_RELEASE $target_lib/libbz2.so CACHE FILEPATH "Target Bzip2")
set(BZIP2_INCLUDE_DIR /target-deps/usr/include CACHE PATH "Target Bzip2 headers")
EOF
  export QEMU_LD_PREFIX="/usr/$triplet" QEMU_SET_ENV="LD_LIBRARY_PATH=$work/ortools/lib:$target_lib"
  cross=(-DCMAKE_TOOLCHAIN_FILE="$work/toolchain.cmake")
fi

cmake -S "$work/sources/ortools" -B "$work/ortools" -G Ninja \
  "${cross[@]}" "${protoc[@]}" -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$sdk" \
  -DBUILD_SHARED_LIBS=ON -DBUILD_CXX=ON -DBUILD_DEPS=OFF -DBUILD_ZLIB=OFF -DBUILD_BZip2=OFF \
  -DBUILD_absl=ON -DBUILD_Protobuf=ON -DBUILD_re2=ON -DBUILD_Eigen3=ON \
  -DBUILD_SAMPLES=OFF -DBUILD_EXAMPLES=OFF -DBUILD_TESTING=OFF -DBUILD_FLATZINC=OFF -DBUILD_MATH_OPT=OFF \
  -DBUILD_PYTHON=OFF -DBUILD_JAVA=OFF -DBUILD_DOTNET=OFF \
  -DUSE_SCIP=OFF -DUSE_COINOR=OFF -DUSE_HIGHS=OFF -DUSE_PDLP=OFF -DUSE_GLPK=OFF \
  -DUSE_GUROBI=OFF -DUSE_CPLEX=OFF -DUSE_XPRESS=OFF -DUSE_GLOP=ON \
  -DFETCHCONTENT_FULLY_DISCONNECTED=ON \
  -DFETCHCONTENT_SOURCE_DIR_ABSL="$work/sources/absl" -DFETCHCONTENT_SOURCE_DIR_PROTOBUF="$work/sources/protobuf" \
  -DFETCHCONTENT_SOURCE_DIR_RE2="$work/sources/re2" -DFETCHCONTENT_SOURCE_DIR_EIGEN3="$work/sources/eigen3"
cmake --build "$work/ortools" --parallel "${OPTIMIZER_BUILD_JOBS:-2}"
cmake --install "$work/ortools"

cmake -S "$source_dir" -B "$work/service" -G Ninja "${cross[@]}" -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_PREFIX_PATH="$sdk" -DCMAKE_INSTALL_PREFIX=/out/bin
cmake --build "$work/service" --parallel "${OPTIMIZER_BUILD_JOBS:-2}"
cmake --install "$work/service"

for component in ortools absl protobuf re2; do
  cp "$work/sources/$component/LICENSE" "/out/licenses/$component.txt"
done
mkdir -p /out/licenses/eigen3
cp "$work/sources/eigen3/"COPYING.* /out/licenses/eigen3/
cp "$work/service/_deps/json-src/LICENSE.MIT" /out/licenses/json.txt
curl -fsSL --retry 3 https://raw.githubusercontent.com/yhirose/cpp-httplib/7800c3dc5b33285cbb18baa5998de4ff7ef63515/LICENSE \
  -o /out/licenses/httplib.txt
printf '%s  %s\n' 4b45cbe16d7b71b89ae6127e26e0d90a029198ca5e958ad8e3d0b8bbed364d8b /out/licenses/httplib.txt | sha256sum -c -
cp "$source_dir/sources.tsv" /out/sources.tsv
