# MotouRemote 蓝牙设备与 Wi-Fi 高级设置

## 蓝牙设备类型与 Profile

MotouRemote 的 `/settings` 页面可扫描、配对、连接、断开和取消配对。不能把所有设备
都当成耳机：程序先根据 `BluetoothClass` 分类，并对固件报告 `class=0` 的设备使用名称
关键词兜底，然后选择实际 Profile：

| 类型 | JSON `type` | Profile | 实现 |
|---|---|---|---|
| 耳机、耳塞、音箱等音频设备 | `audio` | A2DP | 标准 `BluetoothA2dp`，厂商 Binder 兜底 |
| 鼠标 | `mouse` | HID | 隐藏的 `BluetoothInputDevice`（profile id 4），厂商 Binder 兜底 |
| 键盘 | `keyboard` | HID | 同上 |
| 手柄、游戏控制器 | `gamepad` | HID | 同上 |
| 蓝牙遥控器、其它 Peripheral 输入设备 | `remote` / `input` | HID | 同上 |
| 无法识别 | `unknown` | 空 | 拒绝自动连接，不再误报 A2DP |

设备状态返回 `type`、`transport`（`classic/ble/dual`）、`profile`、`profileState`、
`a2dpState` 和 `hidState`。网页使用对应图标并显示真实 Profile；声音测试按钮只对已连接
的 A2DP 设备出现。HFP 始终保持禁用，避免未初始化的 `HeadsetService` 导致蓝牙进程崩溃。

面板会记住用户最后一次显式“开启/关闭”选择；固件重启将蓝牙重置为关闭时，MotouRemote
会按已记录的期望状态恢复，开启后由蓝牙栈按各自 Profile 自动重连已配对设备。

MotouRemote 作为特权系统应用持有 `BLUETOOTH_PRIVILEGED`，配对、PIN/Just Works 确认和
解绑都直接调用系统蓝牙服务，不再依赖 `ming.focus.service` 广播。旧命令入口只在直接调用
被固件拒绝时兜底，网页不会再把“广播已发送”当作已经开始配对。

这版固件的 A2DP 是单活连接。连接或新配对第二副耳机时，蓝牙栈会断开当前 A2DP 耳机并
自动切换到目标耳机；HID 鼠标连接不受影响。

### X1 双耳机切换实测

2026-08-02 在 iFLYBUDS 已连接时测试 `X1(C9:0E) / 18:BC:5A:**:**:5E`：

- X1 被识别为 `type=audio / transport=classic / profile=A2DP`；
- 特权直接配对进入 `BOND_BONDING` 并完成 `bonded=true`；
- iFLYBUDS 从 `a2dpState=2` 自动断开；
- X1 从 `a2dpState=1` 进入 `a2dpState=2 / connected=true`；
- 再从 iFLYBUDS 切回 X1 同样成功，HFP 始终未启用。

## 46 设备 HID 实测

`BT5.2 Mouse` 即使固件报告 `BluetoothClass=0` 也会被名称兜底识别为
`type=mouse/profile=HID`。实测加载 `android.bluetooth.BluetoothInputDevice` 成功，调用
`setPriority(100)` 和 `connect()` 后 `HidService` 接受命令并从 `state 0` 进入
`state 1`；整个过程没有调用 A2DP 或 HFP。

这只测试鼠标会在重新进入广播后改变地址。已配对旧地址与当前广播地址不一致时，旧地址
无法完成连接；必须让鼠标进入配对模式后对当前地址重新配对。2026-08-02 对新地址的测试在
鼠标未确认配对时以 `AUTH_FAILED/status 9` 结束，MotouRemote 保持 `bonded=false`，不会把
“命令已提交”伪报成“已连接”。

## 46 设备 A2DP 实测

46 设备实测：

