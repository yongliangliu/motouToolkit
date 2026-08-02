# AILABS_X1（天猫精灵）网络 ADB 恢复链

## 结论

`192.168.1.88` 不是 Android，而是 ARM64 Yocto Linux：

```text
Yocto GENIVI Baseline (Poky/meta-ivi) 11.0.1 (miranda)
Linux ailabs_x1 4.4.22 aarch64 GNU/Linux
/      ubifs ro
/data  ubifs rw
```

因此 Android 盒子上的 `settings put global adb_enabled 1` 不适用于它。固件已经自带并启用
`android-tools-adbd.service`，但 `/data/usr/bin/adbd` 原本不存在。当前方案在可写的 `/data`
中补齐 Linux 版 `adbd`、依赖库和启动包装脚本，继续由原厂 systemd unit 托管。

2026-08-02 真机状态：

```text
adb get-state                 device
adb shell id                  uid=0(root) ...
systemctl is-enabled ...      enabled
systemctl is-active ...       active
netstat -lnt                  0.0.0.0:5555 LISTEN
```

强制杀死主进程后，systemd 已在约 8 秒内把 PID 从 `4180` 拉起为 `4303`。2026-08-02
整机重启后再次确认服务为 `enabled / active`、TCP 5555 正常监听，并且 ADB shell 仍是 root。

> 当前 `adbd` 明确关闭认证并以 root 运行。局域网中任何能访问 TCP 5555 的主机都能取得
> root shell，只能在所有设备均可信的私有网络中使用；进入访客或公共网络前应回滚或用
> 路由器 ACL 隔离 5555。

## 已验证目标

- 型号：`AILABS_X1`
- 当次地址：`192.168.1.88`（地址可能随 DHCP 改变，应以 MAC 定位）
- WLAN MAC：`18:BC:5A:**:**:0E`
- ras UUID：`GD7D0AF**********************E55D`
- ras 命令身份：`uid=0(root)`
- 验证日期：2026-08-02

UUID 的前导 `G` 是该设备真实协议值，不是录入错误。`tools/ras_root_relay.py` 同时支持
MagicCast 使用的 32 位十六进制 UUID 和天猫精灵使用的 `G + 32 位十六进制` UUID。

## 当前安装布局

原厂 unit 位于 `/lib/systemd/system/android-tools-adbd.service`，核心配置是：

```ini
AssertFileNotEmpty=/data/usr/bin/adbd
Restart=on-failure
ExecStartPre=/data/usr/bin/android-gadget-setup adb
ExecStart=/data/usr/bin/adbd
WantedBy=basic.target
```

补充的文件全部位于可写分区：

| 设备路径 | 用途 | SHA-256 |
| --- | --- | --- |
| `/data/usr/bin/adbd` | 项目内启动包装脚本 | `1f805d0c4e87b275f236975eeca1fe1f571cb424428d98d9b98fa0685a7de2c6` |
| `/data/usr/libexec/ailabs-x1-adbd` | ARM64 Linux adbd | `e55bd74b1ca9c0a55dcb842f16e238ac1cc309880bcbdc898219d6d06df6265a` |
| `/data/usr/libexec/ailabs-x1-adbd-watchdog` | 老版 adbd 协议卡死看门狗 | `3736f480cb065cd5ba343dfd0f7ed9870b049002217c6fe78e61d0c9b1d0c710` |
| `/data/usr/lib/libcrypto.so.1.1` | OpenSSL 1.1 运行库 | `05b30a43e4ef24bc48a3d373bcb0830ffd789341f88472eb980dc3b8e6f14ff4` |
| `/data/usr/lib/libbsd.so.0.8.2` | libbsd 运行库 | `da4258186e8799b0f80cab7edff23a671abfc2ab79b977e1a12e36b9574571cf` |
| `/data/usr/lib/libbsd.so.0` | 指向 `libbsd.so.0.8.2` 的符号链接 | — |

包装脚本通过 Debian 版 adbd 支持的 `PROP_` 环境变量设置：

```text
ro.secure=0
ro.adb.secure=0
service.adb.tcp.port=5555
```

包装脚本还会在同一个 systemd cgroup 中启动看门狗。看门狗不会建立第二条 ADB 探测连接，
因为真机验证发现这版老 adbd 基本只处理一个主机传输，额外探针既会误判，也会留下
`CLOSE_WAIT`。它每 15 秒读取本机 `/proc`，连续 3 次发现同一故障签名才向 adbd 主进程发送
`SIGKILL`，再由原厂 unit 的 `Restart=on-failure` 拉起全新的 daemon 和看门狗：

- adbd 自己的 TCP 5555 监听消失；
- adbd 持有的同一个连接持续处于 `CLOSE_WAIT`；
- adbd 同一个 TCP 接收队列的待处理字节数持续不变；
- 进程处于停止、僵尸或死亡状态。

