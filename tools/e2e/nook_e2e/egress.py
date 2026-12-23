"""Egress gate (ADR-054, TEST_REPORT F6 and F8): watches every socket the app's UID holds during a run.

A device-side loop reads /proc/net/{tcp,tcp6,udp,udp6} about five times a second and streams it back. The host keeps
every endpoint owned by the app's UID and allows only the TCP endpoints the app is configured to use: the default
brokers' (host, port) pairs from core/signaling's Brokers.kt, whose host names config/egress/allowlist.txt must also
list. Everything else fails the run:
- a TCP connection, or an attempt, to any other address or port;
- any listening socket;
- any UDP socket outside a peer session window, except DNS: the platform resolver (netd) charges its query sockets
  to the asking app's UID, so queries to the network's own DNS servers (port 53, or 853 for private DNS) are allowed.
- in a peer session window, UDP is allowed only as WebRTC uses it (below). The runner opens the window for a call
  (M4, ADR-061, [EgressMonitor.calling]) and, from M5, from the moment pairing is confirmed ([EgressMonitor.peer]):
  paired phones with Nook open keep a quiet chat session, which is a WebRTC connection like a call (ADR-065). Before
  pairing, UDP stays forbidden. Within the window, libwebrtc's default-route probe (a UDP socket connected to
  8.8.8.8:53 or [2001:4860:4860::8888]:53 to learn the local address, which sends no packet; this is from the
  library's source, not from a capture) is also allowed. Otherwise UDP is allowed only as
  WebRTC uses it: connected sockets to the default STUN endpoints from core/rtc's IceServers.kt (each host on the
  allowlist), and unconnected sockets, which WebRTC uses for ICE checks and media with the partner. Their destination
  is not visible in /proc/net, so the call window must be as short as the call; the runtime EgressPolicy (STUN and
  TURN only from the policy) and the in-process tests are the layers that check where those packets go.

The gate also fails closed when it cannot watch: a /proc/net file that cannot be read, a reader that stopped, or a run
that never saw a single broker connection although it paired (the caller's positive control).

Limits, stated honestly:
- Sampling can miss a connection that opens and closes within one interval (about 200 ms). Long-lived broker
  connections are always seen. The runtime EgressPolicy and the idle-traffic smoke test are the other layers.
- Matching is by address. A host behind a CDN can answer differently from one query to the next, so an unknown
  address triggers a fresh resolution of every allowed host before it counts as a violation.
- The gate sees DNS traffic to the resolver but not the names asked for, so it cannot tell which hosts the app looked
  up. It sees where the app connects.
"""
from __future__ import annotations

import re
import socket
import threading
import time
from dataclasses import dataclass, field

from .adb import Device

LOOP = ("while :; do for f in /proc/net/tcp /proc/net/tcp6 /proc/net/udp /proc/net/udp6; do "
        "echo \"## $f\"; cat $f 2>/dev/null || echo \"##ERR $f\"; done; echo '##END'; sleep 0.2; done")
TCP_LISTEN = "0A"
DNS_PORTS = {53, 853}
DNS_ADDRESSES = re.compile(r"DnsAddresses: \[([^\]]*)\]")


# libwebrtc's kPublicIPv4Host / kPublicIPv6Host with kPublicPort (rtc_base/network.cc): the default-route probe.
WEBRTC_ROUTE_PROBES = {("8.8.8.8", 53), ("2001:4860:4860::8888", 53)}


def dns_servers(device: Device) -> set[str]:
    """The device's current DNS servers, from every network's link properties."""
    out = device.sh("dumpsys connectivity", check=False, timeout=60)
    servers = set()
    for group in DNS_ADDRESSES.findall(out):
        for item in group.split(","):
            item = item.strip().lstrip("/")
            if item:
                servers.add(item)
    return servers
BROKER = re.compile(r'EgressEndpoint\(\s*"([^"]+)"\s*,\s*(\d+)\s*,\s*EgressPurpose\.Broker\s*\)')
STUN = re.compile(r'EgressEndpoint\(\s*"([^"]+)"\s*,\s*([\d_]+)\s*,\s*EgressPurpose\.Stun\s*\)')


