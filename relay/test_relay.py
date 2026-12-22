import asyncio
import secrets
import unittest

import anytoss_relay as r


class RelayTests(unittest.IsolatedAsyncioTestCase):
    async def _start(self, **kwargs):
        relay = r.RelayServer(**kwargs)
        server = await asyncio.start_server(relay.handle, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        self.addAsyncCleanup(self._stop, server)
        return relay, port

    async def _stop(self, server):
        server.close()
        await server.wait_closed()

    async def test_rendezvous_and_one_time_room(self):
        _, port = await self._start(wait_timeout=5.0)
        room = secrets.token_hex(16).encode("ascii")

        r_in, r_out = await asyncio.open_connection("127.0.0.1", port)
        r_out.write(b"AT1R" + room)
        await r_out.drain()

        s_in, s_out = await asyncio.open_connection("127.0.0.1", port)
        s_out.write(b"AT1S" + room)
        await s_out.drain()

        self.assertEqual(await r_in.readexactly(1), b"+")
        self.assertEqual(await s_in.readexactly(1), b"+")

        s_out.write(b"hello-over-relay")
        await s_out.drain()
        self.assertEqual(await r_in.readexactly(16), b"hello-over-relay")

        r_out.write(b"ack-from-receiver")
        await r_out.drain()
        self.assertEqual(await s_in.readexactly(17), b"ack-from-receiver")

        s_out.close()
        r_out.close()
        await s_out.wait_closed()
        await r_out.wait_closed()

        # Reusing the same room code must be rejected.
        x_in, x_out = await asyncio.open_connection("127.0.0.1", port)
        x_out.write(b"AT1R" + room)
        await x_out.drain()
        self.assertEqual(await x_in.read(1), b"-")
        x_out.close()
        await x_out.wait_closed()

    async def test_rejects_malformed_and_duplicate_role(self):
        _, port = await self._start(wait_timeout=3.0)
        room = secrets.token_hex(16).encode("ascii")

        bad_in, bad_out = await asyncio.open_connection("127.0.0.1", port)
        bad_out.write(b"AT1X" + room)
        await bad_out.drain()
        self.assertEqual(await bad_in.read(1), b"-")
        bad_out.close()
        await bad_out.wait_closed()

        r1_in, r1_out = await asyncio.open_connection("127.0.0.1", port)
        r1_out.write(b"AT1R" + room)
        await r1_out.drain()
        await asyncio.sleep(0.05)

        r2_in, r2_out = await asyncio.open_connection("127.0.0.1", port)
        r2_out.write(b"AT1R" + room)
        await r2_out.drain()
        self.assertEqual(await r2_in.read(1), b"-")
        r2_out.close()
        await r2_out.wait_closed()

        # Original waiting receiver can still match with a sender.
        s_in, s_out = await asyncio.open_connection("127.0.0.1", port)
        s_out.write(b"AT1S" + room)
        await s_out.drain()
        self.assertEqual(await r1_in.readexactly(1), b"+")
        self.assertEqual(await s_in.readexactly(1), b"+")
        r1_out.close()
        s_out.close()
        await r1_out.wait_closed()
        await s_out.wait_closed()

    async def test_timeout_and_room_limit(self):
        relay, port = await self._start(wait_timeout=0.2, max_rooms=1)
        room1 = secrets.token_hex(16).encode("ascii")
        room2 = secrets.token_hex(16).encode("ascii")

        r1_in, r1_out = await asyncio.open_connection("127.0.0.1", port)
        r1_out.write(b"AT1R" + room1)
        await r1_out.drain()
        await asyncio.sleep(0.05)

        # Second room rejected due to max_rooms=1.
        r2_in, r2_out = await asyncio.open_connection("127.0.0.1", port)
        r2_out.write(b"AT1R" + room2)
        await r2_out.drain()
        self.assertEqual(await r2_in.read(1), b"-")
        r2_out.close()
        await r2_out.wait_closed()

        # First room times out cleanly.
        self.assertEqual(await r1_in.read(1), b"-")
        r1_out.close()
        await r1_out.wait_closed()
        self.assertEqual(len(relay.waiting), 0)

    async def test_at2_p2p_candidate_exchange_and_relay_fallback(self):
        _, port = await self._start(wait_timeout=5.0)
        room = secrets.token_hex(16).encode("ascii")

        r_in, r_out = await asyncio.open_connection("127.0.0.1", port)
        r_out.write(b"AT2R" + room + b"198.51.100.10:50001\n")
        await r_out.drain()

        s_in, s_out = await asyncio.open_connection("127.0.0.1", port)
        s_out.write(b"AT2S" + room + b"203.0.113.20:50002\n")
        await s_out.drain()

        self.assertEqual(await r_in.readline(), b"+203.0.113.20:50002\n")
        self.assertEqual(await s_in.readline(), b"+198.51.100.10:50001\n")

        s_out.write(b"R")
        r_out.write(b"R")
        await asyncio.gather(s_out.drain(), r_out.drain())
        self.assertEqual(await r_in.readexactly(1), b"R")
        self.assertEqual(await s_in.readexactly(1), b"R")

        r_out.close()
        s_out.close()
        await r_out.wait_closed()
        await s_out.wait_closed()


if __name__ == "__main__":
    unittest.main()