这样不会因为正常的长期 `ESTABLISHED` ADB 会话而重启。每次实际恢复会写入
`/data/usr/var/lib/ailabs-x1-adbd-watchdog/last-recovery`；这个持久文件是恢复记录的权威来源。
看门狗也会用标签 `ailabs-x1-adbd-watchdog` 尝试写系统日志，但这版固件的 syslog 级别较严，
不能依赖日志一定被保留。

不要用 `/data/usr/libexec/ailabs-x1-adbd --version` 探测版本；它是 daemon 而不是命令行
客户端，该参数在真机上会让单独启动的探针进程崩溃，不影响 systemd 中的主进程。

## 二进制来源与复现

三个输入包均来自 Ubuntu Ports，下载内容与本次安装时使用的文件逐字节一致：

| 包 | 下载地址 | SHA-256 |
| --- | --- | --- |
| `android-tools-adbd_5.1.1.r38-1.1_arm64.deb` | `https://ports.ubuntu.com/pool/universe/a/android-tools/android-tools-adbd_5.1.1.r38-1.1_arm64.deb` | `4ade2a23eddb5295e49ba36106cacb06df49805745192e870b9c74093d20411e` |
| `libssl1.1_1.1.0g-2ubuntu4_arm64.deb` | `https://ports.ubuntu.com/pool/main/o/openssl/libssl1.1_1.1.0g-2ubuntu4_arm64.deb` | `43359d24a47bdfc3e165baf30729618723e9ef338f9fa502223d34377f5e6919` |
| `libbsd0_0.8.2-1_arm64.deb` | `https://ports.ubuntu.com/pool/main/libb/libbsd/libbsd0_0.8.2-1_arm64.deb` | `d75177800edd6792e2bd4fcc0251de1c255977094f26cf3cc13709777b138c57` |

在项目根目录执行以下步骤可重建传输包，不需要把第三方二进制提交到 Git：

```bash
MOTOU_REPO="$(pwd)"
ADBD_BUILD_DIR="$(mktemp -d /tmp/ailabs-x1-adbd.XXXXXX)"
cd "$ADBD_BUILD_DIR"

curl -fLO 'https://ports.ubuntu.com/pool/universe/a/android-tools/android-tools-adbd_5.1.1.r38-1.1_arm64.deb'
curl -fLO 'https://ports.ubuntu.com/pool/main/o/openssl/libssl1.1_1.1.0g-2ubuntu4_arm64.deb'
curl -fLO 'https://ports.ubuntu.com/pool/main/libb/libbsd/libbsd0_0.8.2-1_arm64.deb'

cat <<'EOF' | shasum -a 256 -c -
4ade2a23eddb5295e49ba36106cacb06df49805745192e870b9c74093d20411e  android-tools-adbd_5.1.1.r38-1.1_arm64.deb
43359d24a47bdfc3e165baf30729618723e9ef338f9fa502223d34377f5e6919  libssl1.1_1.1.0g-2ubuntu4_arm64.deb
d75177800edd6792e2bd4fcc0251de1c255977094f26cf3cc13709777b138c57  libbsd0_0.8.2-1_arm64.deb
EOF

mkdir -p extract/adbd extract/ssl extract/bsd
(cd extract/adbd && ar x ../../android-tools-adbd_5.1.1.r38-1.1_arm64.deb && tar -xf data.tar.xz)
(cd extract/ssl && ar x ../../libssl1.1_1.1.0g-2ubuntu4_arm64.deb && tar -xf data.tar.xz)
(cd extract/bsd && ar x ../../libbsd0_0.8.2-1_arm64.deb && tar -xf data.tar.xz)

mkdir -p payload/usr/bin payload/usr/libexec payload/usr/lib
install -m 0555 "$MOTOU_REPO/tools/ailabs_x1_adbd_wrapper.sh" payload/usr/bin/adbd
install -m 0555 "$MOTOU_REPO/tools/ailabs_x1_adbd_watchdog.sh" payload/usr/libexec/ailabs-x1-adbd-watchdog
install -m 0555 extract/adbd/usr/bin/adbd payload/usr/libexec/ailabs-x1-adbd
install -m 0444 extract/ssl/usr/lib/aarch64-linux-gnu/libcrypto.so.1.1 payload/usr/lib/
install -m 0444 extract/bsd/lib/aarch64-linux-gnu/libbsd.so.0.8.2 payload/usr/lib/
ln -s libbsd.so.0.8.2 payload/usr/lib/libbsd.so.0

tar -C payload -czf ailabs-x1-network-adbd.tar.gz usr
shasum -a 256 ailabs-x1-network-adbd.tar.gz
md5 -q ailabs-x1-network-adbd.tar.gz
```