def read_allowlist(path: str) -> list[str]:
    with open(path, encoding="utf-8") as f:
        return [line.strip() for line in f if line.strip() and not line.startswith("#")]


def stun_endpoints(ice_kt: str, allowlist: str) -> set[tuple[str, int]]:
    """(host, port) of the default STUN servers; each host must also be on the egress allowlist."""
    with open(ice_kt, encoding="utf-8") as f:
        found = {(host, int(port.replace("_", ""))) for host, port in STUN.findall(f.read())}
    if not found:
        raise RuntimeError(f"no STUN endpoints found in {ice_kt}")
    missing = {h for h, _ in found} - set(read_allowlist(allowlist))
    if missing:
        raise RuntimeError(f"STUN servers not on the egress allowlist: {sorted(missing)}")
    return found


def broker_endpoints(brokers_kt: str, allowlist: str) -> set[tuple[str, int]]:
    """(host, port) of the default brokers; each host must also be on the egress allowlist."""
    with open(brokers_kt, encoding="utf-8") as f:
        found = {(host, int(port)) for host, port in BROKER.findall(f.read())}
    hosts = set(read_allowlist(allowlist))
    if not found:
        raise RuntimeError(f"no broker endpoints found in {brokers_kt}")
    missing = {h for h, _ in found} - hosts
    if missing:
        raise RuntimeError(f"brokers not on the egress allowlist: {sorted(missing)}")
    return found


def resolve(hosts: set[str]) -> dict[str, str]:
    """Address -> host name, from the host machine's resolver (the emulator forwards DNS to it)."""
    out: dict[str, str] = {}
    for host in hosts:
        try:
            for info in socket.getaddrinfo(host, None):
                out[info[4][0]] = host
        except OSError:
            pass
    return out


def decode_address(hex_addr: str) -> tuple[str, int]:
    ip_hex, port_hex = hex_addr.split(":")
    raw = bytes.fromhex(ip_hex)
    if len(raw) == 4:
        ip = socket.inet_ntoa(raw[::-1])
    else:
        raw = b"".join(raw[i:i + 4][::-1] for i in range(0, 16, 4))
        ip = socket.inet_ntop(socket.AF_INET6, raw)
        if ip.startswith("::ffff:"):
            ip = ip[len("::ffff:"):]
    return ip, int(port_hex, 16)


@dataclass(frozen=True)
class Endpoint:
    proto: str
    ip: str
    port: int
    state: str


@dataclass
class EgressReport:
    allowed: dict[str, set[Endpoint]] = field(default_factory=dict)
    violations: set[Endpoint] = field(default_factory=set)
    samples: int = 0
    errors: list[str] = field(default_factory=list)

    def summary(self) -> str:
        hosts = ", ".join(f"{h} ({len(e)} endpoints)" for h, e in sorted(self.allowed.items())) or "none"
        bad = ", ".join(f"{e.proto} {e.ip}:{e.port} state={e.state}" for e in sorted(
            self.violations, key=lambda e: (e.proto, e.ip, e.port))) or "none"
        errors = "; ".join(self.errors[:3]) or "none"
        return f"samples={self.samples}; allowed: {hosts}; violations: {bad}; errors: {errors}"


