#!/usr/bin/env python3
"""remote_web.py - 天猫魔投 (MagicCast_M18C) 遥控器 Web 应用。

浏览器打开后是一个绘制成遥控板形状、铺满整个屏幕的页面：
  * 圆形方向盘：外圈环状分布 上/下/左/右，中心圆形为 OK；按下高亮为扇形(与圆环一致)；
  * 返回 / 主页、音量 -/+、电源；
  * SmartTube 启动键；娱乐模式 <-> 钉钉模式 切换键。

图标全部用内联 SVG，保证 iOS / Chrome 渲染一致(不出现 emoji 拟物图标)。

控制方式：
  * 遥控按键 / HOME / 音量 / 电源：UPnP SOAP SendClickEvent(<Key>keycode</Key>)；
  * 钉钉模式：UPnP SOAP MoTouSettingService privateStartDingMode；
  * 娱乐模式：发 HOME 键回到 homeshell 主界面；
  * 启动 SmartTube：ADB `am start --user 0 -n <pkg>/<activity>`(需设备已开 ADB/5555)。

用法：
  export PATH="/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin"
  python3 remote_web.py                 # 默认 0.0.0.0:8000, 设备 192.168.1.46
  python3 remote_web.py --port 8080 --ip 192.168.1.46
"""

import argparse
import html
import http.client
import json
import re
import shutil
import subprocess
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

DEVICE_IP = "192.168.1.46"
DESC_PORT = 7300
DESC_PATH = "/motou/desc"

KEY_SERVICE_TYPE = "urn:schemas-upnp-org:service:MoTouKeyEvents:1"
KEY_ACTION = "SendClickEvent"
DEFAULT_KEY_URL = "/motou/svc/upnp-org/MoTouKeyEvents/action"

SET_SERVICE_TYPE = "urn:schemas-upnp-org:service:MoTouSettingService:1"
SET_ACTION = "MoTouSettingEvents"
DEFAULT_SET_URL = "/motou/svc/upnp-org/MoTouSettingService/action"

# 遥控按键名 -> Android keycode
KEYCODES = {
    "UP": 19, "DOWN": 20, "LEFT": 21, "RIGHT": 22, "OK": 23,
    "BACK": 4, "HOME": 3, "MENU": 82,
    "VOLUP": 24, "VOLDOWN": 25, "POWER": 26,
}

# SmartTube 启动组件(实测 am start --user 0 可用)
SMARTTUBE_COMPONENT = "org.smarttube.beta/com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity"

# bilibili (云视听小电视) 启动组件(实测 am start LAUNCHER 可用)
BILIBILI_COMPONENT = "com.xiaodianshi.tv.yst/com.xiaodianshi.tv.yst.ui.main.MainActivity"

# 当贝桌面 启动组件(实测 am start LAUNCHER 可用)
DANGBEI_COMPONENT = "com.dangbei.tvlauncher/com.dangbei.launcher.ui.main.MainActivity"

ADB = shutil.which("adb") or "/usr/local/bin/adb"

# 运行时配置(main 里填充)
CFG = {
    "ip": DEVICE_IP,
    "key_url": DEFAULT_KEY_URL,
    "set_url": DEFAULT_SET_URL,
    "adb_serial": f"{DEVICE_IP}:5555",
    # 模式切换键的服务端记忆状态(设备无 DUMP 权限，无法检测，故记状态翻转)
    "mode": "entertainment",
}


def discover_urls(ip):
    """从 /motou/desc 解析 KeyEvents / SettingService 的 controlURL；失败用默认。"""
    key_url, set_url = DEFAULT_KEY_URL, DEFAULT_SET_URL
    try:
        c = http.client.HTTPConnection(ip, DESC_PORT, timeout=5)
        c.request("GET", DESC_PATH, headers={"Connection": "close"})
        body = c.getresponse().read().decode("utf-8", "replace")
        c.close()
        for block in re.findall(r"<service>(.*?)</service>", body, re.S):
            m = re.search(r"<controlURL>(.*?)</controlURL>", block, re.S)
            if not m:
                continue
            url = html.unescape(m.group(1).strip())
            if "MoTouKeyEvents" in block:
                key_url = url
            elif "MoTouSettingService" in block:
                set_url = url
    except Exception:
        pass
    return key_url, set_url


