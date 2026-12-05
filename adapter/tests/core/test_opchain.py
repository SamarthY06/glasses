from __future__ import annotations

import asyncio

import pytest

from glasses_adapter.core.opchain import OpChain


async def test_runs_in_submission_order() -> None:
    chain = OpChain()
    chain.start()
    order: list[int] = []

    def make(i: int, delay: float):
        async def op() -> int:
            await asyncio.sleep(delay)
            order.append(i)
            return i

        return op

    futs = [chain.submit(make(i, 0.02 if i == 0 else 0)) for i in range(5)]
    assert await asyncio.gather(*futs) == [0, 1, 2, 3, 4]
    assert order == [0, 1, 2, 3, 4]
    await chain.aclose()


async def test_exception_isolated() -> None:
    chain = OpChain()
    chain.start()

    async def boom() -> None:
        raise RuntimeError("x")

    async def ok() -> str:
        return "ok"

    f1 = chain.submit(boom)
    f2 = chain.submit(ok)
    with pytest.raises(RuntimeError):
        await f1
    assert await f2 == "ok"
    await chain.aclose()


async def test_timeout_per_op() -> None:
    chain = OpChain(op_timeout_s=0.05)
    chain.start()

    async def slow() -> None:
        await asyncio.sleep(1)

    with pytest.raises(TimeoutError):
        await chain.submit(slow)
    await chain.aclose()


async def test_closed_chain_rejects() -> None:
    chain = OpChain()
    chain.start()
    await chain.aclose()

    async def ok() -> int:
        return 1

    with pytest.raises(RuntimeError):
        await chain.submit(ok)