设备固件没有 `sha256sum`，所以传输前在 Mac 校验三个来源包；传输包再用两端都支持的
MD5 防止传输损坏。安装完成后通过 ADB 把设备文件流回 Mac 重新核对上表 SHA-256。

## 从远程诊断建立首次 root 通道

这一段仅用于设备所有者在官方“远程诊断”已开启时恢复自己的设备。relay 没有 HTTP 任意
命令接口，只发送启动参数中明确写出的固定命令，并要求 UUID 与设备上报的 WLAN MAC 同时匹配。

1. 在天猫精灵 App 中开启该音箱的远程诊断。
2. 临时让路由器 DHCP 把 Mac 的局域网地址作为首选 DNS 下发给目标设备。
3. Mac 上的 dnsmasq 只覆盖 `ra.yunos.com -> Mac 局域网地址`，其它域名转发到正常上游。
4. 用自签名证书在 Mac TCP 443 启动本项目 relay。
5. 先只下发 `id`、系统版本和挂载信息；确认目标后才安装 adbd。
6. 安装完成立即恢复 dnsmasq 和路由器 DHCP DNS，并让音箱续租。

本次成功链路使用的证书与 relay 形式如下。`192.168.1.105` 是当次 Mac 地址，换网络后必须
重新获取，不能照抄：

```bash
RAS_TMP_DIR="$(mktemp -d /tmp/tmall-ras-relay.XXXXXX)"
RAS_LOCAL_IP="$(ipconfig getifaddr en0)"

openssl req -x509 -newkey rsa:2048 -nodes -days 1 \
  -keyout "$RAS_TMP_DIR/ra-yunos-key.pem" \
  -out "$RAS_TMP_DIR/ra-yunos-cert.pem" \
  -subj '/CN=ra.yunos.com' \
  -addext "subjectAltName=DNS:ra.yunos.com,IP:$RAS_LOCAL_IP"

sudo python3 tools/ras_root_relay.py \
  --target-ip "$RAS_LOCAL_IP" \
  --upstream-dns 223.5.5.5 \
  --dns-port 8053 \
  --wss-port 443 \
  --cert "$RAS_TMP_DIR/ra-yunos-cert.pem" \
  --key "$RAS_TMP_DIR/ra-yunos-key.pem" \
  --legacy-tls \
  --expected-uuid GD7D0AF**********************E55D \
  --expected-wlan-mac 18:BC:5A:**:**:0E \
  --command 'id; uname -a; cat /etc/os-release; mount | grep -E " on / | on /data "' \
  --response-wait 10
```

这里的 `--legacy-tls` 是 AILABS_X1 老版 `ras-nopoll` 的必要兼容开关，会放开 TLS 1.0 和
旧密码套件；不要用于不需要它的新设备。`--dns-port 8053` 是因为本次由 dnsmasq 占用 53，
relay 内置 DNS 监听只作备用。

确认只读回包为目标音箱的 `uid=0(root)` 后，在另一个终端从构建目录启动临时 HTTP：

```bash
python3 -m http.server 8000 --bind "$RAS_LOCAL_IP" --directory "$ADBD_BUILD_DIR"
```

记录构建步骤输出的传输包 MD5，再用相同的目标校验参数重新启动 relay。下面命令中的
`<ARCHIVE_MD5>` 必须替换为真实值；校验失败时 `tar` 和 `systemctl` 都不会执行：

```bash
sudo python3 tools/ras_root_relay.py \
  --target-ip "$RAS_LOCAL_IP" \
  --upstream-dns 223.5.5.5 \
  --dns-port 8053 \
  --wss-port 443 \
  --cert "$RAS_TMP_DIR/ra-yunos-cert.pem" \
  --key "$RAS_TMP_DIR/ra-yunos-key.pem" \
  --legacy-tls \
  --expected-uuid GD7D0AF**********************E55D \
  --expected-wlan-mac 18:BC:5A:**:**:0E \
  --command "F=/data/local/tmp/ailabs-x1-network-adbd.tar.gz; \
wget -O \$F http://$RAS_LOCAL_IP:8000/ailabs-x1-network-adbd.tar.gz && \
test \"\$(md5sum \$F | cut -d ' ' -f 1)\" = '<ARCHIVE_MD5>' && \
tar -xzf \$F -C /data && \
chown 0:0 /data/usr/bin/adbd /data/usr/libexec/ailabs-x1-adbd \
  /data/usr/libexec/ailabs-x1-adbd-watchdog \
  /data/usr/lib/libcrypto.so.1.1 /data/usr/lib/libbsd.so.0.8.2 && \
chmod 0555 /data/usr/bin/adbd /data/usr/libexec/ailabs-x1-adbd \
  /data/usr/libexec/ailabs-x1-adbd-watchdog && \
chmod 0444 /data/usr/lib/libcrypto.so.1.1 /data/usr/lib/libbsd.so.0.8.2 && \
ln -sf libbsd.so.0.8.2 /data/usr/lib/libbsd.so.0 && \
systemctl restart android-tools-adbd.service" \
  --response-wait 15
```

