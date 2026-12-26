# Server v1 client guide

Connect to the server's Unix stream socket. Only one authenticated client owns all bots. The [schema](../proto/litmus/server/v1/server.proto) describes payloads, not framing. Use the [Python example](../examples/list_bots.py) for a minimal session.

## Frames

Read exactly 12 bytes and then the declared payload. Integers are unsigned little-endian. At byte offsets 0, 4, 6, 7, 8 read `u32 payload_length`, `u16 opcode`, `u8 flags`, `u8 version` (1), `u32 sequence`. No magic prefix. Bound wire and decoded payloads to 16 MiB each. Flags: `1` LZ4, `2` response, `4` error. Send requests with flags zero and a unique outstanding sequence. For compressed payloads the length includes a four-byte original length followed by a raw LZ4 block. Advertise compression only if you support it.

An empty BotListRequest with sequence 42 is `00 00 00 00 12 00 00 01 2a 00 00 00`. Responses echo the request sequence. Pushes may use the tick as sequence, so check the response flag too. Keep consuming pushes while waiting for replies.

| Opcode (hex) | Client payload | Reply or push |
| --- | --- | --- |
| 01 → 02 | AuthRequest | AuthResponse |
| 03 | — | ErrorPayload (flags 6) |
| 04 | — | ServerShutdown |
| 05 → 06 | TickControlRequest | TickControlResponse (Carpet) |
| 10 | BotSpawnRequest | BotSpawnResponse |
| 11 | BotDespawnRequest | BotDespawnResponse |
| 12 | BotListRequest | BotListResponse |
| 13 | SetObservationProfileRequest | SetObservationProfileResponse |
| 20 | BotActionFrame | no success reply |
| 30 | — | BotTickState |
| 31 | — | PaletteSync |
| 32 | — | ChunkSectionData |
| 33 | — | BlockDeltaBatch |
| 34 | — | EntitySnapshotBatch |
| 35 | — | BotEventBatch |
| 36 | — | ShmSectionBatch |

## Session lifecycle

1. Within five seconds send AuthRequest with `protocol_version=1`, token and client name. Leave `supports_lz4` and `supports_shm` false for a simple client. Expect AuthResponse, then PaletteSync (sequence zero). Validate palette hash and rebuild mappings on reconnect. Use [shared memory](shared-memory.md) only when an arena was returned; otherwise expect socket chunks.
2. List existing players. Spawn subscribes the current connection automatically. For existing bots set an observation profile with the bot ID and **positive** tick stride. Check `applied`; a missing bot is not subscribed. World sections are deduplicated across profiles.
3. Commands run at tick start, normally 20 ticks/s. Use explicit presence flags in action frames; release held inputs when done. At tick end process events, deltas and terrain before state; entity snapshots may follow. Ordinary state can coalesce under load, so do not count frames as ticks. Missing inventory is not necessarily empty: compare hashes.
4. Death is distinct from removal. After requesting respawn wait for a live state. Despawn explicitly when finished. Disconnect clears pending commands and schedules control release at the next tick; spawned bots persist. Reauthenticate and resubscribe after a disconnect.

Errors include 400 malformed or unsupported request, 401 missing authentication, 403 invalid token, 409 session conflict and 500 adapter failure. Failed authentication closes the connection; handle EOF even without an error frame. Never retry a mutation blindly after losing the response.
