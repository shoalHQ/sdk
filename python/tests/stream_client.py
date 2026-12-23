"""The Python side of testserver/drive.py: prints `ready`, then `got <type> <n>` per event."""
import asyncio
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))
from shoal import Shoal  # noqa: E402


async def main():
    async with Shoal(base_url=os.environ["SHOAL_TEST_STREAM_URL"]) as shoal:
        ready = False

        def connected():
            nonlocal ready
            if not ready:
                ready = True
                print("ready", flush=True)

        async with shoal.stream(agent_id="a1", on_connect=connected) as events:
            async for e in events:
                print("got", e["type"], e["data"]["n"], flush=True)


asyncio.run(main())
