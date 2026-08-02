#!/usr/bin/env python3
"""YunOS 官方 ras-nopoll 通道的本地、一次性诊断 relay。

用途仅限已授权设备恢复：

* DNS 只覆盖 ``ra.yunos.com``，其余查询转发给指定上游 DNS；
* TLS/WebSocket 只接受设备主动连入；
* 不提供 HTTP、Web 或网络侧的任意命令入口；
* 要发送的命令只能在进程启动时通过 ``--command`` 明确给出。

设备的 ras-nopoll 会以 root 执行服务端文本命令。先使用只写
``/data/local/tmp`` 的探针验证身份，确认回滚通道后再考虑系统修改。
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import ipaddress
import json
import re
import socket
import socketserver
import ssl
import struct
import sys
import threading
import time
from typing import Iterable
from urllib.parse import parse_qs, urlsplit


WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def command_event(command: str) -> bytes:
    """Encode the command frame expected by ras-nopoll 2.1.6."""
    payload = {
        "type": "event",
        "action": command,
        "timestamp": str(int(time.time() * 1000)),
    }
    return json.dumps(
        payload,
        ensure_ascii=False,
        separators=(",", ":"),
    ).encode("utf-8")


def log(message: str) -> None:
    print(time.strftime("%Y-%m-%d %H:%M:%S"), message, flush=True)


def recv_exact(stream: socket.socket, length: int) -> bytes:
    chunks = bytearray()
    while len(chunks) < length:
        chunk = stream.recv(length - len(chunks))
        if not chunk:
            raise ConnectionError("连接提前关闭")
        chunks.extend(chunk)
    return bytes(chunks)


def read_http_headers(stream: socket.socket, limit: int = 16_384) -> bytes:
    data = bytearray()
    while b"\r\n\r\n" not in data:
        chunk = stream.recv(2048)
        if not chunk:
            raise ConnectionError("WebSocket 握手前连接关闭")
        data.extend(chunk)
        if len(data) > limit:
            raise ValueError("WebSocket 请求头过大")
    return bytes(data)


def websocket_handshake(stream: socket.socket) -> str:
    request = read_http_headers(stream).decode("iso-8859-1", "replace")
    lines = request.split("\r\n")
    request_line = lines[0]
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" not in line:
            continue
        name, value = line.split(":", 1)
        headers[name.strip().lower()] = value.strip()
    key = headers.get("sec-websocket-key")
    if not key:
        raise ValueError("缺少 Sec-WebSocket-Key")
    accept = base64.b64encode(
        hashlib.sha1((key + WEBSOCKET_GUID).encode("ascii")).digest()
    ).decode("ascii")
    requested_protocols = {
        item.strip() for item in headers.get("sec-websocket-protocol", "").split(",")
    }
    protocol = "echo-protocol" if "echo-protocol" in requested_protocols else ""
    response = [
        "HTTP/1.1 101 Switching Protocols",
        "Upgrade: websocket",
        "Connection: Upgrade",
        f"Sec-WebSocket-Accept: {accept}",
    ]
    if protocol:
        response.append(f"Sec-WebSocket-Protocol: {protocol}")
    stream.sendall(("\r\n".join(response) + "\r\n\r\n").encode("ascii"))
    return request_line


def request_uuid(request_line: str) -> str:
    """Return the ras UUID carried in the WebSocket request target."""
    parts = request_line.split(" ", 2)
    if len(parts) < 2:
        return ""
    values = parse_qs(urlsplit(parts[1]).query).get("value", [])
    return values[0].strip().upper() if values else ""


def device_wlan_mac(payload: bytes) -> str:
    """Return wlanMac from a ras deviceInfo event, or an empty string."""
    try:
        event = json.loads(payload.decode("utf-8"))
        if event.get("action") != "deviceInfo":
            return ""
        return str(event["data"]["mac"]["wlanMac"]).strip().lower()
    except (KeyError, TypeError, ValueError, UnicodeDecodeError):
        return ""


def send_frame(stream: socket.socket, opcode: int, payload: bytes) -> None:
    header = bytearray([0x80 | (opcode & 0x0F)])
    length = len(payload)
    if length < 126:
        header.append(length)
    elif length <= 0xFFFF:
        header.extend((126,))
        header.extend(struct.pack("!H", length))
    else:
        header.extend((127,))
        header.extend(struct.pack("!Q", length))
    stream.sendall(bytes(header) + payload)


def recv_frame(stream: socket.socket) -> tuple[int, bytes]:
    first, second = recv_exact(stream, 2)
    opcode = first & 0x0F
    length = second & 0x7F
    if length == 126:
        length = struct.unpack("!H", recv_exact(stream, 2))[0]
    elif length == 127:
        length = struct.unpack("!Q", recv_exact(stream, 8))[0]
    if length > 4 * 1024 * 1024:
        raise ValueError(f"WebSocket 帧过大: {length}")
    mask = recv_exact(stream, 4) if second & 0x80 else b""
    payload = bytearray(recv_exact(stream, length))
    if mask:
        for index in range(length):
            payload[index] ^= mask[index % 4]
    return opcode, bytes(payload)


def parse_dns_question(packet: bytes) -> tuple[str, int, int, bytes]:
    if len(packet) < 12 or struct.unpack_from("!H", packet, 4)[0] != 1:
        raise ValueError("只支持单问题 DNS 查询")
    labels: list[str] = []
    offset = 12
    while True:
        if offset >= len(packet):
            raise ValueError("DNS 名称越界")
        size = packet[offset]
        offset += 1
        if size == 0:
            break
        if size & 0xC0 or size > 63 or offset + size > len(packet):
            raise ValueError("DNS 查询名称格式错误")
        labels.append(packet[offset : offset + size].decode("ascii"))
        offset += size
    if offset + 4 > len(packet):
        raise ValueError("DNS question 被截断")
    query_type, query_class = struct.unpack_from("!HH", packet, offset)
    question = packet[12 : offset + 4]
    return ".".join(labels).lower(), query_type, query_class, question


class RelayState:
    def __init__(self, args: argparse.Namespace):
        self.hostname = args.hostname.rstrip(".").lower()
        self.target_ip = ipaddress.IPv4Address(args.target_ip)
        self.upstream = (args.upstream_dns, 53)
        self.commands: tuple[str, ...] = tuple(args.command)
        self.command_delay = args.command_delay
        self.response_wait = args.response_wait
        self.repeat_commands = args.repeat_commands
        self.expected_uuid = (args.expected_uuid or "").strip().upper()
        self.expected_wlan_mac = (args.expected_wlan_mac or "").strip().lower()
        self.connection_seen = threading.Event()
        self._command_lock = threading.Lock()
        self._commands_claimed = False

    def claim_commands(self) -> tuple[str, ...]:
        with self._command_lock:
            if self.repeat_commands:
                return self.commands
            if self._commands_claimed:
                return ()
            self._commands_claimed = True
            return self.commands

    def release_commands(self) -> None:
        if self.repeat_commands:
            return
        with self._command_lock:
            self._commands_claimed = False

    def dns_response(self, packet: bytes) -> bytes:
        name, query_type, query_class, question = parse_dns_question(packet)
        if name == self.hostname and query_class == 1:
            answer = b""
            if query_type == 1:  # A
                answer = (
                    b"\xc0\x0c"
                    + struct.pack("!HHIH", 1, 1, 1, 4)
                    + self.target_ip.packed
                )
            flags = 0x8180
            return (
                packet[:2]
                + struct.pack("!HHHHH", flags, 1, 1 if answer else 0, 0, 0)
                + question
                + answer
            )
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as upstream:
            upstream.settimeout(3)
            upstream.sendto(packet, self.upstream)
            response, _ = upstream.recvfrom(65_535)
            return response


class DnsUdpHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        packet, output = self.request
        try:
            response = self.server.state.dns_response(packet)  # type: ignore[attr-defined]
            output.sendto(response, self.client_address)
        except Exception as exc:
            log(f"DNS/UDP {self.client_address[0]} 处理失败: {exc}")


class DnsTcpHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        try:
            length = struct.unpack("!H", recv_exact(self.request, 2))[0]
            packet = recv_exact(self.request, length)
            response = self.server.state.dns_response(packet)  # type: ignore[attr-defined]
            self.request.sendall(struct.pack("!H", len(response)) + response)
        except Exception as exc:
            log(f"DNS/TCP {self.client_address[0]} 处理失败: {exc}")


class WebSocketHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        state: RelayState = self.server.state  # type: ignore[attr-defined]
        peer = f"{self.client_address[0]}:{self.client_address[1]}"
        try:
            self.request.settimeout(12)
            request_line = websocket_handshake(self.request)
            log(f"ras-nopoll 已连接 {peer}: {request_line}")

            actual_uuid = request_uuid(request_line)
            if state.expected_uuid and actual_uuid != state.expected_uuid:
                log(
                    "拒绝 UUID 不匹配的连接: "
                    f"actual={actual_uuid or '<missing>'}"
                )
                send_frame(self.request, 8, b"")
                return

            # 设备通常先上报 deviceInfo；没有上报也不阻塞命令。
            first_payload = b""
            try:
                opcode, payload = recv_frame(self.request)
                if opcode == 1:
                    first_payload = payload
                    log("设备首帧: " + payload.decode("utf-8", "replace")[:1000])
                elif opcode == 9:
                    send_frame(self.request, 10, payload)
            except socket.timeout:
                if state.expected_wlan_mac:
                    log("拒绝未上报 deviceInfo 的连接")
                    send_frame(self.request, 8, b"")
                    return
                log("设备未在握手后主动上报，继续发送显式命令")

            if state.expected_wlan_mac:
                actual_wlan_mac = device_wlan_mac(first_payload)
                if actual_wlan_mac != state.expected_wlan_mac:
                    log(
                        "拒绝 wlanMac 不匹配的连接: "
                        f"actual={actual_wlan_mac or '<missing>'}"
                    )
                    send_frame(self.request, 8, b"")
                    return

            state.connection_seen.set()

            commands = state.claim_commands()
            commands_sent = False
            try:
                if not commands:
                    log("命令批次已发送，本次连接不重复执行")
                for command in commands:
                    time.sleep(state.command_delay)
                    log(f"发送命令: {command}")
                    send_frame(self.request, 1, command_event(command))
                commands_sent = True
            finally:
                if commands and not commands_sent:
                    state.release_commands()

            deadline = time.monotonic() + state.response_wait
            while time.monotonic() < deadline:
                self.request.settimeout(max(0.2, deadline - time.monotonic()))
                try:
                    opcode, payload = recv_frame(self.request)
                except socket.timeout:
                    break
                if opcode == 1:
                    log("设备响应: " + payload.decode("utf-8", "replace")[:4000])
                elif opcode == 9:
                    send_frame(self.request, 10, payload)
                elif opcode == 8:
                    break
            send_frame(self.request, 8, b"")
        except Exception as exc:
            log(f"WebSocket {peer} 失败: {type(exc).__name__}: {exc}")


class ThreadedUdpServer(socketserver.ThreadingMixIn, socketserver.UDPServer):
    daemon_threads = True
    allow_reuse_address = True


class ThreadedTcpServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    daemon_threads = True
    allow_reuse_address = True


class TlsWebSocketServer(ThreadedTcpServer):
    def __init__(self, address: tuple[str, int], state: RelayState,
                 certificate: str, key: str, legacy_tls: bool = False):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        if legacy_tls:
            # Early YunOS ras-nopoll builds only negotiate TLS 1.0 and old
            # cipher suites. This must remain an explicit compatibility mode.
            context.minimum_version = ssl.TLSVersion.TLSv1
            context.set_ciphers("DEFAULT:@SECLEVEL=0")
        context.load_cert_chain(certificate, key)
        self.tls_context = context
        self.state = state
        super().__init__(address, WebSocketHandler)

    def get_request(self) -> tuple[socket.socket, tuple[str, int]]:
        stream, address = super().get_request()
        try:
            return self.tls_context.wrap_socket(stream, server_side=True), address
        except BaseException as exc:
            log(
                f"TLS {address[0]}:{address[1]} 握手失败: "
                f"{type(exc).__name__}: {exc}"
            )
            stream.close()
            raise


def serve(servers: Iterable[socketserver.BaseServer]) -> None:
    threads = []
    for server in servers:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        threads.append(thread)
    try:
        while all(thread.is_alive() for thread in threads):
            time.sleep(0.5)
    except KeyboardInterrupt:
        log("收到退出信号")
    finally:
        for server in servers:
            server.shutdown()
            server.server_close()


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--target-ip", required=True, help="ra.yunos.com 应解析到的 relay IPv4")
    result.add_argument("--upstream-dns", default="8.8.8.8")
    result.add_argument("--hostname", default="ra.yunos.com")
    result.add_argument("--dns-port", type=int, default=53)
    result.add_argument("--wss-port", type=int, default=443)
    result.add_argument("--cert", help="本地 WSS 证书；--plain-ws 时不需要")
    result.add_argument("--key", help="本地 WSS 私钥；--plain-ws 时不需要")
    result.add_argument(
        "--legacy-tls",
        action="store_true",
        help="允许 TLS 1.0/旧密码套件；仅用于确认需要它的早期 YunOS 固件",
    )
    result.add_argument(
        "--plain-ws",
        action="store_true",
        help="本地监听明文 WebSocket，供在外层终止 TLS 的临时隧道使用",
    )
    result.add_argument("--command", action="append", required=True,
                        help="连接后发送的固定命令；可重复")
    result.add_argument("--command-delay", type=float, default=1.0)
    result.add_argument("--response-wait", type=float, default=8.0)
    result.add_argument(
        "--expected-uuid",
        help="仅向 WebSocket URL 中 UUID 完全匹配的设备发送命令",
    )
    result.add_argument(
        "--expected-wlan-mac",
        help="仅向 deviceInfo 中 wlanMac 完全匹配的设备发送命令",
    )
    result.add_argument(
        "--repeat-commands",
        action="store_true",
        help="每次重连都重复命令；默认只发送一次以避免重复系统修改",
    )
    return result


def main() -> int:
    args = parser().parse_args()
    if not 1 <= args.dns_port <= 65_535 or not 1 <= args.wss_port <= 65_535:
        print("端口必须在 1-65535", file=sys.stderr)
        return 2
    if not args.plain_ws and (not args.cert or not args.key):
        print("本地 WSS 模式必须同时提供 --cert 和 --key", file=sys.stderr)
        return 2
    if args.expected_uuid and not re.fullmatch(
        r"[Gg]?[0-9A-Fa-f]{32}", args.expected_uuid
    ):
        print(
            "--expected-uuid 必须是 32 位十六进制字符串，"
            "或天猫精灵使用的 G + 32 位十六进制字符串",
            file=sys.stderr,
        )
        return 2
    if args.expected_wlan_mac and not re.fullmatch(
        r"(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}", args.expected_wlan_mac
    ):
        print("--expected-wlan-mac 必须是冒号分隔的 6 字节 MAC", file=sys.stderr)
        return 2
    state = RelayState(args)
    udp = ThreadedUdpServer(("0.0.0.0", args.dns_port), DnsUdpHandler)
    tcp = ThreadedTcpServer(("0.0.0.0", args.dns_port), DnsTcpHandler)
    udp.state = state  # type: ignore[attr-defined]
    tcp.state = state  # type: ignore[attr-defined]
    if args.plain_ws:
        wss = ThreadedTcpServer(("0.0.0.0", args.wss_port), WebSocketHandler)
        wss.state = state  # type: ignore[attr-defined]
        websocket_label = "WS"
    else:
        wss = TlsWebSocketServer(
            ("0.0.0.0", args.wss_port),
            state,
            args.cert,
            args.key,
            legacy_tls=args.legacy_tls,
        )
        websocket_label = "WSS"
    log(
        f"DNS :{args.dns_port} 覆盖 {state.hostname} -> {state.target_ip}；"
        f"{websocket_label} :{args.wss_port}；命令数 {len(state.commands)}"
    )
    serve((udp, tcp, wss))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
