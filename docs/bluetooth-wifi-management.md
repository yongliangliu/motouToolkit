# MotouRemote 蓝牙耳机与 Wi-Fi 高级设置

## 蓝牙耳机

MotouRemote 的 `/settings` 页面可扫描、配对、连接、断开和取消配对。连接使用这版
MediaTek 固件的 `bluetooth_profile_manager` Binder，A2DP profile 名为 `Bluetooth_A2DP`；
HFP 保持禁用，避免未初始化的 `HeadsetService` 导致蓝牙进程崩溃。
面板会记住用户最后一次显式“开启/关闭”选择；固件重启将蓝牙重置为关闭时，MotouRemote
会按已记录的期望状态恢复，开启后由蓝牙栈自动重连已配对耳机。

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
