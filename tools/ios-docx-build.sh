#!/usr/bin/env bash
set -euo pipefail
src=$1
target=$2
out=$3
export PATH="$HOME/.cargo/bin:$PATH"
export DOCX_FONTS="$src/fonts"
export IPHONEOS_DEPLOYMENT_TARGET=18.0
# Xcode sets SDKROOT for its own SDK. Cargo builds host-side macros as well.
unset SDKROOT
mkdir -p "$out/docx"
cmake -DOUT="$out/docx" -P "$src/prepare.cmake"
cargo build --locked --release --target "$target" --manifest-path "$out/docx/Cargo.toml"
cp "$out/docx/target/$target/release/libxnotes_docx.a" "$out/libxnotes_docx.a"
