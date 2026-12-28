# Litmus Server

Control Minecraft fake players and read world updates over a local Unix socket. Bring your own client: no Litmus engine, controller, schema checkout or submodules required.

## Install

Use a **dedicated Minecraft 1.19.4** server with Java 17, Fabric Loader 0.16.9 and Fabric API 0.87.2+1.19.4. Install Carpet 1.4.101 for fake players. Copy the remapped `litmus-server-fabric-*.jar` (not sources) into `mods/`. The mod is server-side only.

To build from this checkout:

```sh
./gradlew :core:test :fabric:build
ls fabric/build/libs/
```

## Try a client

Use a private directory and set `LITMUS_SOCKET_PATH` to an absolute path inside it. Supply a nonempty `LITMUS_AUTH_TOKEN` to the server and client through their environments. Without it the mod skips IPC startup. Run your server normally, or use `./gradlew :fabric:runServer` for development (review the Minecraft EULA in `fabric/run` first). Wait for server startup.

From a second terminal with the same settings, run **one** client at a time:

```sh
uv run --python 3.12 --locked tools/litmus-ctl.py list
# In a disposable world, choose a safe position and use the ID returned by spawn.
uv run --python 3.12 --locked tools/litmus-ctl.py spawn --name Alice --y 80
uv run --python 3.12 --locked tools/litmus-ctl.py despawn 1
```

A disconnect releases controls but leaves players spawned. New connections do not inherit subscriptions. There is no TCP listener or observer mode.

## Write your own client

Read the [wire guide](docs/protocol.md) and optional [shared-memory layout](docs/shared-memory.md). To try the standalone [list example](examples/list_bots.py) with `protoc` 33.5 on PATH, run from the repository root:

```sh
out=$(mktemp -d)
protoc -I proto --python_out="$out" litmus/server/v1/server.proto
PYTHONPATH="$out" uv run --python 3.12 --with 'protobuf>=6.33.5' examples/list_bots.py
```

## Configuration and development

- Socket defaults to `litmus.sock` in the server directory. Only use trusted local clients.
- `LITMUS_SHM_PATH` selects a dedicated, disposable shared-memory file (truncated at startup). Default: process-specific file under `/dev/shm` or the server directory. Use `off` for socket-only clients; the Litmus engine needs SHM.
- `LITMUS_SHM_SLOTS`: power of two, default 16384 (~257 MiB plus header); keep the arena below 2 GiB. `LITMUS_MAX_CHUNK_EXTRACTIONS_PER_TICK`: positive integer, default 256.
- [Server v1 messages](proto/litmus/server/v1/server.proto) are authoritative here. Keep changes additive, reserve removed names and numbers, and version incompatible changes separately. Consumers pin a copy; publishing a server release does not update them.
- `core/` is plain Java; `fabric/` implements its platform interfaces. Versions live in `gradle/libs.versions.toml`. Release tags use `vMAJOR.MINOR.PATCH` with an optional prerelease suffix.

## License

Licensed under the [GNU Affero General Public License v3.0 (AGPL-3.0-only)](LICENSE).
