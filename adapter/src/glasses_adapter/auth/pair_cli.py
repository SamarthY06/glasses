"""`glasses-adapter pair [--rotate] [--uri-only]`: prints what the phone needs to pair (stdout is intended)."""

from __future__ import annotations

import argparse
import sys

from glasses_adapter.auth.pairing import build_pairing_uri, lan_addresses, mac_name
from glasses_adapter.auth.token import TokenFileError, load_or_create_token, rotate_token
from glasses_adapter.config import Config


def pair_main(args: argparse.Namespace, cfg: Config) -> int:
    try:
        token = rotate_token(cfg.token_path) if args.rotate else load_or_create_token(cfg.token_path)
    except (OSError, TokenFileError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    hosts = lan_addresses() or ["127.0.0.1"]
    port = cfg.port or 7717
    name = mac_name()
    uri = build_pairing_uri(hosts, port, token, name)
    if args.uri_only:
        print(uri)
        return 0
    print("Glasses pairing")
    print(f"  Mac name : {name}")
    print(f"  Hosts    : {', '.join(hosts)}")
    print(f"  Port     : {port}")
    print(f"  Token    : {token}")
    print(f"  URI      : {uri}")
    if args.rotate:
        print("The token was rotated. A running adapter closes connected phones; pair them again.")
    print("Deliver it with: scripts/install-apk.sh --pair (USB), or type host, port and token in the app.")
    return 0
