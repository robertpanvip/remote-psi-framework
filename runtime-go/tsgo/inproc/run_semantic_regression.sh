#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# tsgo 进程内语义引擎「正式回归测试」驱动脚本。
#
# 与 build-in-fork.sh（demo main，打印 [OK] 人工判定）的区别：
#   - 运行 engine_semantic_test.go 的标准 go test（testing.T + 硬断言）
#   - 断言跳转目标 offset / 引用数量与位置 / rename / 诊断 / 高亮 / 版本校验
#   - 断言实现跳转 / 格式化文本编辑 / inlay hints（参数名+类型提示）
#   - 退出码即测试结果，可直接接入 CI（pass=0, fail=非0）
#
# 编译约束：engine.go/helpers.go/测试文件都带 build tag tsgo_inproc 且 import fork 的
# internal/*，必须拷进 typescript-go module 树内运行。本脚本自动完成 clone + 拷贝 + go test。
set -euo pipefail
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
REPO="$ART/typescript-go-probe"
HERE="$(cd "$(dirname "$0")" && pwd)"
GO126="$ART/go126/bin"
PKGDIR="$REPO/internal/rpsi"

echo "===== 1. 确保 tsgo fork 可用 ====="
if [ ! -d "$REPO/.git" ]; then
  rm -rf "$REPO"
  git -c http.version=HTTP/1.1 clone --depth 1 --filter=blob:none \
    https://github.com/microsoft/typescript-go.git "$REPO"
fi

echo "===== 2. 拷贝引擎源码 + 回归测试进 fork ====="
mkdir -p "$PKGDIR"
cp "$HERE/engine.go" "$PKGDIR/engine.go"
cp "$HERE/helpers.go" "$PKGDIR/helpers.go"
cp "$HERE/engine_semantic_test.go" "$PKGDIR/engine_semantic_test.go"

echo "===== 3. go test（带 tsgo_inproc tag，硬断言） ====="
export GOROOT="$ART/go126"
export PATH="$GO126:$PATH"
export GOPATH=/usr/local/go-packages
cd "$REPO"
go test -tags tsgo_inproc -count=1 -v ./internal/rpsi/ -run 'TestTsgoSemantic'

echo ""
echo "===== 完成：tsgo 语义回归测试全部通过（go test 退出码 0） ====="
