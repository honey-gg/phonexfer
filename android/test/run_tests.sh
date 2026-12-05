#!/bin/bash
# 端到端验证：桌面 JVM 跑 Proto，对着真实 phonexfer 服务端跑三种场景。
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SENTINEL="$HERE/sentinel/ProtoTest.class"
WORK="$(mktemp -d)"
SAVE="$WORK/recv"
PORT=18277
BASE="http://127.0.0.1:$PORT"

JAVA="/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java"
JAVAC="/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/javac"
[ -x "$JAVA" ] || JAVA="$(command -v java)"
[ -x "$JAVAC" ] || JAVAC="$(command -v javac)"

echo "== 编译 ProtoTest（纯 JVM，不含 android 依赖）"
mkdir -p "$HERE/sentinel"
"$JAVAC" -nowarn -encoding UTF-8 -d "$HERE/sentinel" \
  "$ROOT/src/local/phonexfer/app/Proto.java" "$HERE/ProtoTest.java" || exit 1

mkdir -p "$SAVE"
/usr/bin/head -c 12582912 /dev/urandom > "$WORK/payload.bin"

start_server() {
  PORT=$PORT SAVE=$SAVE python3 - <<'EOF' > "$WORK/server.log" 2>&1 &
import os, sys, threading
sys.path.insert(0, "/Users/lkgs/Code/phonexfer")
import phonexfer
srv, port = phonexfer.create_server("recv", os.environ["SAVE"], "127.0.0.1", int(os.environ["PORT"]))
print("listening", port, flush=True)
srv.serve_forever()
EOF
  for _ in $(seq 1 40); do
    if /usr/bin/nc -z 127.0.0.1 $PORT 2>/dev/null; then return 0; fi
    sleep 0.1
  done
  echo "服务端没起来：" && cat "$WORK/server.log" && return 1
}

FAIL=0

echo
echo "== 场景 1：全新上传"
start_server || exit 1
"$JAVA" -cp "$HERE/sentinel" ProtoTest "$BASE" "$WORK/payload.bin" "$SAVE" fresh || FAIL=1

echo
echo "== 场景 2：断点续传（预置 8 MB 分片）"
cp "$WORK/payload.bin" "$WORK/续传.bin"
"$JAVA" -cp "$HERE/sentinel" ProtoTest "$BASE" "$WORK/续传.bin" "$SAVE" resume || FAIL=1

echo
echo "== 场景 3：连不上时自动重试（服务端 2.5 秒后才起来）"
kill %1 2>/dev/null
wait %1 2>/dev/null
( sleep 2.5; start_server >/dev/null 2>&1 ) &
LATE=$!
cp "$WORK/payload.bin" "$WORK/重连.bin"
"$JAVA" -cp "$HERE/sentinel" ProtoTest "$BASE" "$WORK/重连.bin" "$SAVE" fresh || FAIL=1
kill $LATE 2>/dev/null; kill %1 2>/dev/null

echo
if [ $FAIL -eq 0 ]; then echo "== 全部通过"; else echo "== 有场景失败"; fi
echo "（临时目录 $WORK 可删）"
exit $FAIL
