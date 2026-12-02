# DSH Droidspaces Broker

`dsh-droidspacesd` 是 DSH Go 本机后端的受限控制通道。它只执行固定路径的
`/data/local/Droidspaces/bin/droidspaces`，不是通用 root shell。

## 构建

需要 Go 1.22 或更新版本，无第三方依赖：

```sh
go test ./...
sh build.sh
```

默认产物为 `dsh-droidspacesd-arm64`，构建环境固定为
`CGO_ENABLED=0 GOOS=linux GOARCH=arm64`。

## 配置

默认配置路径：`/data/adb/dsh-droidspaces/config.json`。默认监听：
`127.0.0.1:18788`。

```json
{
  "allow_uids": [10175],
  "token": "replace-with-a-long-random-secret"
}
```

- `allow_uids` 是完整白名单，没有隐式放行的 UID，包括 root。
- `exec` 只有在配置 token 非空时才可用；请求 token 使用常量时间比较。
- `status` 不需要 token，但仍要求客户端 UID 在白名单内。
- 配置缺失时 broker 保持锁定状态；配置解析失败会拒绝启动。

## 协议

每个 TCP 连接发送一行 JSON，接收一行 JSON 后关闭。

状态请求：

```json
{"op":"status"}
```

执行请求：

```json
{
  "op":"exec",
  "argv":["/data/local/Droidspaces/bin/droidspaces","--json","show"],
  "stdin":"optional input",
  "timeout_ms":30000,
  "token":"replace-with-a-long-random-secret"
}
```

响应字段：

```json
{
  "exit_code":0,
  "stdout":"",
  "stderr":"",
  "timed_out":false,
  "truncated":false,
  "error":"",
  "client_uid":10175
}
```

`status` 返回 `version`、`pid` 和 `client_uid`，不返回 token。执行启动失败、
无法确认 UID、鉴权失败或请求格式错误时没有 `exit_code`。客户端必须结合
这些字段判断响应是否完整；异常断连、超时或输出截断都不能当成完整成功。

## 安全边界

- `argv` 最多 64 项，每项最多 8192 字节，禁止 NUL。
- `argv[0]` 必须精确等于固定 Droidspaces 路径；参数逐项传给 `exec`，不调用
  shell，不解析 shell 字符串。
- 工作目录固定为 `/`，环境变量由 broker 固定提供，请求不能注入环境。
- 客户端 UID 通过 `/proc/net/tcp` 和 `/proc/net/tcp6` 的连接两端端口查找；
  查不到即拒绝。
- stdout、stderr 分别最多保留 1 MiB，任一路截断都会置 `truncated=true`。
- 超时默认 30 秒，最大 10 分钟；超时会杀死独立进程组并回收直接子进程，
  返回 `timed_out=true`、`exit_code=124`。
- 审计写入配置同目录的 `audit.log`，只记录时间、UID、argv 和执行结果；不记录
  token 或 stdin。秘密必须通过 stdin 传递，不能放进 argv。
- broker 不提供文件访问、任意程序执行或容器内 API，也不理解 DSH 会话。
  DSH 的就绪状态仍须由 App 通过实际 HTTP 和 token 独立确认。
