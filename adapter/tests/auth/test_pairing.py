from __future__ import annotations

import argparse
from pathlib import Path

import pytest

from glasses_adapter.auth.pair_cli import pair_main
from glasses_adapter.auth.pairing import build_pairing_uri, parse_ifconfig, parse_pairing_uri
from glasses_adapter.config import Config
from tests.helpers import Schemas

IFCONFIG = """lo0: flags=8049<UP,LOOPBACK,RUNNING,MULTICAST> mtu 16384
\tinet 127.0.0.1 netmask 0xff000000
en5: flags=8863<UP,BROADCAST,SMART,RUNNING,SIMPLEX,MULTICAST> mtu 1500
\tinet 10.0.0.5 netmask 0xffffff00 broadcast 10.0.0.255
en0: flags=8863<UP,BROADCAST,SMART,RUNNING,SIMPLEX,MULTICAST> mtu 1500
\tinet6 fe80::1%en0 prefixlen 64 scopeid 0x4
\tinet 192.168.1.20 netmask 0xffffff00 broadcast 192.168.1.255
\tinet 169.254.3.3 netmask 0xffff0000
utun3: flags=8051<UP,POINTOPOINT,RUNNING,MULTICAST> mtu 1380
\tinet 100.64.0.7 --> 100.64.0.7 netmask 0xffffffff
"""


def test_parse_ifconfig_en0_first() -> None:
    assert parse_ifconfig(IFCONFIG) == ["192.168.1.20", "10.0.0.5", "100.64.0.7"]


def test_uri_round_trip_validates(schemas: Schemas) -> None:
    token = "Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o"
    uri = build_pairing_uri(["192.168.1.20", "10.0.0.5"], 7717, token, "nks mbp")
    assert uri.startswith("glasses://pair?v=1&hosts=192.168.1.20,10.0.0.5&port=7717&token=" + token)
    parsed = parse_pairing_uri(uri)
    schemas.validate("pairing", parsed)
    assert parsed == {
        "v": 1,
        "hosts": ["192.168.1.20", "10.0.0.5"],
        "port": 7717,
        "token": token,
        "name": "nks mbp",
    }
    assert "'" not in uri


def test_pair_cli_uri_only(tmp_path: Path, capsys: pytest.CaptureFixture[str], schemas: Schemas) -> None:
    cfg = Config(glasses_home=tmp_path / "glasses")
    assert pair_main(argparse.Namespace(rotate=False, uri_only=True), cfg) == 0
    uri = capsys.readouterr().out.strip()
    schemas.validate("pairing", parse_pairing_uri(uri))
    token = (tmp_path / "glasses" / "token").read_text().strip()
    assert f"token={token}" in uri
    assert pair_main(argparse.Namespace(rotate=True, uri_only=False), cfg) == 0
    out = capsys.readouterr().out
    assert "rotated" in out and token not in out
