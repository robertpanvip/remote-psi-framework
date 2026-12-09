module remote-psi/runtime-go

go 1.27

toolchain go1.27.4

// GX 语言统一核心：gox-core 单一核心，LSP 与 PSI 共用（docs/24）。
// 用 pseudo-version 指向已推送的 gxcore 提交，远端 CI 可直接拉取。
require github.com/robertpanvip/gox-core v0.4.4-0.20261209083441-a3223e52208e
