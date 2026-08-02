# MotouRemote 本机 root daemon

## 结论

46 设备的日常 root 已不再依赖 Cloudflare、ras relay、ADB 或联网状态。系统现在使用：

```text
Android init / flash_recovery (uid=0, full capabilities)
  -> /system/etc/install-recovery.sh 包装脚本
     -> 先执行原厂 recovery 脚本的逐字节备份
     -> 循环监护 /system/xbin/motou-root/motou-rootd
        -> abstract Unix socket @motou.rootd.v1
           -> SO_PEERCRED 读取客户端 UID
           -> /data/system/packages.list 核对 com.motou.remote 当前 UID
           -> /system/bin/sh -c <command> (uid/gid 0)
```

MotouRemote HTTP `/exec` 只走这条通道。daemon 不在时返回 `root:false`，不会静默降级为
普通 app shell。正常结果包含：

```json
{
  "ok": true,
  "root": true,
  "transport": "motou-rootd",
  "code": 0,
  "timedOut": false,
  "truncated": false,
  "out": "uid=0(root) gid=0(root) context=kernel\n"
}
```

## 为什么不使用 setuid shell

真机验证表明，自定义 setuid ELF 能从 MotouRemote 进入 `euid=0`，但 zygote 已把应用进程的
capability bounding set 清空。因此 `setgroups()` 立即返回 `EPERM`，BusyBox/mksh 也会降回
UID 10016。这只是“数值上的 euid 0”，不是可用的完整 root。

`motou-rootd` 由 init 的 root 进程直接启动，已验证命令子进程：

```text
Uid:    0 0 0 0
Gid:    0 0 0 0
CapPrm: ffffffffffffffff
CapEff: ffffffffffffffff
CapBnd: ffffffffffffffff
```

## 安装与构建

当前目标是 ARMv7 / Android API 19，NDK 已验证版本为 `25.2.9519653`。

```bash
tools/build_motou_root_daemon.sh

adb -s 192.168.1.46:5555 push \
  tools/bin/motou-rootd /data/local/tmp/motou-rootd
adb -s 192.168.1.46:5555 push \
  tools/motou_install_recovery.sh /data/local/tmp/motou-install-recovery.sh
adb -s 192.168.1.46:5555 push \
  tools/install_motou_root_daemon.sh /data/local/tmp/install_motou_root_daemon.sh
```

当前已安装物的 SHA-256：

```text
motou-rootd
2140f24e8d6075c2201534c4a55266c40b078fcd2d481b56b12780de0e011165

Motou 包装后 install-recovery.sh
c8ba7d39795c8555fcd7d4386efa571e8b62a8814a612a64843a528fa85edb78

原厂 install-recovery.sh
622cd2f0220053801eb43de7c4e1948982a87d8e8c3b0fd7194cff96b4ce42df
```

首次安装可由 ras root 执行；临时 daemon 已在运行时也可通过 MotouRemote 执行：

```bash
curl -X POST --data-binary \
  'sh /data/local/tmp/install_motou_root_daemon.sh' \
  http://192.168.1.46:9999/exec
```

切换 daemon 时这个 HTTP 请求会断开一次。安装脚本在独立进程组中继续完成，然后用新请求验证：

```bash
curl -X POST --data-binary \
  'id; getprop init.svc.flash_recovery; cat /data/local/tmp/motou-rootd.pid' \
  http://192.168.1.46:9999/exec
```

## 安装保护与回滚

- 只接受上述已知 SHA-256，未知 daemon、启动脚本或原厂备份会立即拒绝。
- 原厂脚本保存为 `/system/etc/install-recovery.motou-stock.sh`，每次启动 daemon 前仍照常执行。
- 对 `/system` 的写入使用临时文件和原子 `mv`，每条成功/失败路径都恢复只读。
- 启动后 30 秒内看不到 socket 时，安装脚本自动恢复原厂 recovery 脚本。
- 包装进程循环监护 daemon；真机强制 `SIGKILL` 后约 2 秒已自动重拉新 PID。
- 单条命令 15 秒超时，输出上限 200 KiB。

回滚命令：

```text
sh /data/local/tmp/rollback_motou_root_daemon.sh
```

回滚只删除哈希匹配的 daemon，并恢复原厂 recovery 脚本；不自动重启设备。如果本地
daemon 本身已损坏，使用 `docs/ras-root-recovery-channel.md` 的救援链执行回滚。

## MotouRemote 系统常驻

Manifest 已设置 `android:persistent="true"`。当前 APK 同时写入：

