# MagicCast_M18C 的 ras root / ADB 恢复通道

## 结论

46 设备的官方远程诊断链已经在真机验证为完整的 root 命令通道：

```text
MoTouSettingService.privateRemoteDiagnosis
  -> /system/bin/ras-daemon
  -> /system/bin/ras-nopoll
  -> wss://<relay>/client/?type=uuid&value=<设备 UUID>
  -> relay 下发 JSON event
  -> ras-nopoll 以 uid=0(root) 执行 action 并回传 stdout
```

它不是安装 `su`，也不会把 ADB shell 永久变成 root。每次操作都依赖设备联网、
`ras-nopoll` 能连接 relay，以及 relay 正在运行。当前使用的 Quick Tunnel 是临时地址，
不能把“当前进程可用”误认为“重启后永久可用”。

2026-08-02 后，日常 root 已改为 init 托管的本机 `motou-rootd`：MotouRemote 通过
UID 校验的 Unix socket 直接执行本机 root 命令。ras 链仅保留为首次安装、daemon/
系统脚本损坏时的救援通道，日常安装 APK、诊断、蓝牙和网络管理都不再依赖 relay。
详见 `docs/local-root-daemon.md`。

## 已验证设备

- 设备：MagicCast_M18C，地址 `192.168.1.46`
- 系统版本：`6.1.6-RS-20191028.1535`
- ras UUID：`285ADF**********************F638`
- WLAN MAC：`00:22:6d:**:**:e6`
- `ras-daemon` 与 `ras-nopoll` 的 Linux 用户：`root`
- 验证日期：2026-08-02

2026-08-02 的纯查询回包：

```text
uid=0(root) gid=0(root) context=kernel
adb_enabled=1
init_svc_adbd=running
service_adb_tcp_port=5555
0.0.0.0:5555 LISTEN
root ... /system/bin/ras-daemon
root ... /system/bin/ras-nopoll
```

本次验证没有执行 `settings put`、`setprop`、`start` 或 `stop`。

## 协议

`ras-nopoll 2.1.6` 接受的文本帧必须是：

```json
{"type":"event","action":"settings get global adb_enabled","timestamp":"毫秒时间戳"}
```

不能只发送 `{"cmd":"..."}`。设备会先发送 `deviceInfo`，其中包括设备名、版本和
WLAN MAC。项目的 relay 会同时校验 WebSocket URL 中的 UUID 与 `deviceInfo.wlanMac`，
二者都匹配后才会发送命令。

`logcat`、`push`、`capture` 等前缀在 `ras-nopoll` 内有特殊分支。需要按普通 shell
执行日志命令时，先把固定脚本放到 `/data/local/tmp`，再下发
`sh /data/local/tmp/<script>.sh`，不要让 action 直接以 `logcat` 开头。

## 当前域名覆盖

`ras-nopoll` 通过 `liblicensemanager.so` 的 `getDomain()` 获取 relay。库读取：

```text
/data/data/com.yunos.licensemanager/files/defaultdomains.json
```

当前文件内容为：

```json
{"wasu":{"ra.yunos.com":"priority-vital-attribute-sizes.trycloudflare.com"}}
```

当前文件属主为 `system:system`、权限为 `0644`，SHA-256 为：

```text
610b8d2d4855b73c0f8850e7a4be17325197fdb66d64a4233359fbf5c3d7f723
```

这个文件在 `/data`，普通重启后仍在，但恢复出厂会删除。初次准备设备时必须趁 ADB、
system 命令入口或官方诊断平台仍可用时写入；它不能解决一台已经恢复出厂、同时没有
ADB/system 入口的新设备的首次引导问题。

设备端暂存副本是 `/data/local/tmp/motou-defaultdomains.json`。真正生效的是上面的
licensemanager 私有目录文件，不是暂存副本。

## 当前 Quick Tunnel 的建立方法

以下命令是本次已验证拓扑。证书目录只放临时文件，不提交私钥：

```bash
RAS_TMP_DIR="$(mktemp -d /tmp/motou-ras-relay.XXXXXX)"
RAS_LOCAL_IP="$(ipconfig getifaddr en0)"

openssl req -x509 -newkey rsa:2048 -nodes -days 1 \
  -keyout "$RAS_TMP_DIR/key.pem" \
  -out "$RAS_TMP_DIR/cert.pem" \
  -subj "/CN=$RAS_LOCAL_IP" \
  -addext "subjectAltName=IP:$RAS_LOCAL_IP"

cloudflared tunnel \
  --url https://127.0.0.1:443 \
  --no-tls-verify \
  --protocol http2 \
  --edge-ip-version 4 \
  --loglevel info
```

从 `cloudflared` 输出中取得 `https://<随机名>.trycloudflare.com`，只把主机名写入
`defaultdomains.json`。本次实际启动命令用了 `https://localhost:443`；后续建议用
`127.0.0.1`，避免 macOS 先尝试没有监听的 `[::1]:443`。

Quick Tunnel 的随机主机名只在该 `cloudflared` 进程存活期间有效。进程重启会得到新地址，
设备保存的旧主机名随即失效。因此当前地址只适合验证和本次修复，不是长期恢复方案。

