"""CLI: `glasses-adapter serve | pair | fake-agentd` (PLAN §9.1)."""

from __future__ import annotations

import argparse
import asyncio
import sys
from pathlib import Path

from glasses_adapter import __version__


def _parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(prog="glasses-adapter", description="Glasses Adapter: Glasses glasses app ⇄ OpenValet")
    ap.add_argument("--version", action="version", version=f"glasses-adapter {__version__}")
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("serve", help="run the adapter (default)")
    pair = sub.add_parser("pair", help="print pairing info for the phone (creates the token if missing)")
    pair.add_argument("--rotate", action="store_true", help="make a new token; connected phones must re-pair")
    pair.add_argument("--uri-only", action="store_true", help="print only the glasses://pair URI")
    fake = sub.add_parser("fake-agentd", help="run a fake OpenValet agentd for development")
    fake.add_argument("--socket", required=True, type=Path, help="unix socket path to listen on")
    fake.add_argument("--token-file", required=True, type=Path, help="voice token file (created if missing)")
    fake.add_argument("--script", default="demo", choices=["demo", "none"], help="what the fake answers")
    return ap


def main(argv: list[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    cmd = args.cmd or "serve"
    if cmd == "fake-agentd":
        from glasses_adapter.devtools.fake_agentd import serve_fake
        from glasses_adapter.log import setup_logging

        setup_logging("info")
        try:
            asyncio.run(serve_fake(args.socket, args.token_file, args.script))
        except KeyboardInterrupt:
            pass
        return 0

    from glasses_adapter.config import ConfigError, load_config

    try:
        cfg = load_config()
    except ConfigError as e:
        print(str(e), file=sys.stderr)
        return 2
    if cmd == "pair":
        from glasses_adapter.auth.pair_cli import pair_main

        return pair_main(args, cfg)
    from glasses_adapter.app import serve

    return serve(cfg)


if __name__ == "__main__":
    sys.exit(main())