def _soap(ip, control_url, service_type, action, inner):
    body = (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>'
        f'<u:{action} xmlns:u="{service_type}">{inner}</u:{action}>'
        '</s:Body></s:Envelope>'
    )
    headers = {
        "Content-Type": 'text/xml; charset="utf-8"',
        "SOAPAction": f'"{service_type}#{action}"',
        "Connection": "close",
    }
    c = http.client.HTTPConnection(ip, DESC_PORT, timeout=6)
    try:
        c.request("POST", control_url, body=body.encode(), headers=headers)
        r = c.getresponse()
        return r.status, r.read().decode("utf-8", "replace")
    finally:
        c.close()


def send_keycode(code):
    return _soap(CFG["ip"], CFG["key_url"], KEY_SERVICE_TYPE, KEY_ACTION,
                 f"<Key>{code}</Key>")


def send_setting(cmd, value=""):
    inner = f"<cmd>{html.escape(cmd)}</cmd><value>{html.escape(value)}</value>"
    return _soap(CFG["ip"], CFG["set_url"], SET_SERVICE_TYPE, SET_ACTION, inner)


def adb_reconnect():
    """强制重连网络 ADB(设备休眠/重启后常掉成 offline)；返回 (ok, output)。"""
    serial = CFG["adb_serial"]
    try:
        subprocess.run([ADB, "disconnect", serial],
                       capture_output=True, text=True, timeout=8)
        subprocess.run([ADB, "reconnect", "offline"],
                       capture_output=True, text=True, timeout=8)
        subprocess.run([ADB, "connect", serial],
                       capture_output=True, text=True, timeout=10)
        r = subprocess.run([ADB, "devices"],
                           capture_output=True, text=True, timeout=8)
        out = (r.stdout or "") + (r.stderr or "")
        ok = any(serial in ln and ln.strip().endswith("device")
                 for ln in out.splitlines())
        return ok, out.strip()
    except Exception as e:
        return False, f"{type(e).__name__}: {e}"


def adb_shell(args):
    """确保连接后执行 adb shell；掉线(offline)时自动重连一次再重试。返回 (ok, output)。"""
    def _run():
        subprocess.run([ADB, "connect", CFG["adb_serial"]],
                       capture_output=True, text=True, timeout=8)
        r = subprocess.run([ADB, "-s", CFG["adb_serial"], "shell"] + args,
                           capture_output=True, text=True, timeout=12)
        return (r.stdout or "") + (r.stderr or "")
    try:
        out = _run()
        low = out.lower()
        if "offline" in low or "no devices" in low or "device not found" in low:
            adb_reconnect()
            out = _run()
        ok = ("Error" not in out) and ("Exception" not in out) \
            and ("offline" not in out.lower())
        return ok, out.strip()
    except Exception as e:
        return False, f"{type(e).__name__}: {e}"


PAGE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no, viewport-fit=cover">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="theme-color" content="#000000">
<title>魔投遥控器</title>
<script>
  // iOS 「添加到主屏幕」+ black-translucent 下，100dvh 会扣掉顶部状态栏，
  // 但页面仍从屏幕 y=0 开始，结果底部短一截。仅主屏幕模式改用完整屏幕高度；
  // Safari/Chrome 保持原有 100dvh 行为。
  (function () {
    if (window.navigator.standalone !== true) return;
    var root = document.documentElement;
    root.classList.add('ios-standalone');
    function syncStandaloneHeight() {
      var sw = Number(window.screen && window.screen.width) || window.innerWidth || 0;
      var sh = Number(window.screen && window.screen.height) || window.innerHeight || 0;
      var portrait = window.innerHeight >= window.innerWidth;
      var screenHeight = portrait ? Math.max(sw, sh) : Math.min(sw, sh);
      var viewportHeight = Math.max(window.innerHeight || 0, root.clientHeight || 0);
      root.style.setProperty('--standalone-height', Math.max(screenHeight, viewportHeight) + 'px');
    }
    syncStandaloneHeight();
    window.addEventListener('resize', syncStandaloneHeight);
    window.addEventListener('orientationchange', syncStandaloneHeight);
    window.addEventListener('pageshow', syncStandaloneHeight);
    setTimeout(syncStandaloneHeight, 300);
  })();
