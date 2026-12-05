"""LAN addresses and the glasses://pair URI (PROTOCOL §10)."""

from __future__ import annotations

import ipaddress
import re
import socket
import subprocess
from urllib.parse import parse_qs, quote, urlsplit

_IFACE = re.compile(r"^([A-Za-z0-9_.-]+): flags=")
_INET = re.compile(r"^\s+inet (\d+\.\d+\.\d+\.\d+)\b")
MAX_HOSTS = 8


def parse_ifconfig(output: str) -> list[str]:
    """IPv4 addresses that a phone on the LAN could reach, en0 first."""
    found: list[tuple[str, str]] = []
    iface = ""
    for line in output.splitlines():
        m = _IFACE.match(line)
        if m:
            iface = m.group(1)
            continue
        m = _INET.match(line)
        if not m:
            continue
        try:
            ip = ipaddress.IPv4Address(m.group(1))
        except ValueError:
            continue
        if ip.is_loopback or ip.is_link_local or ip.is_unspecified or ip.is_multicast:
            continue
        found.append((iface, str(ip)))
    found.sort(key=lambda x: (x[0] != "en0", not x[0].startswith("en")))
    out: list[str] = []
    for _, ip_s in found:
        if ip_s not in out:
            out.append(ip_s)
    return out[:MAX_HOSTS]


def lan_addresses() -> list[str]:
    """Blocking (runs ifconfig): call it in a thread from async code."""
    try:
        res = subprocess.run(["/sbin/ifconfig"], capture_output=True, text=True, timeout=5, check=False)
        hosts = parse_ifconfig(res.stdout)
    except (OSError, subprocess.SubprocessError):
        hosts = []
    if not hosts:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.connect(("192.0.2.1", 9))  # TEST-NET, no packet is sent for UDP connect
                ip = s.getsockname()[0]
            if not ipaddress.IPv4Address(ip).is_loopback:
                hosts = [ip]
        except OSError:
            pass
    return hosts


def mac_name() -> str:
    name = socket.gethostname()
    for suffix in (".local", ".lan", ".home"):
        if name.endswith(suffix):
            name = name[: -len(suffix)]
    return name[:64]


def build_pairing_uri(hosts: list[str], port: int, token: str, name: str) -> str:
    host_part = ",".join(quote(h, safe=".:[]") for h in hosts[:MAX_HOSTS])
    uri = f"glasses://pair?v=1&hosts={host_part}&port={port}&token={token}"
    if name:
        uri += f"&name={quote(name[:64], safe='')}"
    return uri


def parse_pairing_uri(uri: str) -> dict[str, object]:
    """Inverse of build_pairing_uri, shaped like pairing.schema.json."""
    parts = urlsplit(uri)
    if parts.scheme != "glasses" or parts.netloc != "pair":
        raise ValueError("not an glasses://pair URI")
    q = parse_qs(parts.query, keep_blank_values=True)

    def one(key: str) -> str:
        values = q.get(key)
        if not values:
            raise ValueError(f"missing {key}")
        return values[0]

    out: dict[str, object] = {
        "v": int(one("v")),
        "hosts": [h for h in one("hosts").split(",") if h],
        "port": int(one("port")),
        "token": one("token"),
    }
    if "name" in q:
        out["name"] = q["name"][0]
    return out