## ADB 与常驻验证

```bash
adb connect 192.168.1.88:5555
adb -s 192.168.1.88:5555 get-state
adb -s 192.168.1.88:5555 shell id
adb -s 192.168.1.88:5555 shell \
  'systemctl is-enabled android-tools-adbd.service; systemctl is-active android-tools-adbd.service'
adb -s 192.168.1.88:5555 shell \
  'netstat -lnt | grep :5555; cat /etc/os-release; mount | grep -E " on / | on /data "'

adb -s 192.168.1.88:5555 exec-out cat /data/usr/bin/adbd | shasum -a 256
adb -s 192.168.1.88:5555 exec-out cat /data/usr/libexec/ailabs-x1-adbd | shasum -a 256
adb -s 192.168.1.88:5555 exec-out cat /data/usr/libexec/ailabs-x1-adbd-watchdog | shasum -a 256
adb -s 192.168.1.88:5555 exec-out cat /data/usr/lib/libcrypto.so.1.1 | shasum -a 256
adb -s 192.168.1.88:5555 exec-out cat /data/usr/lib/libbsd.so.0.8.2 | shasum -a 256
```

进程异常退出由 `Restart=on-failure` 自动拉起；进程假活但出现上述协议卡死特征时由看门狗
将其转成异常退出。整机重启验证已经完成。2026-08-02 真机注入持续 `CLOSE_WAIT` 后，最终版
看门狗将旧 PID `4206` 终止，服务约 5 秒后以新 PID `4429` 恢复；记录原因为
`persistent-close-wait`，并保留触发它的 socket inode。此前还保持正常 ADB shell 70 秒跨越
完整检测周期，PID 未变化。

查看最近一次自动恢复和当前服务状态：

```bash
adb -s 192.168.1.88:5555 shell \
  'cat /data/usr/var/lib/ailabs-x1-adbd-watchdog/last-recovery 2>/dev/null || true'
adb -s 192.168.1.88:5555 shell \
  'systemctl status android-tools-adbd.service --no-pager -l'
```

## DNS 清理与验证

临时 DNS 是恢复链的一部分，不是长期配置。收尾必须同时满足：

1. Mac 的 dnsmasq 配置恢复备份并重启；
2. `dig +short ra.yunos.com` 返回公网地址，不再返回 Mac；
3. 路由器 DHCP 清空 Mac 作为首选 DNS 的临时配置并保存应用；
4. 音箱执行 DHCP 续租后，`/etc/resolv.conf` 不再包含 Mac 地址；
5. 停止 relay、临时 HTTP 服务和 DNS 日志跟踪。

AILABS_X1 使用 BusyBox `udhcpc`，可以用标准续租信号刷新 DHCP 选项：

```bash
adb -s 192.168.1.88:5555 shell \
  'kill -USR1 $(pidof udhcpc); cat /etc/resolv.conf'
```

2026-08-02 本次收尾时，Mac dnsmasq 已恢复，配置 SHA-256 为
`85358a057e862e727e90867e8e17463148c96c9c93c4dfc4e248be03fba19170`，公网解析已恢复；
但 17:14 主动续租后路由器仍下发 `192.168.1.105` 为首选 DNS。必须在路由器 DHCP 页面真正
保存/应用清理并再次续租，不能因 Mac 端已恢复就省略这一项。

## 回滚

回滚只删除本次放入 `/data/usr` 的六个程序或依赖文件和一个看门狗状态目录，不修改只读根
分区，也不删除原厂 systemd unit 或原厂 `basic.target.wants` 链接。先删文件、最后停止服务；
停止 adbd 时当前 ADB 会断开，这是预期行为：

```bash
adb -s 192.168.1.88:5555 shell '
rm -f /data/usr/bin/adbd \
  /data/usr/libexec/ailabs-x1-adbd \
  /data/usr/libexec/ailabs-x1-adbd-watchdog \
  /data/usr/lib/libcrypto.so.1.1 \
  /data/usr/lib/libbsd.so.0 \
  /data/usr/lib/libbsd.so.0.8.2
rm -rf /data/usr/var/lib/ailabs-x1-adbd-watchdog
systemctl stop android-tools-adbd.service
'
```

如果 ADB 已损坏或不可达，使用上面的 ras root 通道执行相同回滚命令。重新安装时恢复文件并
执行 `systemctl start android-tools-adbd.service` 即可。
