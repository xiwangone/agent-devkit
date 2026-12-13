# yao-tailnet 尾网桥

tsnet 内嵌尾网节点：Yao 桌面端自己入尾网，手机 App 经尾网直连控制，
不用装 Tailscale 客户端，也不用公网隧道。Web 服务本身仍只绑
127.0.0.1，尾网监听转发到本机 Web 端口，token 鉴权不变。

## 构建（预编译二进制不进源码包）

需要 Go 1.23+（go.mod 已钉 tailscale.com v1.106.5）。在本目录：

```bash
go mod download
go build -trimpath -ldflags="-s -w" -o yao-tailnet .
# Windows: GOOS=windows GOARCH=amd64 go build -trimpath -ldflags="-s -w" -o yao-tailnet.exe .
```

产物放到工作区 `.yao/bin/yao-tailnet`（Windows 为 `yao-tailnet.exe`），
或在设置里填二进制路径，或设环境变量 `YAO_TAILNET_BIN`。

## 协议

stdin/stdout JSON 行：

- 命令 `{"cmd":"start","hostname":"yao-desktop","authKey":"…","controlUrl":"","stateDir":"…","listenPort":8765,"forwardTo":"127.0.0.1:8765"}`
  - `authKey` 可空：空时走登录链接流程（事件 `needs_login` 带 `loginUrl`；
    注意当前桥在入网完成前只发 `starting`，登录链接需从桥 stderr 日志查看，
    后续版本补事件转发）。
  - `controlUrl` 空为官方控制面；填自建 Headscale 地址走自建。
- 命令 `{"cmd":"status"}` / `{"cmd":"stop"}`
- 事件 `starting` / `needs_login` / `ready`（带尾网 `ips`）/ `error` / `stopped`

auth key 经凭证库引用解析后只经 stdin 传给桥进程，不落盘、不进日志。
节点状态与密钥存在 `.yao/tailnet/`，只存本机。

## 许可证

桥源码为自有代码；依赖 `tailscale.com` 为 BSD-3-Clause。
