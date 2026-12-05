"""Routes one phone text message to the pipeline (after hello)."""

from __future__ import annotations

from typing import TYPE_CHECKING

from glasses_adapter.core import wire

if TYPE_CHECKING:
    from glasses_adapter.core.pipeline import Pipeline
    from glasses_adapter.ws.connection import DeviceConnection
    from glasses_adapter.ws.hub import Hub


async def dispatch(conn: DeviceConnection, text: str, hub: Hub, pipeline: Pipeline) -> None:
    device_id = conn.device_id
    if device_id is None:
        return
    msg = wire.parse_client_message(text, hub.max_ask_text_chars)
    if isinstance(msg, wire.ParseError):
        hub.log.info("ws.bad_message", extra={"device_id": device_id, "code": msg.code, "type": msg.msg_type})
        hub.send_to(device_id, wire.error(msg.code, msg.message, False, msg.turn_id))
        return
    if isinstance(msg, wire.Ask):
        pipeline.on_ask(msg, device_id)
    elif isinstance(msg, wire.Cancel):
        pipeline.on_cancel(msg.turn_id, device_id)
    elif isinstance(msg, wire.Answer):
        pipeline.on_answer(msg, device_id)
    elif isinstance(msg, wire.Reset):
        pipeline.on_reset(msg, device_id)
    elif isinstance(msg, wire.Ping):
        conn.enqueue(wire.pong(msg.nonce))
    elif isinstance(msg, wire.Hello):
        hub.send_to(device_id, wire.error("E_BAD_REQUEST", "hello was already received", False))
