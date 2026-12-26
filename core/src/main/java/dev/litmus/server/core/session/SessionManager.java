package dev.litmus.server.core.session;

import com.google.protobuf.InvalidProtocolBufferException;
import dev.litmus.server.core.LitmusServerConfig;
import dev.litmus.server.core.auth.AuthPolicy;
import dev.litmus.server.core.protocol.Frame;
import dev.litmus.server.core.protocol.MessageType;
import dev.litmus.server.core.shm.ShmSectionRing;
import dev.litmus.server.core.spi.BotManager;
import dev.litmus.server.core.spi.ChunkSectionKey;
import dev.litmus.server.core.spi.ServerAdapter;
import dev.litmus.server.protocol.v1.AuthRequest;
import dev.litmus.server.protocol.v1.AuthResponse;
import dev.litmus.server.protocol.v1.BlockDeltaBatch;
import dev.litmus.server.protocol.v1.BotActionFrame;
import dev.litmus.server.protocol.v1.BotDespawnRequest;
import dev.litmus.server.protocol.v1.BotDespawnResponse;
import dev.litmus.server.protocol.v1.BotEventBatch;
import dev.litmus.server.protocol.v1.BotEventType;
import dev.litmus.server.protocol.v1.BotListResponse;
import dev.litmus.server.protocol.v1.BotSpawnRequest;
import dev.litmus.server.protocol.v1.BotSpawnResponse;
import dev.litmus.server.protocol.v1.BotTickState;
import dev.litmus.server.protocol.v1.ChunkSectionData;
import dev.litmus.server.protocol.v1.DiscreteAction;
import dev.litmus.server.protocol.v1.EntitySnapshotBatch;
import dev.litmus.server.protocol.v1.ErrorPayload;
import dev.litmus.server.protocol.v1.ObservationProfile;
import dev.litmus.server.protocol.v1.PaletteSync;
import dev.litmus.server.protocol.v1.ServerShutdown;
import dev.litmus.server.protocol.v1.SetObservationProfileRequest;
import dev.litmus.server.protocol.v1.SetObservationProfileResponse;
import dev.litmus.server.protocol.v1.ShmSectionBatch;
import dev.litmus.server.protocol.v1.ShmSectionEntry;
import dev.litmus.server.protocol.v1.StopAllActions;
import dev.litmus.server.protocol.v1.TickControlRequest;
import dev.litmus.server.protocol.v1.TickControlResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates one authenticated controller for all bots and tick-aligned observation streaming.
 */
