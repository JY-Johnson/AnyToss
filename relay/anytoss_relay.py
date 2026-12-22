"""AnyToss self-hosted TLS rendezvous relay.

Pairs one receiver (AT1R + 32-hex) and one sender (AT1S + 32-hex) per room,
replies '+', and splices opaque end-to-end TLS bytes between them.
"""
from __future__ import annotations

import argparse
import asyncio
import re
import ssl
import sys
import time
from dataclasses import dataclass, field


HEADER_RE = re.compile(rb"^AT([12])([RS])([0-9a-f]{32})$")


@dataclass
class Slot:
    version: bytes
    role: bytes
    reader: asyncio.StreamReader
    writer: asyncio.StreamWriter
    candidate: bytes = b""
    matched: asyncio.Event = field(default_factory=asyncio.Event)
    peer: tuple[asyncio.StreamReader, asyncio.StreamWriter] | None = None
    created: float = field(default_factory=time.monotonic)


class RelayServer:
    def __init__(self, *, wait_timeout: float = 120.0, max_rooms: int = 256,
                 max_connections: int = 512, idle_timeout: float = 120.0):
        self.wait_timeout = wait_timeout
        self.max_rooms = max_rooms
        self.max_connections = max_connections
        self.idle_timeout = idle_timeout
        self.waiting: dict[bytes, Slot] = {}
        self.used_rooms: dict[bytes, float] = {}
        self.active_connections = 0

    def _prune_used(self, now: float) -> None:
        cutoff = now - max(300.0, self.wait_timeout * 2)
        stale = [k for k, ts in self.used_rooms.items() if ts < cutoff]
        for k in stale:
            self.used_rooms.pop(k, None)

    async def _pump(self, src: asyncio.StreamReader, dst: asyncio.StreamWriter) -> None:
        try:
            while True:
                chunk = await asyncio.wait_for(src.read(65536), timeout=self.idle_timeout)
                if not chunk:
                    break
                dst.write(chunk)
                await asyncio.wait_for(dst.drain(), timeout=self.idle_timeout)
        except (OSError, asyncio.TimeoutError, asyncio.CancelledError):
            pass
        finally:
            try:
                if dst.can_write_eof():
                    dst.write_eof()
            except OSError:
                pass

    async def _reject(self, writer: asyncio.StreamWriter) -> None:
        try:
            writer.write(b"-")
            await asyncio.wait_for(writer.drain(), timeout=2.0)
        except (OSError, asyncio.TimeoutError):
            pass
        finally:
            await self._close(writer)

    async def _close(self, writer: asyncio.StreamWriter) -> None:
        try:
            writer.close()
            await asyncio.wait_for(writer.wait_closed(), timeout=2.0)
        except (OSError, asyncio.TimeoutError):
            pass

    async def handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        if self.active_connections >= self.max_connections:
            await self._reject(writer)
            return
        self.active_connections += 1
        try:
            try:
                header = await asyncio.wait_for(reader.readexactly(36), timeout=10.0)
            except (OSError, asyncio.IncompleteReadError, asyncio.TimeoutError):
                await self._reject(writer)
                return

            m = HEADER_RE.fullmatch(header)
            if not m:
                await self._reject(writer)
                return
            version, role, room = m.group(1), m.group(2), m.group(3)
            candidate = b""
            if version == b"2":
                try:
                    line = await asyncio.wait_for(reader.readline(), timeout=5.0)
                except (OSError, asyncio.TimeoutError):
                    await self._reject(writer)
                    return
                if not line.endswith(b"\n") or len(line) > 256:
                    await self._reject(writer)
                    return
                candidate = line.strip()
            now = time.monotonic()
            self._prune_used(now)
            if room in self.used_rooms:
                await self._reject(writer)
                return

            existing = self.waiting.get(room)
            if existing is not None:
                if existing.role == role or existing.version != version:
                    await self._reject(writer)
                    return
                # Pair immediately and burn the room id so it cannot be reused.
                self.waiting.pop(room, None)
                self.used_rooms[room] = now
                existing.peer = (reader, writer)
                existing.matched.set()
                try:
                    if version == b"2":
                        writer.write(b"+" + existing.candidate + b"\n")
                        existing.writer.write(b"+" + candidate + b"\n")
                    else:
                        writer.write(b"+")
                        existing.writer.write(b"+")
                    await asyncio.wait_for(asyncio.gather(writer.drain(), existing.writer.drain()), timeout=10.0)
                except (OSError, asyncio.TimeoutError):
                    await self._close(writer)
                    await self._close(existing.writer)
                    return

                t1 = asyncio.create_task(self._pump(reader, existing.writer))
                t2 = asyncio.create_task(self._pump(existing.reader, writer))
                await asyncio.gather(t1, t2)
                await self._close(writer)
                await self._close(existing.writer)
                return

            if len(self.waiting) >= self.max_rooms:
                await self._reject(writer)
                return

            slot = Slot(version=version, role=role, reader=reader, writer=writer, candidate=candidate)
            self.waiting[room] = slot
            try:
                await asyncio.wait_for(slot.matched.wait(), timeout=self.wait_timeout)
            except asyncio.TimeoutError:
                if self.waiting.get(room) is slot:
                    self.waiting.pop(room, None)
                await self._reject(writer)
                return
            # Paired handler owns the splice and closing of both streams.
            while not writer.is_closing():
                await asyncio.sleep(0.05)
        finally:
            self.active_connections -= 1


def build_ssl_context(cert: str, key: str) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=cert, keyfile=key)
    return ctx


async def serve(host: str, port: int, cert: str, key: str,
                wait_timeout: float = 120.0, max_rooms: int = 256,
                max_connections: int = 512) -> None:
    ctx = build_ssl_context(cert, key)
    relay = RelayServer(wait_timeout=wait_timeout, max_rooms=max_rooms, max_connections=max_connections)
    server = await asyncio.start_server(relay.handle, host, port, ssl=ctx)
    addrs = ", ".join(str(s.getsockname()) for s in server.sockets or [])
    print(f"AnyToss relay listening on {addrs} (TLS 1.2+)", flush=True)
    async with server:
        await server.serve_forever()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="AnyToss self-hosted TLS rendezvous relay")
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=4433, help="TCP port (default: 4433)")
    parser.add_argument("--cert", required=True, help="PEM certificate chain path (must match domain)")
    parser.add_argument("--key", required=True, help="PEM private key path")
    parser.add_argument("--wait-timeout", type=float, default=120.0, help="Seconds to wait for peer")
    parser.add_argument("--max-rooms", type=int, default=256, help="Max concurrent waiting rooms")
    parser.add_argument("--max-connections", type=int, default=512, help="Max concurrent TLS connections")
    args = parser.parse_args(argv)
    try:
        asyncio.run(serve(args.host, args.port, args.cert, args.key,
                          args.wait_timeout, args.max_rooms, args.max_connections))
    except KeyboardInterrupt:
        return 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