## 启动 relay 并做第一条纯查询

保持 `cloudflared` 运行，在项目根目录执行：

```bash
python3 tools/ras_root_relay.py \
  --target-ip 192.168.1.105 \
  --dns-port 8053 \
  --wss-port 443 \
  --cert "$RAS_TMP_DIR/cert.pem" \
  --key "$RAS_TMP_DIR/key.pem" \
  --expected-uuid 285ADF**********************F638 \
  --expected-wlan-mac 00:22:6d:**:**:e6 \
  --command 'settings get global adb_enabled' \
  --response-wait 8
```

`--target-ip` 是 relay 内置 DNS 覆盖所需参数；走 Cloudflare Tunnel 时设备不会使用本地
`:8053` DNS。不要使用 `--repeat-commands` 执行任何会改变系统状态的命令。

如果 `ras-nopoll` 尚未运行，通过设备 HTTP 服务触发官方诊断入口：

```bash
curl -sS -X POST \
  'http://192.168.1.46:7300/motou/svc/upnp-org/MoTouSettingService/action' \
  -H 'Content-Type: text/xml; charset=utf-8' \
  -H 'SOAPAction: "urn:schemas-upnp-org:service:MoTouSettingService:1#MoTouSettingEvents"' \
  --data-binary '<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:MoTouSettingEvents xmlns:u="urn:schemas-upnp-org:service:MoTouSettingService:1"><cmd>privateRemoteDiagnosis</cmd><value></value></u:MoTouSettingEvents></s:Body></s:Envelope>'
```

成功响应包含 `"errCode":0` 和 `"success":true`。relay 应随后看到设备连接、正确 UUID、
`deviceInfo` 和匹配的 WLAN MAC。

## 完整只读验证

趁 ADB 可用时预先放入只读脚本：

```bash
adb -s 192.168.1.46:5555 push \
  tools/verify_adb_recovery_channel.sh \
  /data/local/tmp/verify_adb_recovery_channel.sh
adb -s 192.168.1.46:5555 shell \
  chmod 0555 /data/local/tmp/verify_adb_recovery_channel.sh
```

把 relay 的命令改为：

```text
--command 'sh /data/local/tmp/verify_adb_recovery_channel.sh'
```

该脚本只读取身份、ADB 设置、adbd 属性、5555 监听、ras 进程和近期日志。源码中明确不含
`settings put`、`setprop`、`start/stop` 或文件写入。

## ADB 恢复顺序

始终先查，不要一上来就写：

```text
settings get global adb_enabled
getprop init.svc.adbd
getprop service.adb.tcp.port
netstat -lnt
```

只有确认 `adb_enabled` 不是 `1` 时，才可单独下发：

```text
settings put global adb_enabled 1
```

只有确认设置已是 `1`、但 `init.svc.adbd` 不是 `running` 时，才考虑：

```text
start adbd
```

然后再次执行全部查询，并从电脑验证：

```bash
adb connect 192.168.1.46:5555
adb -s 192.168.1.46:5555 shell id
```

`settings put ...` 只是恢复 ADB 开关，不会让后续 ADB shell 获得 root；root 能力仍来自
ras 通道。

## ras 救援入口的长期可用性

如果还要让 **ras 救援通道** 长期可用，需要把临时 `trycloudflare.com` 地址换成不会随进程重启变化的固定入口，例如命名的
Cloudflare Tunnel + 自有固定主机名，并把这个固定主机名一次性写入设备的
`defaultdomains.json`。还应把 tunnel 配置为开机自启并监控存活。

在固定入口完成并从 46 设备验证以前：

1. 不要停止当前 `cloudflared` 进程；
2. 不要删除当前域名覆盖文件；
3. 不要把 Quick Tunnel 当作恢复出厂后的回滚保证；
4. 所有 relay 命令都带 `--expected-uuid` 和 `--expected-wlan-mac`；
5. 先运行只读查询，确认目标和状态后再执行修改。

## 项目文件

- `tools/ras_root_relay.py`：一次只接收启动参数中明确给出的命令，没有 HTTP 任意命令入口。
- `tools/verify_adb_recovery_channel.sh`：完整纯查询验证。
- `tools/check_adb_recovery.sh`：把简化查询结果写到设备临时目录，当前版本不再执行 `put`。
- `docs/ailabs-x1-network-adb.md`：天猫精灵 AILABS_X1 的旧 TLS ras 链、Linux adbd 安装、
  DNS 清理与回滚；该设备不是 Android，不能使用 `settings` 恢复 ADB。
- `docs/ming-focus-service.md`：system UID 命令入口、权限与边界。

注意：46 设备在 2026-08-02 02:42 前曾留有旧版 `check_adb_recovery.sh`，其中包含一次
`settings put global adb_enabled 1`。设置前后均为 `1`，没有改变状态；设备上的旧副本已经
用当前纯查询版本覆盖，SHA-256 为
`ea1014c506900f8bb76a5989aa4bb7e7128bed4c78a18576caca948a11ba8674`。
