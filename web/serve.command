#!/bin/bash
# 双击运行，或终端执行 ./serve.command
cd "$(dirname "$0")" || exit 1
PORT=8080
echo "web 客户端：http://localhost:${PORT}"
echo "（必须用 localhost，WebCodecs 只在安全上下文里可用）"
echo "按 Ctrl+C 停止"
exec python3 -m http.server "$PORT"