```text
/system/priv-app/MotouRemote.apk
SHA-256 408e5830c01a0d63cbf288ac809b29ae076d45a00117c10b0e90b98a0ec206cd
```

`tools/install_motou_remote_system.sh` 只写入哈希匹配的 APK，不自动重启；
`tools/rollback_motou_remote_system.sh` 只删除同一哈希的系统 APK，不卸载 `/data` 中当前应用。

## HTTP 接口自描述

`GET /health` 是端口 9999 的完整机器可读接口目录。`schemaVersion=5` 当前列出 26 个
主路径，并为每个接口返回：

- 兼容旧客户端的 `method`、`path`、`params`、`desc`；
- 结构化 `methods`、`aliases`、请求/响应类型、执行器、是否修改状态和具体操作；
- 顶层监听地址、鉴权方式、root transport 与 HTTP 无鉴权警告。

目录与 `RemoteHttpServer.route()` 一一对应，包含旧兼容探针 `/adb` 和三个 HTML 别名。
蓝牙条目会明确说明音频设备使用 A2DP，鼠标、键盘、手柄和遥控器使用 HID。
`homePolicy=motou-launcher-with-homeshell-casting`：日常桌面保持魔投，仅拦截
`com.yunos.tv.homeshell/.activity.MainActivity`；HomeShell 同包的 DLNA/Miracast 播放
Activity 不拦截。`GET /homeguard` 为只读策略接口，旧版 `on` 参数已忽略。

```text
curl http://192.168.1.46:9999/health
```

## 常驻首次配网热点

MotouRemote 默认建立并保活与原厂配网兼容的 Wi-Fi Direct Group Owner。它不依赖盒子先连上
路由器。手机连入后，Android/iOS/Windows 的强制门户探测会自动打开本地配置页：

```text
SSID       connect_name + "-pz"（46 设备当前为 motou(261)-pz）
密码       12345678
盒子地址   192.168.49.1:9999
配置页     http://192.168.49.1:9999/settings
易记入口   http://motou.setup
```

门户仅对本项目拥有的 `p2p0` 配网组生效：root daemon 安装两条可精确回滚的 NAT 规则，把
来自 `p2p0` 的 UDP/53 转到 MotouRemote 的通配 DNS（10053），把 TCP/80 转到门户跳转器
（10080）。任意系统联网探针或 `motou.setup` 都会先解析到 `192.168.49.1`，再收到指向
`http://192.168.49.1:9999/settings` 的 `302`。因此首次配网即使完全没有上联网，也能触发
系统弹窗；不修改 `wlan0`、路由器 DNS 或盒子上其它应用的流量。

控制器每 15 秒检查一次 P2P 组，组意外消失后自动重建；MotouRemote 服务因低内存重启时不主动
拆组。若 HomeShell/Miracast 已建立其它 P2P 组，控制器报告 `external-group` 并暂停重建，不删除、
不覆盖正在使用的投屏组，并同步删除门户 NAT 规则；配网组恢复后再自动装回。上联 `wlan0` 与
P2P `192.168.49.1` 可以同时存在。桌面右下角按连接状态实时选择地址：`wlan0` 已连接时显示
上联 Wi-Fi 的 IP；没有上联 Wi-Fi 时显示 `192.168.49.1:9999`，不会保留已经断开的 wlan0
旧地址；重新联网后再自动切回新的 wlan0 地址。

状态及人工控制：

```bash
curl http://192.168.1.46:9999/hotspot
curl -X POST -d action=restart http://192.168.1.46:9999/hotspot
curl -X POST -d action=disable http://192.168.1.46:9999/hotspot
curl -X POST -d action=enable http://192.168.1.46:9999/hotspot
```

`disable` 会持久保存，直到再次 `enable`；默认值为启用。`actualPassword` 由 root daemon 调用
`wpa_cli ... p2p_get_passphrase` 从运行中的 GO 读取，用于确认底层真实密码，而不是采用该固件
`WifiP2pGroup.getPassphrase()` 中可能残留的随机缓存值。`/hotspot` 同时返回
`captivePortalReady`、门户监听/规则状态、DNS/HTTP 请求计数、最后访问时间和独立错误信息，
便于确认手机是否真正触发了自动弹窗。

## HTTP 暴露边界

按设备所有者当前要求，`0.0.0.0:9999/exec` 保持开放，因而能访问该端口的局域网主机等价于
拥有这台盒子的 root 操作能力。daemon 的 SO_PEERCRED 保护可防止其它本地 app 绕过
MotouRemote 直连 socket，但不会收紧 HTTP 层。设备进入不可信网络前，应在路由器侧做 VLAN/
访问控制，或后续为 HTTP 增加认证。