public final class SessionManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(SessionManager.class);

    private final LitmusServerConfig config;
    private final AuthPolicy authPolicy;
    private final ServerAdapter serverAdapter;
    private final BotManager botManager;
    private final ShmSectionRing shmRing;
    private final ConcurrentHashMap<String, Integer> dimensionIds = new ConcurrentHashMap<>();

    private final AtomicLong nextSessionId = new AtomicLong(1);
    private final ConcurrentHashMap<Long, ClientSession> sessions = new ConcurrentHashMap<>();
    // Guarded by this. Never hold the monitor across transport writes or bot calls.
    private final ArrayDeque<InboundCommand> inboundQueue = new ArrayDeque<>();
    private ClientSession controller;
    private boolean stopPending;
    private long lastServerTick = 0L;

    public SessionManager(
            LitmusServerConfig config,
            AuthPolicy authPolicy,
            ServerAdapter serverAdapter,
            BotManager botManager) {
        this(config, authPolicy, serverAdapter, botManager, null);
    }

    public SessionManager(
            LitmusServerConfig config,
            AuthPolicy authPolicy,
            ServerAdapter serverAdapter,
            BotManager botManager,
            ShmSectionRing shmRing) {
        this.config = config;
        this.authPolicy = authPolicy;
        this.serverAdapter = serverAdapter;
        this.botManager = botManager;
        this.shmRing = shmRing;
    }

    public ClientSession openSession(FrameSink sink) {
        long id = nextSessionId.getAndIncrement();
        ClientSession session = new ClientSession(id, sink, config.maxPendingOutboundFrames());
        sessions.put(id, session);
        return session;
    }

    public void closeSession(ClientSession session) {
        synchronized (this) {
            sessions.remove(session.sessionId());
            if (controller == session) {
                controller = null;
                inboundQueue.clear();
                stopPending = true;
            }
        }
        session.close();
    }

    private synchronized boolean claimController(ClientSession session, AuthRequest req, boolean useShm) {
        if (controller != null || !session.isOpen() || !sessions.containsKey(session.sessionId())) {
            return false;
        }
        if (!session.markAuthenticated(req.getSupportsLz4(), useShm, req.getClientName())) {
            return false;
        }
        controller = session;
        return true;
    }

    public Collection<ClientSession> sessions() {
        return sessions.values();
    }

    /**
     * Called from Netty I/O threads when a complete frame is decoded.
     */
    public void onFrameReceived(ClientSession session, Frame frame) {
        if (!session.isAuthenticated()) {
            handleUnauthenticatedFrame(session, frame);
            return;
        }
        if (frame.type() == MessageType.AUTH_REQ) {
            sendError(session, frame.seqId(), 409, "Session already authenticated");
            return;
        }
        synchronized (this) {
            if (controller == session) {
                inboundQueue.add(new InboundCommand(session, frame));
            }
        }
    }

    private void handleUnauthenticatedFrame(ClientSession session, Frame frame) {
        if (frame.type() != MessageType.AUTH_REQ) {
            sendError(session, frame.seqId(), 401, "Authentication required");
            closeSession(session);
            return;
        }
        try {
            AuthRequest req = AuthRequest.parseFrom(frame.payload());
            if (req.getProtocolVersion() != Frame.PROTOCOL_VERSION) {
                sendError(session, frame.seqId(), 400, "Unsupported protocol version: " + req.getProtocolVersion());
                closeSession(session);
                return;
            }
            if (!authPolicy.verify(req.getToken())) {
                sendError(session, frame.seqId(), 403, "Invalid authentication token");
                closeSession(session);
                return;
            }
            boolean useShm = req.getSupportsShm() && shmRing != null;
            if (!claimController(session, req, useShm)) {
                sendError(session, frame.seqId(), 409, "Another controller is already connected");
                closeSession(session);
                return;
            }

            PaletteSync palette = serverAdapter.paletteSync();
            if (shmRing != null) {
                shmRing.setPaletteHash(palette.getPaletteHash());
            }
            List<String> dims = serverAdapter.dimensionIds();
            for (int i = 0; i < dims.size(); i++) {
                dimensionIds.putIfAbsent(dims.get(i), i);
            }
            AuthResponse.Builder authOkBuilder = AuthResponse.newBuilder()
                    .setServerVersion(serverAdapter.serverVersion())
                    .setMcVersion(serverAdapter.mcVersion())
                    .setTpsTarget(serverAdapter.targetTps())
                    .addAllDimensions(dims)
                    .setPaletteHash(palette.getPaletteHash());
            if (useShm) {
                authOkBuilder.setShmArena(shmRing.arenaInfo());
            }

            session.sendReliable(Frame.response(MessageType.AUTH_OK, frame.seqId(), authOkBuilder.build().toByteArray()));
            session.sendReliable(Frame.push(MessageType.PALETTE_SYNC, 0L, palette.toByteArray()));
        } catch (InvalidProtocolBufferException e) {
            sendError(session, frame.seqId(), 400, "Malformed AuthRequest");
            closeSession(session);
        }
    }

    /** Runs on the Minecraft thread. A reconnect may already have queued new commands. */
    public void onServerTickStart() {
        boolean stop;
        synchronized (this) {
            stop = stopPending;
            stopPending = false;
        }
        if (stop) {
            stopAllBots();
        }
        for (int i = 0; i < config.maxCommandsPerTick(); i++) {
            InboundCommand cmd;
            synchronized (this) {
                // If the controller changed mid-tick, stop before the next command, not after it.
                if (stopPending) {
                    break;
                }
                cmd = inboundQueue.poll();
            }
            if (cmd == null) {
                break;
            }
            if (cmd.session().isOpen()) {
                dispatchOnServerThread(cmd.session(), cmd.frame());
            }
        }
    }

    private void stopAllBots() {
        // Subscriptions select observations, not ownership. Include unsubscribed bots too.
        var stop = BotActionFrame.newBuilder().setHasMovement(true)
                .addDiscreteActions(DiscreteAction.newBuilder().setStopAll(StopAllActions.getDefaultInstance()));
        for (var bot : botManager.listBots().getBotsList()) {
            try {
                botManager.applyActionFrame(stop.setBotId(bot.getBotId()).build());
            } catch (RuntimeException e) {
                LOGGER.warn("Failed to release controls for bot {}", bot.getBotId(), e);
            }
        }
    }

    private void dispatchOnServerThread(ClientSession session, Frame frame) {
        try {
            switch (frame.type()) {
                case BOT_SPAWN -> {
                    BotSpawnRequest req = BotSpawnRequest.parseFrom(frame.payload());
                    BotSpawnResponse resp = botManager.spawnBot(req);
                    session.setSubscription(resp.getBotId(), ClientSession.defaultProfile(resp.getBotId()));
                    session.sendReliable(Frame.response(MessageType.BOT_SPAWN, frame.seqId(), resp.toByteArray()));
                }
                case BOT_DESPAWN -> {
                    BotDespawnRequest req = BotDespawnRequest.parseFrom(frame.payload());
                    BotDespawnResponse resp = botManager.despawnBot(req);
                    session.removeSubscription(req.getBotId());
                    session.sendReliable(Frame.response(MessageType.BOT_DESPAWN, frame.seqId(), resp.toByteArray()));
                }
                case BOT_LIST -> {
                    BotListResponse resp = botManager.listBots();
                    session.sendReliable(Frame.response(MessageType.BOT_LIST, frame.seqId(), resp.toByteArray()));
                }
                case SET_OBS_PROFILE -> {
                    SetObservationProfileRequest req = SetObservationProfileRequest.parseFrom(frame.payload());
                    ObservationProfile profile = req.getProfile();
                    boolean exists = botManager.hasBot(profile.getBotId());
                    if (exists) {
                        session.setSubscription(profile.getBotId(), profile);
                    }
                    SetObservationProfileResponse resp = SetObservationProfileResponse.newBuilder()
                            .setBotId(profile.getBotId())
                            .setApplied(exists)
                            .build();
                    session.sendReliable(Frame.response(MessageType.SET_OBS_PROFILE, frame.seqId(), resp.toByteArray()));
                }
                case BOT_ACTION_FRAME -> {
                    BotActionFrame action = BotActionFrame.parseFrom(frame.payload());
                    botManager.applyActionFrame(action);
                }
                case TICK_CONTROL_REQ -> {
                    TickControlRequest req = TickControlRequest.parseFrom(frame.payload());
                    TickControlResponse resp = serverAdapter.controlTick(req);
                    session.sendReliable(Frame.response(MessageType.TICK_CONTROL_RESP, frame.seqId(), resp.toByteArray()));
                }
                default -> sendError(session, frame.seqId(), 400, "Unsupported request type: " + frame.type());
            }
        } catch (InvalidProtocolBufferException e) {
            sendError(session, frame.seqId(), 400, "Malformed protobuf payload for " + frame.type());
        } catch (IllegalArgumentException e) {
            sendError(session, frame.seqId(), 400, e.getMessage());
        } catch (Exception e) {
            LOGGER.warn("Error handling {} on server thread", frame.type(), e);
            sendError(session, frame.seqId(), 500, e.getMessage() != null ? e.getMessage() : "Internal server error");
        }
    }

    /**
     * Collects bot observations, chunk sections, block deltas, entity snapshots, and events
     * at the end of the Minecraft server tick. Must run on the server main thread.
     */
    public void onServerTickEnd(long serverTick) {
        this.lastServerTick = serverTick;
        if (shmRing != null) {
            shmRing.reclaimRetiredSlots(serverTick);
        }

        List<BotEventBatch> eventBatches = botManager.drainEvents(serverTick);
        List<BlockDeltaBatch> deltaBatches = botManager.drainBlockDeltas(serverTick);

        // A previously advertised all-air section has no slot to patch. Reconsider
        // it once per section, not once per voxel, through normal bounded streaming.
        var unmappedChanges = new HashSet<ChunkSectionKey>();
        if (shmRing != null && !deltaBatches.isEmpty()) {
            for (BlockDeltaBatch deltas : deltaBatches) {
                Integer dimId = dimensionIds.get(deltas.getDimension());
                if (dimId == null) {
                    continue;
                }
                for (int i = 0; i < deltas.getDeltasCount(); i++) {
                    var delta = deltas.getDeltas(i);
                    if (!shmRing.patchBlock(dimId, delta.getX(), delta.getY(), delta.getZ(),
                            delta.getStateId(), delta.getSemanticMask())) {
                        unmappedChanges.add(new ChunkSectionKey(deltas.getDimension(),
                                delta.getX() >> 4, delta.getY() >> 4, delta.getZ() >> 4));
                    }
                }
            }
        }

        for (ClientSession session : sessions.values()) {
            if (!session.isOpen() || !session.isAuthenticated()) {
                continue;
            }
            boolean useShm = session.supportsShm() && shmRing != null;
            // The sent cache outlives individual subscriptions and changes of radius.
            if (useShm) {
                unmappedChanges.forEach(session::evictSection);
            }
            Map<Integer, ObservationProfile> subs = session.subscriptions();
            if (subs.isEmpty()) {
                continue;
            }

            // 1. Lifecycle events need a matching observation even off stride. A
            // respawn starts a new inventory baseline, even if its hash is unchanged.
            var lifecycle = new HashSet<Integer>();
            for (BotEventBatch batch : eventBatches) {
                if (session.isSubscribed(batch.getBotId())) {
                    for (var event : batch.getEventsList()) {
                        if (event.getType() == BotEventType.BOT_EVENT_DEATH
                                || event.getType() == BotEventType.BOT_EVENT_RESPAWN) {
                            lifecycle.add(batch.getBotId());
                            session.updateInventoryHash(batch.getBotId(), 0);
                            break;
                        }
                    }
                    session.sendReliable(Frame.push(MessageType.BOT_EVENT_BATCH, serverTick, batch.toByteArray()));
                }
            }

            // 2. Block deltas
            for (BlockDeltaBatch deltas : deltaBatches) {
                session.sendReliable(Frame.push(MessageType.BLOCK_DELTA_BATCH, serverTick, deltas.toByteArray()));
            }

            // 3. Lazy deduplicated chunk section streaming (bounded per tick for non-empty sections)
            int extracted = 0;
            var retryNextTick = new HashSet<ChunkSectionKey>();
            for (ObservationProfile profile : subs.values()) {
                if (extracted >= config.maxChunkExtractionsPerTick()) {
                    break;
                }
                if (!botManager.hasBot(profile.getBotId()) || profile.getChunkRadius() <= 0) {
                    continue;
                }
                List<ChunkSectionKey> visible = botManager.visibleChunkSections(profile.getBotId(), profile.getChunkRadius());
                if (useShm) {
                    ShmSectionBatch.Builder shmBatch = ShmSectionBatch.newBuilder()
                            .setServerTick(serverTick)
                            .setBotId(profile.getBotId());
                    for (ChunkSectionKey key : visible) {
                        if (extracted >= config.maxChunkExtractionsPerTick()) {
                            break;
                        }
                        if (session.markChunkSectionSent(key)) {
                            int dimId = dimensionIds.computeIfAbsent(key.dimension(), d -> dimensionIds.size());
                            ShmSectionRing.PublishedSlot existing = shmRing.getActiveSlot(
                                    dimId, key.chunkX(), key.sectionY(), key.chunkZ());
                            ShmSectionEntry entry;
                            if (existing != null) {
                                entry = ShmSectionEntry.newBuilder()
                                        .setDimId(dimId)
                                        .setChunkX(key.chunkX())
                                        .setSectionY(key.sectionY())
                                        .setChunkZ(key.chunkZ())
                                        .setSlotIndex(existing.slotIndex())
                                        .setDataOffset(existing.dataOffset())
                                        .setDataSize(existing.dataSize())
                                        .setGeneration(existing.generation())
                                        .setFlags(existing.flags())
                                        .build();
                            } else {
                                entry = botManager.publishChunkSectionToShm(
                                        shmRing, dimId, key, profile.getIncludeLight());
                                if (entry == null) {
                                    // Charge the failed attempt and keep the reservation until
                                    // all overlapping bot profiles have been visited.
                                    extracted++;
                                    retryNextTick.add(key);
                                    continue;
                                }
                                if ((entry.getFlags() & ShmSectionRing.FLAG_EMPTY) == 0) {
                                    extracted++;
                                }
                            }
                            shmBatch.addSections(entry);
                        }
                    }
                    if (shmBatch.getSectionsCount() > 0) {
                        session.sendReliable(Frame.push(
                                MessageType.SHM_SECTION_BATCH, serverTick, shmBatch.build().toByteArray()));
                    }
                } else {
                    for (ChunkSectionKey key : visible) {
                        if (extracted >= config.maxChunkExtractionsPerTick()) {
                            break;
                        }
                        if (session.markChunkSectionSent(key)) {
                            ChunkSectionData data = botManager.extractChunkSection(
                                    key, profile.getIncludeLight(), profile.getSemanticMaskOnly());
                            if (data != null) {
                                session.sendReliable(Frame.push(MessageType.CHUNK_SECTION_DATA, serverTick, data.toByteArray()));
                                if (!data.getIsEmpty()) {
                                    extracted++;
                                }
                            }
                        }
                    }
                }
            }

            retryNextTick.forEach(session::evictSection);

            // 4. Per-tick bot state (coalesced under backpressure)
            for (ObservationProfile profile : subs.values()) {
                int botId = profile.getBotId();
                if (!botManager.hasBot(botId)) {
                    session.removeSubscription(botId);
                    continue;
                }
                boolean transition = lifecycle.contains(botId);
                if (!transition && serverTick % profile.getTickStride() != 0) {
                    continue;
                }
                long lastInvHash = session.lastInventoryHash(botId);
                BotTickState state = botManager.collectBotState(botId, profile, serverTick, lastInvHash);
                if (state != null) {
                    if (state.hasInventory()) {
                        session.updateInventoryHash(botId, state.getInventoryHash());
                    }
                    Frame frame = Frame.push(MessageType.BOT_TICK_STATE, serverTick, state.toByteArray());
                    if (transition) {
                        session.sendLifecycleState(botId, frame);
                    } else {
                        session.sendBestEffortTickState(botId, frame);
                    }
                }
            }

            // 5. Nearby entity snapshots
            List<EntitySnapshotBatch> entityBatches = botManager.collectEntitySnapshots(serverTick, subs);
            for (EntitySnapshotBatch batch : entityBatches) {
                session.sendReliable(Frame.push(MessageType.ENTITY_SNAPSHOT, serverTick, batch.toByteArray()));
            }
        }
    }

    /**
     * Evicts chunk section deduplication state when a chunk unloads so reloaded chunks are re-sent.
     */
    public void onChunkUnloaded(String dimension, int chunkX, int chunkZ) {
        for (ClientSession session : sessions.values()) {
            session.evictChunk(dimension, chunkX, chunkZ);
        }
        if (shmRing != null) {
            Integer dimId = dimensionIds.get(dimension);
            if (dimId != null) {
                List<ShmSectionRing.UnmappedSlot> unmapped =
                        shmRing.unmapChunk(dimId, chunkX, chunkZ, lastServerTick);
                if (!unmapped.isEmpty()) {
                    ShmSectionBatch.Builder batch = ShmSectionBatch.newBuilder()
                            .setServerTick(lastServerTick)
                            .setBotId(0);
                    for (ShmSectionRing.UnmappedSlot slot : unmapped) {
                        batch.addSections(ShmSectionEntry.newBuilder()
                                .setDimId(slot.dimId())
                                .setChunkX(slot.chunkX())
                                .setSectionY(slot.sectionY())
                                .setChunkZ(slot.chunkZ())
                                .setSlotIndex(slot.slotIndex())
                                .setDataOffset(0L)
                                .setDataSize(0)
                                .setGeneration(slot.generation())
                                .setFlags(ShmSectionRing.FLAG_UNMAPPED)
                                .build());
                    }
                    byte[] payload = batch.build().toByteArray();
                    for (ClientSession session : sessions.values()) {
                        if (session.isOpen() && session.isAuthenticated() && session.supportsShm()) {
                            session.sendReliable(Frame.push(MessageType.SHM_SECTION_BATCH, lastServerTick, payload));
                        }
                    }
                }
            }
        }
    }

    public void broadcastShutdown(String reason) {
        byte[] payload = ServerShutdown.newBuilder()
                .setReason(reason != null ? reason : "Server shutting down")
                .build()
                .toByteArray();
        Frame shutdownFrame = Frame.push(MessageType.SERVER_SHUTDOWN, 0L, payload);
        for (ClientSession session : sessions.values()) {
            session.sendReliable(shutdownFrame);
            closeSession(session);
        }
        sessions.clear();
    }

    public static void sendError(ClientSession session, long seqId, int code, String message) {
        ErrorPayload payload = ErrorPayload.newBuilder()
                .setCode(code)
                .setMessage(message != null ? message : "")
                .build();
        session.sendReliable(Frame.error(seqId, payload.toByteArray()));
    }
}