- 耳机：`iFLYBUDS Nano+`
- MAC：`20:FF:36:**:**:0B`
- 配对：成功
- A2DP 断开：`state 2 -> 0`
- A2DP 重连：`state 0 -> 2`
- 当前状态：`bonded=true, connected=true, audio=true, a2dpState=2`
- AudioPolicy：`output 2 / device 0x20000 / name a2dp`
- 冷启动恢复：固件在 uptime 32 秒二次强制关闭后，MotouRemote 于 38 秒重新开启，
  41/44/46 秒连续保持 `a2dpState=2`

ODEX 补丁安装前会为原始文件创建设备端备份，所有写入均有 SHA-256 门禁，脚本不会自动重启。

## Wi-Fi 配置范围

`/settings` 支持：

- 连接/忘记 Wi-Fi；
- DHCP；
- 静态 IPv4 地址、掩码或前缀长度、默认网关、DNS 1/2；
- 手动 HTTP 代理主机、端口和 bypass 列表。

配置通过 API 19 的 `WifiConfiguration.ipAssignment`、`linkProperties` 和
`proxySettings` 持久化，不是一次性 `ip route` 或 `setprop`。

扫描列表按 `SSID + security` 去重。同一网络由多个 BSSID、Mesh 节点或双频接入点广播时，
只显示信号最强的一条，并通过 `apCount` 返回被合并的接入点数量；同名但安全类型不同的
网络不会合并。

扫描项通过 `saved` 标记已保存网络。用户点选具体网络时，页面才使用
`POST /wifi` 的 `action=credentials&ssid=...&security=...` 读取该网络密码并自动填入。
同名不同安全类型使用严格匹配；开放网络、未保存网络或系统只返回 `*` 掩码时
不会误填。API 19 厂商框架屏蔽 `WifiConfiguration` 明文时，MotouRemote 使用
本机 UID 校验的 `motou-rootd` 只解析目标 SSID 的 supplicant 配置作为兜底。

`credentials` 会返回敏感凭据，但不会把所有密码放进 `GET /wifi` 列表或日志。
按设备所有者当前要求，9999 端口仍保持无鉴权，因此能访问该端口的客户端也能
读取被点选网络的保存密码。

魔投桌面的应用托盘可见时，右下角会以小字显示当前 `IP:9999`（不带协议前缀）。
托盘重新唤出或系统网络状态变化时会重新读取实际网卡地址。

## 自动验证和回滚

应用新配置前，程序会持久化修改前的 networkId、SSID、IP 模式、IP/掩码/网关/DNS 和
代理。验证完全在盒子本机运行：

1. 必须关联到预期 networkId；
2. 必须取得 IPv4，静态模式必须与设置值相同；
3. 默认网关必须能 ping；
4. 指定 DNS 必须能回应 UDP A 查询；
5. 如果配置手动代理，必须能在 2 秒内建立 TCP 连接。

初始等待 4 秒，之后每 2 秒检查；连续两次成功就自动保留配置。最多 10 次仍失败时
立即回滚。另外设置 60 秒 `AlarmManager` 作为应用进程崩溃/被回收时的系统兜底；开机接收器也会
恢复未完成的回滚定时器。

因此网页断开、IP 已变或手机不再能访问盒子时，不需要手动发送 `confirm` 或 `rollback`。

## 2026-08-02 真机回归

在 `liu-5G / networkId 0` 完成以下测试，每次都未发送 `confirm`：

| 测试 | 结果 |
|---|---|
| `192.168.1.46/24`、网关/DNS `192.168.1.1`、无代理 | 连续自检成功，自动保留静态配置 |
| 错误网关 `192.168.1.254` | 自动恢复网关 `192.168.1.1` |
| 错误 DNS `192.168.1.254` | 自动恢复 DNS `192.168.1.1` |
| 不可达代理 `192.168.1.254:9` | 自动恢复 `proxyMode=NONE` |

最终状态：

```text
ssid=liu-5G
ip=192.168.1.46/24
gateway=192.168.1.1
dns1=192.168.1.1
mode=STATIC
proxyMode=NONE
rollbackPending=false
```