</script>
<style>
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body { height: 100%; background: #000; }
  body {
    margin: 0; height: 100vh; height: 100dvh; width: 100vw; overflow: hidden;
    background: #000;
    font-family: -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif;
    color: #e8e8f0; user-select: none; -webkit-user-select: none;
    touch-action: manipulation;
  }
  .remote {
    height: 100%; width: 100%;
    display: flex; flex-direction: column; align-items: center;
    justify-content: space-between;
    padding: max(env(safe-area-inset-top), 10px) 4vw max(env(safe-area-inset-bottom), 18px);
    background: linear-gradient(180deg, #000 0%, #000 calc(env(safe-area-inset-top) + 6px), #14141a 22%, #1e1e26 60%, #16161c 100%);
  }
  html.ios-standalone,
  html.ios-standalone body {
    height: var(--standalone-height, 100vh);
    min-height: var(--standalone-height, 100vh);
  }
  html.ios-standalone .remote { height: 100%; min-height: 100%; }

  .ic, .ic-fill { width: 1em; height: 1em; display: block; }
  .ic { fill: none; stroke: currentColor; stroke-width: 2; stroke-linecap: round; stroke-linejoin: round; }
  .ic-fill { fill: currentColor; stroke: none; }

  /* 顶排：主页(左) / 开关机(右) */
  .topbar {
    display: flex; justify-content: space-between; align-items: center;
    width: 100%; max-width: 440px;
  }
  .topbtn {
    width: clamp(52px, 14vw, 74px); height: clamp(52px, 14vw, 74px);
    border-radius: 50%; border: none; cursor: pointer;
    display: flex; align-items: center; justify-content: center;
    font-size: clamp(22px, 6vw, 30px);
    box-shadow: 0 4px 10px rgba(0,0,0,.45), inset 0 1px 2px rgba(255,255,255,.10);
    transition: transform .1s;
  }
  .topbtn.active { transform: scale(.9); }
  .home { background: linear-gradient(160deg, #40404b, #2a2a32); color: #dcdce8; }
  .pwr  { background: radial-gradient(circle at 50% 38%, #ff6b6b, #c0392b); color: #fff; }
  .recon { background: linear-gradient(160deg, #40404b, #2a2a32); color: #dcdce8; }
  .recon.spin .ic { animation: spin .7s linear infinite; }
  .recon.ok-flash  { background: radial-gradient(circle at 50% 38%, #47c26b, #2a9c4e); color: #fff; }
  .recon.err-flash { background: radial-gradient(circle at 50% 38%, #ff6b6b, #c0392b); color: #fff; }
  @keyframes spin { to { transform: rotate(360deg); } }

  /* 圆形方向盘：overflow:hidden 让方向键按下高亮被裁成扇形，与圆环形状一致 */
  .dpad {
    position: relative; overflow: hidden; flex-shrink: 0;
    width: min(78vw, 46vh); height: min(78vw, 46vh);
    border-radius: 50%;
    background: radial-gradient(circle at 50% 40%, #3d3d47, #1e1e26 75%);
    box-shadow: inset 0 2px 6px rgba(255,255,255,.08),
                inset 0 -4px 12px rgba(0,0,0,.55),
                0 8px 22px rgba(0,0,0,.5);
  }
  .dir {
    position: absolute; inset: 0; width: 100%; height: 100%;
    border: none; background: transparent; cursor: pointer;
    color: #c9ccdd; font-size: clamp(32px, 11vw, 58px); display: flex;
    transition: background .12s;
  }
  .up    { clip-path: polygon(50% 50%, 0 0, 100% 0);       align-items: flex-start; justify-content: center;     padding-top: 8%; }
  .down  { clip-path: polygon(50% 50%, 100% 100%, 0 100%); align-items: flex-end;   justify-content: center;     padding-bottom: 8%; }
  .left  { clip-path: polygon(50% 50%, 0 100%, 0 0);       align-items: center;     justify-content: flex-start; padding-left: 8%; }
  .right { clip-path: polygon(50% 50%, 100% 0, 100% 100%); align-items: center;     justify-content: flex-end;   padding-right: 8%; }
  .dir:hover  { background: rgba(255,255,255,.05); }
  .dir.active { background: rgba(90,139,255,.40); }

  .ok {
    position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%);
    width: 44%; height: 44%; border-radius: 50%; border: none; cursor: pointer;
    background: radial-gradient(circle at 50% 38%, #5a8bff, #274fce);
    color: #fff; font-size: clamp(22px, 6.5vw, 34px); font-weight: 700; letter-spacing: 1px;
    box-shadow: 0 5px 14px rgba(0,0,0,.55), inset 0 2px 3px rgba(255,255,255,.35);
    transition: transform .1s; z-index: 2;
  }
  .ok.active { transform: translate(-50%, -50%) scale(.93); }

  /* 音量：居中竖向大圆角矩形，+ 在上 - 在下 */
  .volpill {
    display: flex; flex-direction: column; align-items: stretch; overflow: hidden;
    flex: 0 0 auto;
    width: clamp(58px, 15vw, 84px); height: clamp(190px, 44vw, 270px);
    border-radius: 999px;
    background: linear-gradient(160deg, #40404b, #2a2a32);
    box-shadow: 0 5px 14px rgba(0,0,0,.5), inset 0 1px 2px rgba(255,255,255,.10);
  }
  .volbtn {
    flex: 1; border: none; background: transparent; cursor: pointer;
    color: #dcdce8; font-size: clamp(24px, 7vw, 34px);
    display: flex; align-items: center; justify-content: center;
    transition: background .12s;
  }
  .volbtn:first-child { border-bottom: 1px solid rgba(255,255,255,.08); }
  .volbtn.active { background: rgba(90,139,255,.38); }

  /* 最下两排功能键：第一排 返回/菜单，第二排 YouTube/模式 */
  .funcs {
    display: flex; flex-direction: column;
    gap: clamp(10px, 3vw, 18px); width: 100%; max-width: 460px;
  }
  .func {
    display: flex; justify-content: center; align-items: stretch;
    gap: clamp(12px, 4vw, 24px); width: 100%;
  }
  .fbtn {
    flex: 1; min-height: clamp(50px, 12vw, 66px);
    display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 3px;
    border: none; border-radius: 16px; cursor: pointer;
    background: linear-gradient(160deg, #40404b, #2a2a32);
    color: #e8e8f0; font-size: clamp(13px, 3.6vw, 16px); font-weight: 600;
    box-shadow: 0 4px 10px rgba(0,0,0,.4), inset 0 1px 2px rgba(255,255,255,.08);
    transition: transform .1s;
  }
  .fbtn .ic { font-size: clamp(20px, 5.5vw, 26px); }
  .fbtn small { font-size: clamp(11px, 3.2vw, 14px); color: #9a9db0; font-weight: 600; }
  .fbtn.active { transform: scale(.95); }
  .funcs .func:first-child .fbtn { min-height: clamp(64px, 16vw, 88px); }

  .kbtoggle { background: linear-gradient(160deg, #3a4a80, #2a3560); color: #dcdce8; font-size: clamp(20px, 5.5vw, 28px); }
  /* 键盘模式开启时，顶栏键盘按钮亮蓝高亮(激活态) */
  .remote.kbmode .kbtoggle { background: radial-gradient(circle at 50% 38%, #5a8bff, #274fce); color: #fff; box-shadow: 0 4px 10px rgba(0,0,0,.45), inset 0 1px 2px rgba(255,255,255,.20), 0 0 0 2px rgba(90,139,255,.55); }

  /* 键盘与功能键二选一：grid 同格堆叠，容器高恒为两者较大值，方向盘不随模式移动 */
  .swap { display: grid; width: 100%; max-width: 460px; }
  .swap > * { grid-area: 1 / 1; align-self: start; }
  .kb { display: flex; flex-direction: column; gap: clamp(6px,1.6vw,10px); visibility: hidden; }
  .remote.kbmode .funcs { visibility: hidden; }
  .remote.kbmode .kb { visibility: visible; }
  .kb-row { display: flex; justify-content: center; gap: clamp(5px,1.4vw,9px); }
  .kb-key {
    flex: 1; max-width: 62px; min-height: clamp(44px,11.5vw,60px);
    border: none; border-radius: 10px; cursor: pointer;
    background: linear-gradient(160deg, #40404b, #2a2a32);
    color: #e8e8f0; font-size: clamp(16px,4.8vw,21px); font-weight: 600;
    display: flex; align-items: center; justify-content: center;
    box-shadow: 0 3px 7px rgba(0,0,0,.4), inset 0 1px 2px rgba(255,255,255,.08);
    transition: transform .08s, background .1s;
  }
  .kb-key.active { transform: scale(.9); background: rgba(90,139,255,.5); }
  .kb-key.wide { flex: 1.6; max-width: 110px; font-size: clamp(13px,3.6vw,16px); color: #c7cad8; }
  .kb-key.close { background: linear-gradient(160deg, #c0392b, #8e2b22); color: #fff; }

  .haptic-hack {
    position: absolute; opacity: 0; pointer-events: none;
    width: 1px; height: 1px; overflow: hidden; left: -9999px;
  }
</style>
</head>
<body>
  <label id="haptic" class="haptic-hack" aria-hidden="true"><input type="checkbox" switch></label>

  <div class="remote">
    <div class="topbar">
      <button class="topbtn home" title="主页" onclick="press('HOME', this)">
        <svg viewBox="0 0 24 24" class="ic"><polyline points="4 11.5 12 4.5 20 11.5"/><polyline points="6.5 10 6.5 19 17.5 19 17.5 10"/></svg>
      </button>
      <button class="topbtn kbtoggle" title="键盘" onclick="toggleKb()">
        <svg viewBox="0 0 24 24" class="ic"><rect x="2.5" y="6.5" width="19" height="11" rx="2"/><line x1="6" y1="10" x2="18" y2="10"/><line x1="6" y1="13" x2="18" y2="13"/><line x1="9" y1="15.4" x2="15" y2="15.4"/></svg>
      </button>
      <button class="topbtn recon" title="重连ADB" onclick="reconnectAdb(this)">
        <svg viewBox="0 0 24 24" class="ic"><path d="M19.5 12 A7.5 7.5 0 1 1 17 6.3"/><polyline points="17 3 17 7 13 7"/></svg>
      </button>
      <button class="topbtn pwr" title="开关机" onclick="press('POWER', this)">
        <svg viewBox="0 0 24 24" class="ic"><line x1="12" y1="3" x2="12" y2="11.5"/><path d="M7.5 6.4 A7 7 0 1 0 16.5 6.4"/></svg>
      </button>
    </div>

    <div class="dpad">
      <button class="dir up"    title="上" onclick="press('UP', this)"><svg viewBox="0 0 24 24" class="ic-fill"><polygon points="12,7.5 16.5,15 7.5,15"/></svg></button>
      <button class="dir right" title="右" onclick="press('RIGHT', this)"><svg viewBox="0 0 24 24" class="ic-fill"><polygon points="16.5,12 9,7.5 9,16.5"/></svg></button>
      <button class="dir down"  title="下" onclick="press('DOWN', this)"><svg viewBox="0 0 24 24" class="ic-fill"><polygon points="12,16.5 7.5,9 16.5,9"/></svg></button>
      <button class="dir left"  title="左" onclick="press('LEFT', this)"><svg viewBox="0 0 24 24" class="ic-fill"><polygon points="7.5,12 15,7.5 15,16.5"/></svg></button>
      <button class="ok" title="确认" onclick="press('OK', this)">OK</button>
    </div>

    <div class="swap">
    <div class="funcs">
      <div class="func midrow">
        <button class="fbtn tall" title="返回" onclick="press('BACK', this)">
          <svg viewBox="0 0 24 24" class="ic"><line x1="20" y1="12" x2="6" y2="12"/><polyline points="12 6 6 12 12 18"/></svg>
          <small>返回</small>
        </button>
        <div class="volpill">
          <button class="volbtn" title="音量+" onclick="press('VOLUP', this)">
            <svg viewBox="0 0 24 24" class="ic"><line x1="12" y1="6" x2="12" y2="18"/><line x1="6" y1="12" x2="18" y2="12"/></svg>
          </button>
          <button class="volbtn" title="音量-" onclick="press('VOLDOWN', this)">
            <svg viewBox="0 0 24 24" class="ic"><line x1="6" y1="12" x2="18" y2="12"/></svg>
          </button>
        </div>
        <button class="fbtn tall" title="菜单" onclick="press('MENU', this)">
          <svg viewBox="0 0 24 24" class="ic"><line x1="4" y1="7" x2="20" y2="7"/><line x1="4" y1="12" x2="20" y2="12"/><line x1="4" y1="17" x2="20" y2="17"/></svg>
          <small>菜单</small>
        </button>
      </div>
      <div class="func">
        <button class="fbtn" onclick="launchApp('smarttube', this)"><small>YouTube</small></button>
        <button class="fbtn" id="biliBtn" onclick="launchApp('bilibili', this)"><small>bilibili</small></button>
      </div>
      <div class="func">
        <button class="fbtn wide" onclick="launchApp('dangbei', this)"><small>当贝桌面</small></button>
      </div>
    </div>
    <div class="kb" id="kb"></div>
    </div>
  </div>

<script>
  function haptic() {
    try { if (navigator.vibrate) navigator.vibrate(12); } catch (e) {}
    try { var l = document.getElementById('haptic'); if (l) l.click(); } catch (e) {}
  }
  function flash(el) {
    if (el) { el.classList.add('active'); setTimeout(() => el.classList.remove('active'), 140); }
  }

  async function press(name, el) {
    haptic(); flash(el);
    try { await fetch('/key?name=' + encodeURIComponent(name)); } catch (e) {}
  }
  async function launchApp(name, el) {
    haptic(); flash(el);
    try { await fetch('/app?name=' + encodeURIComponent(name)); } catch (e) {}
  }
  // 重连网络 ADB：设备休眠/重启后掉成 offline 时，一键恢复 App 启动能力
  async function reconnectAdb(el) {
    haptic();
    if (el) { el.classList.remove('ok-flash', 'err-flash'); el.classList.add('spin'); }
    let ok = false;
    try {
      const r = await fetch('/adb');
      const j = await r.json();
      ok = !!j.ok;
    } catch (e) {}
    if (el) {
      el.classList.remove('spin');
      el.classList.add(ok ? 'ok-flash' : 'err-flash');
      setTimeout(() => el.classList.remove('ok-flash', 'err-flash'), 1400);
    }
  }
  async function toggleMode(el) {
    haptic(); flash(el);
    try {
      const r = await fetch('/mode');
      const j = await r.json();
      if (j.label) el.textContent = j.label;
    } catch (e) {}
  }

  // ===== 屏幕键盘：点字母 -> 发对应 keycode(SOAP) 注入电视聚焦输入框 =====
  const PUNCT = { '.':56, ',':55, '/':76, '@':77, '-':69, '=':70, '+':81, '#':18, '*':17, ';':74, "'":75, ' ':62 };
  function codeForChar(ch) {
    if (ch >= 'a' && ch <= 'z') return 29 + (ch.charCodeAt(0) - 97);
    if (ch >= '0' && ch <= '9') return 7 + (ch.charCodeAt(0) - 48);
    if (ch in PUNCT) return PUNCT[ch];
    return null;
  }
  async function sendCode(code, el) {
    if (code == null) return;
    haptic(); flash(el);
    try { await fetch('/code?n=' + code); } catch (e) {}
  }
  function toggleKb() {
    document.querySelector('.remote').classList.toggle('kbmode');
  }
  (function buildKb() {
    const rows = ['1234567890', 'qwertyuiop', 'asdfghjkl', 'zxcvbnm', '.,/@-=+#*;'];
    const kb = document.getElementById('kb');
    rows.forEach(r => {
      const rowEl = document.createElement('div');
      rowEl.className = 'kb-row';
      for (const ch of r) {
        const b = document.createElement('button');
        b.className = 'kb-key'; b.textContent = ch;
        b.onclick = () => sendCode(codeForChar(ch), b);
        rowEl.appendChild(b);
      }
      kb.appendChild(rowEl);
    });
    const fr = document.createElement('div');
    fr.className = 'kb-row';
    [['删除', 67, 'wide'], ['空格', 62, 'wide'], ['回车', 66, 'wide']]
      .forEach(([t, c, cls]) => {
        const b = document.createElement('button');
        b.className = 'kb-key ' + cls; b.textContent = t;
        b.onclick = (c === null) ? () => toggleKb() : () => sendCode(c, b);
        fr.appendChild(b);
      });
    kb.appendChild(fr);
  })();

  const KEYMAP = {
    ArrowUp: 'UP', ArrowDown: 'DOWN', ArrowLeft: 'LEFT', ArrowRight: 'RIGHT',
    Enter: 'OK', Backspace: 'BACK', Escape: 'BACK', Home: 'HOME'
  };
  document.addEventListener('keydown', (e) => {
    if (document.querySelector('.remote').classList.contains('kbmode')) {
      let code = null;
      if (e.key === ' ') code = 62;
      else if (e.key === 'Backspace') code = 67;
      else if (e.key === 'Enter') code = 66;
      else if (e.key === 'Escape') { e.preventDefault(); toggleKb(); return; }
      else if (e.key.length === 1) code = codeForChar(e.key.toLowerCase());
      if (code != null) { e.preventDefault(); sendCode(code, null); return; }
    }
    const name = KEYMAP[e.key];
    if (name) {
      e.preventDefault();
      const map = { UP:'.up', DOWN:'.down', LEFT:'.left', RIGHT:'.right', OK:'.ok', BACK:'.func .fbtn', HOME:'.home' };
      press(name, document.querySelector(map[name]));
    }
  });
</script>
</body>
</html>
"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def _send(self, status, body, ctype="application/json; charset=utf-8"):
        data = body.encode("utf-8") if isinstance(body, str) else body
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        parsed = urlparse(self.path)
        path, qs = parsed.path, parse_qs(parsed.query)

        if path in ("/", "/index.html"):
            self._send(200, PAGE, "text/html; charset=utf-8")
            return

        if path == "/key":
            name = (qs.get("name") or [""])[0].upper()
            code = KEYCODES.get(name)
            if code is None:
                self._send(400, json.dumps({"ok": False, "error": f"unknown key {name}"}))
                return
            try:
                status, raw = send_keycode(code)
                self._send(200, json.dumps({"ok": status == 200, "status": status,
                                            "name": name, "code": code, "raw": raw[:200]}))
            except Exception as e:
                self._send(200, json.dumps({"ok": False, "status": 0, "name": name,
                                            "error": f"{type(e).__name__}: {e}"}))
            return

        if path == "/code":
            raw_n = (qs.get("n") or [""])[0]
            try:
                n = int(raw_n)
            except ValueError:
                self._send(400, json.dumps({"ok": False, "error": f"bad code {raw_n}"}))
                return
            if not (0 <= n <= 255):
                self._send(400, json.dumps({"ok": False, "error": f"code out of range {n}"}))
                return
            try:
                status, raw = send_keycode(n)
                self._send(200, json.dumps({"ok": status == 200, "status": status,
                                            "code": n, "raw": raw[:200]}))
            except Exception as e:
                self._send(200, json.dumps({"ok": False, "status": 0, "code": n,
                                            "error": f"{type(e).__name__}: {e}"}))
            return

        if path == "/app":
            name = (qs.get("name") or [""])[0].lower()
            if name == "smarttube":
                ok, out = adb_shell(["am", "start", "--user", "0", "-n", SMARTTUBE_COMPONENT])
                self._send(200, json.dumps({"ok": ok, "app": "SmartTube", "out": out[:300]}))
            elif name == "bilibili":
                ok, out = adb_shell(["am", "start", "--user", "0",
                                     "-a", "android.intent.action.MAIN",
                                     "-c", "android.intent.category.LAUNCHER",
                                     "-n", BILIBILI_COMPONENT])
                self._send(200, json.dumps({"ok": ok, "app": "bilibili", "out": out[:300]}))
            elif name == "dangbei":
                ok, out = adb_shell(["am", "start", "--user", "0",
                                     "-a", "android.intent.action.MAIN",
                                     "-c", "android.intent.category.LAUNCHER",
                                     "-n", DANGBEI_COMPONENT])
                self._send(200, json.dumps({"ok": ok, "app": "dangbei", "out": out[:300]}))
            else:
                self._send(400, json.dumps({"ok": False, "error": f"unknown app {name}"}))
            return

        if path == "/adb":
            ok, out = adb_reconnect()
            self._send(200, json.dumps({"ok": ok, "out": out[:300]}))
            return

        if path == "/mode":
            # 服务端记状态翻转：当前娱乐 -> 进钉钉；当前钉钉 -> 回娱乐(HOME)
            target = "ding" if CFG["mode"] == "entertainment" else "entertainment"
            try:
                if target == "ding":
                    status, raw = send_setting("privateStartDingMode")
                    ok = status == 200 and '"success":true' in raw
                    label = "娱乐 / 钉钉 模式 · 当前钉钉"
                else:
                    status, raw = send_keycode(KEYCODES["HOME"])
                    ok = status == 200
                    label = "娱乐 / 钉钉 模式 · 当前娱乐"
                if ok:
                    CFG["mode"] = target
                self._send(200, json.dumps({"ok": ok, "mode": CFG["mode"],
                                            "label": label, "status": status}))
            except Exception as e:
                self._send(200, json.dumps({"ok": False, "mode": CFG["mode"],
                                            "label": "娱乐 / 钉钉 模式",
                                            "error": f"{type(e).__name__}: {e}"}))
            return

        self._send(404, json.dumps({"ok": False, "error": "not found"}))


def main():
    ap = argparse.ArgumentParser(description="MoTou 遥控器 Web 应用")
    ap.add_argument("--ip", default=DEVICE_IP, help="设备 IP (默认 192.168.1.46)")
    ap.add_argument("--port", type=int, default=8000, help="Web 服务端口 (默认 8000)")
    ap.add_argument("--host", default="0.0.0.0", help="监听地址 (默认 0.0.0.0)")
    args = ap.parse_args()

    CFG["ip"] = args.ip
    CFG["adb_serial"] = f"{args.ip}:5555"
    CFG["key_url"], CFG["set_url"] = discover_urls(args.ip)

    srv = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"[+] 魔投遥控器已启动: http://127.0.0.1:{args.port}")
    print(f"    目标设备 : {args.ip}:{DESC_PORT}  (ADB: {CFG['adb_serial']})")
    print(f"    按键URL  : {CFG['key_url']}")
    print(f"    设置URL  : {CFG['set_url']}")
    print("    Ctrl+C 停止")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        print("\n[+] 已停止")
        srv.shutdown()


if __name__ == "__main__":
    main()
