"""Runs against a Shoal server when SHOAL_TEST_API_KEY and SHOAL_BASE_URL are set (for example a local dev server)."""

import os
import uuid

import pytest

from shoal import InvalidRequestError, NotAvailableError, NotFoundError, Shoal

pytestmark = pytest.mark.skipif(not os.environ.get("SHOAL_TEST_API_KEY"), reason="no SHOAL_TEST_API_KEY")


@pytest.fixture
async def shoal():
    async with Shoal(os.environ["SHOAL_TEST_API_KEY"]) as s:
        yield s


async def test_computer_lifecycle(shoal: Shoal):
    agent = f"sdk-py-{uuid.uuid4().hex[:8]}"
    pc = await shoal.computer(agent, size="1gb", metadata={"from": "test"})
    assert pc.agent_id == agent and pc.size == "1gb" and pc.status in ("working", "idle")
    again = await shoal.computer(agent, size="4gb")
    assert again.id == pc.id and again.size == "1gb"
    await pc.update(size="2gb", internet=True)
    assert pc.size == "2gb" and pc.internet
    assert agent in [c.agent_id async for c in shoal.computers()]

    await pc.secrets.set("SDK_TOKEN", "s3cret")
    names = [s.name for s in await pc.secrets.list()]
    assert "SDK_TOKEN" in names
    await pc.secrets.delete("SDK_TOKEN")

    with pytest.raises(NotAvailableError):
        pc.mcp()

    await pc.delete()
    with pytest.raises(NotFoundError):
        await shoal.get_computer(agent)


async def test_validation(shoal: Shoal):
    with pytest.raises(InvalidRequestError):
        await shoal.computer("bad id!")
    with pytest.raises(NotFoundError):
        await shoal.computer("x-1", blueprint="does-not-exist")


async def test_blueprints_usage(shoal: Shoal):
    bp = await shoal.blueprints.put("sdk-py-test", init_script="#!/bin/bash\necho hi\n", tools=["files", "data"], size="1gb")
    assert bp["tools"] == ["files", "data"]
    assert any(b["slug"] == "sdk-py-test" for b in await shoal.blueprints.list())
    u = await shoal.usage(by="day")
    assert "cost" in u and "days" in u
    assert isinstance(await shoal.invoices(), list)
    async for e in shoal.events(limit=3):
        assert "type" in e
