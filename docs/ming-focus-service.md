# ming.focus.service 系统命令入口

## 设备与版本

- 验证设备：MagicCast_M18C（YunOS / Android API 19）
- 验证地址：`192.168.1.46`
- APK：`/system/app/FocusService.apk`
- 包名：`ming.focus.service`
- 版本：`2.0.0`（versionCode 20）
- 进程身份：`android.uid.system`（Linux uid 1000），且 manifest 标记为 persistent

它不是 Linux `root`（uid 0），但子进程继承 system UID 和该进程的系统权限，能完成普通
应用/ADB shell 无法完成的大部分 Android 系统管理操作。Linux 文件权限、内核能力和 SELinux
仍然可能拒绝只有 root 才能执行的操作。

## 广播协议

预装服务暴露了以下接收器：

- Component：`ming.focus.service/ming.focus.service.broadcast.ClientBroadcaseReceiver`
- Action：`MING_SETTING`
- 命令功能号：`function=0x1001`（十进制 4097）
- 命令参数：字符串 extra `cmd`

接收器会校验 `Intent.getPackage()` 必须等于 `com.alibaba.dingtalk.focus`。调用时同时设置显式
Component 和上述 package：显式 Component 保证广播只投递给厂商接收器，package 用来通过
其内部校验。

```java
Intent command = new Intent("MING_SETTING");
command.setComponent(new ComponentName(
        "ming.focus.service",
        "ming.focus.service.broadcast.ClientBroadcaseReceiver"));
command.setPackage("com.alibaba.dingtalk.focus");
command.putExtra("function", 0x1001);
command.putExtra("cmd", "am force-stop --user 0 com.alibaba.dingtalk.focus");
context.sendBroadcast(command);
```

厂商接收器最终调用 `Runtime.exec(cmd)`。这不是 `sh -c`：管道、重定向、分号和 `&&` 不会
自动获得 shell 语义。复杂操作应封装为固定的 Java 入口或脚本，再由该广播调用。Android
Java 入口应使用 `app_process -Djava.class.path=<apk> /system/bin <MainClass> ...`，让
AndroidRuntime 初始化 Binder JNI；裸 `dalvikvm` 无法调用 ServiceManager。不要把来自 HTTP、
URL、表单或其它不可信来源的字符串直接拼到 `cmd`。

## 已确认权限

FocusService 请求并以 system UID 运行，已确认的重要权限包括：

- `FORCE_STOP_PACKAGES`
- `INSTALL_PACKAGES`
- `CLEAR_APP_USER_DATA`、`DELETE_CACHE_FILES`
- `CHANGE_WIFI_STATE`、`ACCESS_WIFI_STATE`、`ACCESS_NETWORK_STATE`
- `BLUETOOTH`、`BLUETOOTH_ADMIN`
- `WRITE_SETTINGS`、`WRITE_SECURE_SETTINGS`
- `INJECT_EVENTS`
- `REBOOT`、`SHUTDOWN`、`RECOVERY`
- `SET_TIME`、`SET_TIME_ZONE`
- `MOUNT_UNMOUNT_FILESYSTEMS`、`WRITE_MEDIA_STORAGE`
- `droidlogic.permission.SYSTEM_CONTROL`

## 已验证操作

以下命令已在 46 设备验证成功：

```text
am force-stop --user 0 com.alibaba.dingtalk.focus
```

它可以同时停止钉钉主进程和 `:channel` 进程。项目实现位于
`桌面/MotouRemote/app/src/main/java/com/motou/remote/SystemPackageController.java`，命令
固定且不接受外部输入。

设备还提供厂商 Binder 服务 `bluetooth_profile_manager`，接口描述符为
`android.bluetooth.IBluetoothProfileManager`。已逆向确认的事务号：

- `1`：connect
- `2`：disconnect
- `3`：getConnectedDevices
- `4`：getState
- `5`：isPreferred
- `6`：setPreferred
- `7`：getPreferred

Profile 名包括 `Bluetooth_A2DP`、`Bluetooth_HEADSET` 和 `Bluetooth_HID`。这是目标固件的
MediaTek 蓝牙实现，不能假设其它 Android 设备具有相同服务或事务号。

46 固件的 `/system/app/Bluetooth.apk` 包含 `A2dpService` 和 `HeadsetService` 类，但资源
`profile_supported_a2dp`、`profile_supported_hs_hfp` 被编译为 `false`，导致普通
`BluetoothAdapter.getProfileProxy()` 无法绑定，厂商 ProfileManager 也会报告 `mService is
null`。

以下命令只用于过诊断，**不得作为耳机连接修复方案，也不得在 46 设备再次执行**：

```text
pm enable --user 0 com.android.bluetooth/.a2dp.A2dpService
pm enable --user 0 com.android.bluetooth/.hfp.HeadsetService
```

实测强制启用组件不会把它们加入 `com.android.bluetooth.btservice.Config` 的正常初始化流程，
`A2dpService.mStateMachine` 仍为 `null`。此时调用 connect/getConnectionState 会抛出空指针，
并可能导致 zygote/system_server 重启。若设备上留有该组件 override，必须通过
`ming.focus.service` 以 system UID 执行以下固定回滚命令：

```text
pm disable --user 0 com.android.bluetooth/.a2dp.A2dpService
pm disable --user 0 com.android.bluetooth/.hfp.HeadsetService
```

要真正支持蓝牙耳机，必须让 A2DP/HFP profile 在蓝牙栈启动阶段完整初始化，并在实际设备上
验证音频链路；仅启用 manifest component 不够。未经实际 A2DP 连接验证，不应宣称耳机功能
已经可用。

## 网络配置边界

system UID 可以用 `ip route`、`setprop`、`ndc` 等工具临时修改路由和 DNS，但 DHCP 重连后
通常会覆盖这些值。需要持久化时，应更新当前 `WifiConfiguration` 的 `ipAssignment`、
`linkProperties` 和 `proxySettings`，调用 `WifiManager.updateNetwork()`、
`saveConfiguration()` 后重连。

错误的 IP、掩码或默认网关会立即断开局域网和无线 ADB。任何网络控制界面必须提供 DHCP
恢复入口、严格校验 IPv4/端口，并在应用前显示断线风险。

## 安全规则

1. 只允许代码中枚举的动作和参数，不提供任意 system shell HTTP 接口。
2. MAC、包名、IP、端口等参数必须分别按格式校验，不靠 shell 转义兜底。
3. 优先使用 Android/Binder API；只有普通应用权限不够时才走 system 入口。
4. 删除、清数据、改网络、重启等操作需在界面明确确认。
5. 目标固件更新后重新验证 UID、接收器类名、功能号和 Binder 事务号。
