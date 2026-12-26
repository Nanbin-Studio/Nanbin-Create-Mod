#!/usr/bin/env bash
# 一键构建全部 MC 版本 x fabric/forge 的发布 jar。
# 用法: ./build-all.sh [额外的 gradle 参数]
# 产物: build/release/Nanbin-<版本>+<MC版本>+<加载器>+mtr4.jar
# 并发数可用环境变量 NANBIN_MAX_WORKERS 调整（默认 2，16G 内存机器较稳）。
set -euo pipefail
cd "$(dirname "$0")"
MAX_WORKERS="${NANBIN_MAX_WORKERS:-2}"
echo "[build-all] 构建全部版本，并发 ${MAX_WORKERS} ..."
./gradlew --console=plain --max-workers="${MAX_WORKERS}" buildAll "$@"
echo "[build-all] 全部版本构建完成，产物在 build/release/。"