class EgressMonitor:
    """Context manager: start sampling on enter, stop on exit; read [report] afterwards."""

    def __init__(self, device: Device, package: str, endpoints: set[tuple[str, int]],
                 stun: set[tuple[str, int]] | None = None):
        self.device = device
        self.package = package
        self.endpoints = endpoints
        self.stun = stun or set()
        # Set by the runner for exactly the length of a call (plus a short grace while sockets close).
        self.calling = threading.Event()
        # Set by the runner once pairing is confirmed: quiet chat sessions (ADR-065) may run from then on.
        self.peer = threading.Event()
        self.hosts = {h for h, _ in endpoints} | {h for h, _ in self.stun}
        self.known = resolve(self.hosts)
        self.dns = dns_servers(device)
        self.report = EgressReport()
        self._proc = None
        self._thread: threading.Thread | None = None
        self._uid: str | None = None
        self._stopping = False

    def __enter__(self) -> "EgressMonitor":
        self._uid = self.device.uid_of(self.package)
        if self._uid is None:
            raise RuntimeError(f"{self.device.serial}: {self.package} is not installed")
        self._proc = self.device.popen_shell(LOOP)
        self._thread = threading.Thread(target=self._read, name=f"egress-{self.device.serial}", daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *exc) -> None:
        self._stopping = True
        if self._proc is not None:
            self._proc.kill()
            self._proc.wait(timeout=10)
        if self._thread is not None:
            self._thread.join(timeout=10)

    def healthy(self) -> bool:
        return self.report.samples > 0 and not self.report.errors

    def _read(self) -> None:
        current = ""
        try:
            assert self._proc is not None and self._proc.stdout is not None
            for raw in self._proc.stdout:
                line = raw.strip()
                if line.startswith("##ERR"):
                    if len(self.report.errors) < 10:
                        self.report.errors.append(f"cannot read {line[6:]}")
                    continue
                if line.startswith("##"):
                    if line == "##END":
                        self.report.samples += 1
                    current = line[3:]
                    continue
                parts = line.split()
                if len(parts) < 8 or parts[7] != self._uid or not parts[0].endswith(":"):
                    continue
                proto = "udp" if "udp" in current else "tcp"
                ip, port = decode_address(parts[2])
                self._classify(Endpoint(proto, ip, port, parts[3]), local=parts[1])
        except Exception as error:  # noqa: BLE001 - recorded, and the gate fails closed on it
            self.report.errors.append(f"reader stopped: {type(error).__name__}: {error}")
        if not self._stopping:
            self.report.errors.append("reader stopped before the run ended")

    def _classify(self, endpoint: Endpoint, local: str) -> None:
        if endpoint.proto == "tcp" and endpoint.state == TCP_LISTEN:
            self.report.violations.add(Endpoint("tcp-listen", *decode_address(local), endpoint.state))
            return
        if endpoint.port in DNS_PORTS and endpoint.ip not in self.dns:
            self.dns = dns_servers(self.device)  # The network may have changed since the last look.
        if endpoint.port in DNS_PORTS and endpoint.ip in self.dns:
            self.report.allowed.setdefault("dns (device resolver)", set()).add(endpoint)
            return
        if endpoint.proto == "udp":
            self._classify_udp(endpoint)
            return
        if endpoint.port == 0:
            return  # A TCP socket that has not been given a destination yet.
        host = self.known.get(endpoint.ip)
        if host is None:
            self.known.update(resolve(self.hosts))  # CDN answers rotate; look again before blaming the app.
            host = self.known.get(endpoint.ip)
        if host is None or (host, endpoint.port) not in self.endpoints:
            self.report.violations.add(endpoint)
        else:
            self.report.allowed.setdefault(host, set()).add(endpoint)


    def _classify_udp(self, endpoint: Endpoint) -> None:
        if not (self.calling.is_set() or self.peer.is_set()):
            self.report.violations.add(endpoint)
            return
        if endpoint.port == 0:
            # Unconnected: WebRTC's ICE and media sockets (sendto); the destination is not in /proc/net.
            self.report.allowed.setdefault("webrtc (unconnected UDP, in a peer session)", set()).add(endpoint)
            return
        if (endpoint.ip, endpoint.port) in WEBRTC_ROUTE_PROBES:
            # libwebrtc's BasicNetworkManager::QueryDefaultLocalAddress connects a UDP socket to a fixed public
            # address only to read which local address the OS would use; connecting a UDP socket sends nothing.
            self.report.allowed.setdefault("webrtc default-route probe (connect only)", set()).add(endpoint)
            return
        host = self.known.get(endpoint.ip)
        if host is None:
            self.known.update(resolve(self.hosts))
            host = self.known.get(endpoint.ip)
        if host is not None and (host, endpoint.port) in self.stun:
            self.report.allowed.setdefault(f"{host} (STUN)", set()).add(endpoint)
        else:
            self.report.violations.add(endpoint)


def wait_for_samples(monitor: EgressMonitor, count: int, timeout: float = 15) -> None:
    end = time.time() + timeout
    start = monitor.report.samples
    while monitor.report.samples - start < count and time.time() < end:
        time.sleep(0.1)
