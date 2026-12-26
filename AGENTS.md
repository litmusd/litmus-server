# Litmus Server

This standalone Gradle project owns `proto/litmus/server/v1/server.proto`. Keep schema, wire documentation and examples aligned. Generate bindings locally; no sibling repository or submodule is required.

From this root, run `./gradlew :core:test :fabric:build`. For development use `./gradlew :fabric:runServer` with a disposable world, private socket and runtime token. Never commit secrets or touch an existing world for testing.

## Architecture

- `core/` is pure Java 17, version-agnostic and free of Minecraft, Fabric and Carpet imports. Keep authentication, protocol, UDS framing, sessions and command queues here. Use constant-time token verification before admitting commands.
- `fabric/` translates platform APIs to core SPIs. Use Mojang official mappings and centralize versions in `gradle/libs.versions.toml`. Keep changes portable to newer Minecraft releases.
- Never read or mutate Minecraft worlds, chunks, entities or inventories on I/O threads. Queue commands in core and drain them on the server tick.
- Bundle protobuf-java and lz4-java via Loom include, never Netty (provided by Minecraft). Keep Carpet optional at load time. Discover any gameplay integrations optionally; independent gameplay mods must not depend on this bridge.
