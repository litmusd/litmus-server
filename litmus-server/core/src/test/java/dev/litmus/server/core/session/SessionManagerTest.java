package dev.litmus.server.core.session;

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
import dev.litmus.server.protocol.v1.BlockDelta;
import dev.litmus.server.protocol.v1.BlockDeltaBatch;
import dev.litmus.server.protocol.v1.BotActionFrame;
import dev.litmus.server.protocol.v1.BotDespawnRequest;
import dev.litmus.server.protocol.v1.BotDespawnResponse;
import dev.litmus.server.protocol.v1.BotEvent;
import dev.litmus.server.protocol.v1.BotEventBatch;
import dev.litmus.server.protocol.v1.BotEventType;
import dev.litmus.server.protocol.v1.BotListResponse;
import dev.litmus.server.protocol.v1.BotSpawnRequest;
import dev.litmus.server.protocol.v1.BotSpawnResponse;
import dev.litmus.server.protocol.v1.BotSummary;
import dev.litmus.server.protocol.v1.BotTickState;
import dev.litmus.server.protocol.v1.ChunkSectionData;
import dev.litmus.server.protocol.v1.EntitySnapshotBatch;
import dev.litmus.server.protocol.v1.ErrorPayload;
import dev.litmus.server.protocol.v1.ObservationProfile;
import dev.litmus.server.protocol.v1.PaletteSync;
import dev.litmus.server.protocol.v1.ShmSectionBatch;
import dev.litmus.server.protocol.v1.ShmSectionEntry;
import dev.litmus.server.protocol.v1.TickControlRequest;
import dev.litmus.server.protocol.v1.TickControlResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionManagerTest {
    @Test
    void enforcesAuthBeforeQueuingCommands() {
        SessionManager manager = newManager(new FakeBotManager());
        RecordingSink sink = new RecordingSink();
        ClientSession session = manager.openSession(sink);

        manager.onFrameReceived(session, Frame.request(
                MessageType.BOT_LIST, 1L, new byte[0]));

        assertFalse(session.isAuthenticated());
        assertFalse(sink.open);
        assertEquals(MessageType.ERROR, sink.sent.get(0).type());
    }

    private static Frame auth() {
        return Frame.request(MessageType.AUTH_REQ, 12L, AuthRequest.newBuilder()
                .setProtocolVersion(Frame.PROTOCOL_VERSION).setToken("test-token").build().toByteArray());
    }

    private static Frame move(int id) {
        return Frame.request(MessageType.BOT_ACTION_FRAME, 13L, BotActionFrame.newBuilder()
                .setBotId(id).setHasMovement(true).setForward(1).build().toByteArray());
    }

    @Test
    void onlyOneConcurrentLoginCanControlBots() throws Exception {
        FakeBotManager bots = new FakeBotManager();
        bots.spawnCount.set(1);
        SessionManager manager = newManager(bots);
        RecordingSink a = new RecordingSink();
        RecordingSink b = new RecordingSink();
        ClientSession first = manager.openSession(a);
        ClientSession second = manager.openSession(b);
        var start = new CountDownLatch(1);
        var other = CompletableFuture.runAsync(() -> {
            start.countDown();
            manager.onFrameReceived(second, auth());
        });
        start.await();
        manager.onFrameReceived(first, auth());
        other.join();
        assertTrue(first.isAuthenticated() ^ second.isAuthenticated());
        var rejected = first.isAuthenticated() ? b : a;
        assertFalse(rejected.open);
        assertEquals(1, rejected.sent.size());
        Frame conflict = rejected.sent.get(0);
        assertTrue(conflict.isError());
        assertEquals(12L, conflict.seqId());
        assertEquals(409, ErrorPayload.parseFrom(conflict.payload()).getCode());
        assertEquals(1, manager.sessions().size());
        manager.onFrameReceived(first.isAuthenticated() ? first : second, move(1));
        manager.onServerTickStart();
        assertEquals(1, bots.actions.size());
        assertEquals(1f, bots.actions.get(0).getForward());
    }

    @Test
    void disconnectWithoutReplacementStopsExactlyOnceOnNextTick() {
        FakeBotManager bots = new FakeBotManager();
        bots.spawnCount.set(1);
        SessionManager manager = newManager(bots);
        ClientSession owner = manager.openSession(new RecordingSink());
        manager.onFrameReceived(owner, auth());
        manager.onFrameReceived(owner, move(1));
        manager.onServerTickStart();
        manager.closeSession(owner);
        manager.closeSession(owner);
        assertEquals(1, bots.actions.size());
        manager.onServerTickStart();
        assertEquals(2, bots.actions.size());
        assertTrue(bots.actions.get(1).getDiscreteActions(0).hasStopAll());
        manager.onServerTickStart();
        assertEquals(2, bots.actions.size());
    }

    @Test
    void disconnectStopsEveryBotBeforeReplacementEvenWithBacklog() {
        FakeBotManager bots = new FakeBotManager();
        bots.spawnCount.set(2); // Already present, neither has an observation subscription.
        SessionManager manager = newManager(bots);
        ClientSession idle = manager.openSession(new RecordingSink());
        ClientSession owner = manager.openSession(new RecordingSink());
        manager.onFrameReceived(owner, auth());
        manager.onFrameReceived(owner, move(1));
        manager.onFrameReceived(owner, move(2));
        manager.closeSession(idle);
        manager.onServerTickStart();
        assertEquals(2, bots.actions.size());
        bots.actions.clear();

        for (int i = 0; i < 200; i++) {
            manager.onFrameReceived(owner, move(1));
        }
        manager.closeSession(owner);
        assertTrue(bots.actions.isEmpty()); // No Minecraft calls on the transport thread.
        ClientSession next = manager.openSession(new RecordingSink());
        manager.onFrameReceived(next, auth());
        manager.onFrameReceived(next, move(2));
        manager.onFrameReceived(owner, move(1));
        manager.closeSession(owner); // A late close cannot release the new controller.
        manager.onServerTickStart();
        manager.onServerTickStart();
        assertEquals(3, bots.actions.size());
        for (int i = 0; i < 2; i++) {
            var stop = bots.actions.get(i);
            assertEquals(i + 1, stop.getBotId());
            assertTrue(stop.getHasMovement());
            assertEquals(0f, stop.getForward());
            assertEquals(0f, stop.getStrafe());
            assertFalse(stop.getSneak() || stop.getSprint() || stop.getJump());
            assertTrue(stop.getDiscreteActions(0).hasStopAll());
        }
        assertEquals(2, bots.actions.get(2).getBotId());
        assertEquals(1f, bots.actions.get(2).getForward());
        assertEquals(2, bots.listBots().getBotsCount());
    }

    @Test
    void authenticatesSpawnsAndCoalescesBackpressuredTickStates() throws Exception {
        FakeBotManager botManager = new FakeBotManager();
        SessionManager manager = newManager(botManager);
        RecordingSink sink = new RecordingSink();
        ClientSession session = manager.openSession(sink);

        AuthRequest authReq = AuthRequest.newBuilder()
                .setProtocolVersion(Frame.PROTOCOL_VERSION)
                .setToken("test-token")
                .setSupportsLz4(true)
                .setClientName("unit-test")
                .build();
        manager.onFrameReceived(session, Frame.request(MessageType.AUTH_REQ, 1L, authReq.toByteArray()));

        assertTrue(session.isAuthenticated());
        assertEquals(2, sink.sent.size());
        assertEquals(MessageType.AUTH_OK, sink.sent.get(0).type());
        assertEquals(MessageType.PALETTE_SYNC, sink.sent.get(1).type());

        sink.sent.clear();
        BotSpawnRequest spawnReq = BotSpawnRequest.newBuilder().setName("bot1").build();
        manager.onFrameReceived(session, Frame.request(MessageType.BOT_SPAWN, 2L, spawnReq.toByteArray()));
        // Must not run on I/O thread before tick start
        assertEquals(0, botManager.spawnCount.get());

        manager.onServerTickStart();
        assertEquals(1, botManager.spawnCount.get());
        assertEquals(MessageType.BOT_SPAWN, sink.sent.get(0).type());

        // Simulate backpressure: sink is not writable for ticks 10 and 11
        sink.sent.clear();
        sink.writable = false;
        manager.onServerTickEnd(10L);
        manager.onServerTickEnd(11L);
        // No BOT_TICK_STATE written while non-writable
        assertTrue(sink.sent.stream().noneMatch(f -> f.type() == MessageType.BOT_TICK_STATE));

        // Become writable again -> only newest tick (11) is flushed
        sink.writable = true;
        session.onWritabilityChanged();
        List<Frame> tickFrames = sink.sent.stream()
                .filter(f -> f.type() == MessageType.BOT_TICK_STATE)
                .toList();
        assertEquals(1, tickFrames.size());
        assertEquals(11L, BotTickState.parseFrom(tickFrames.get(0).payload()).getServerTick());
    }

    @Test
    void lifecycleStateFollowsEventEvenOffStrideAndUnderBackpressure() throws Exception {
        FakeBotManager bots = new FakeBotManager();
        bots.spawnCount.set(1);
        SessionManager manager = newManager(bots);
        RecordingSink sink = new RecordingSink();
        ClientSession session = manager.openSession(sink);
        manager.onFrameReceived(session, auth());
        session.setSubscription(1, ObservationProfile.newBuilder().setTickStride(10).build());
        sink.sent.clear();
        sink.writable = false;
        manager.onServerTickEnd(10); // Old sample waiting to flush.
        long tick = 10;
        for (var type : List.of(BotEventType.BOT_EVENT_DEATH, BotEventType.BOT_EVENT_RESPAWN)) {
            session.updateInventoryHash(1, 123);
            bots.event = type;
            manager.onServerTickEnd(++tick);
            assertEquals(0, session.lastInventoryHash(1));
            assertEquals(2, sink.sent.size());
            assertEquals(MessageType.BOT_EVENT_BATCH, sink.sent.get(0).type());
            assertEquals(MessageType.BOT_TICK_STATE, sink.sent.get(1).type());
            assertEquals(tick, BotTickState.parseFrom(sink.sent.get(1).payload()).getServerTick());
            assertTrue(session.isSubscribed(1));
            sink.sent.clear();
        }
        sink.writable = true;
        session.onWritabilityChanged();
        assertTrue(sink.sent.isEmpty());
    }

    @Test
    void streamsShmSectionBatchesSkipsEmptyBudgetAndEvictsOnUnload(@TempDir Path tempDir) throws Exception {
        Path shmPath = tempDir.resolve("session-ring.shm");
        try (ShmSectionRing ring = new ShmSectionRing(shmPath, 8, true)) {
            FakeBotManager botManager = new FakeBotManager();
            botManager.populated.add(section(0, 1, 0));
            botManager.populated.add(section(0, 3, 0));
            botManager.sections = List.of(
                    new ChunkSectionKey("minecraft:overworld", 0, 0, 0),   // empty
                    new ChunkSectionKey("minecraft:overworld", 0, 1, 0),   // non-empty
                    new ChunkSectionKey("minecraft:overworld", 0, 2, 0),   // empty
                    new ChunkSectionKey("minecraft:overworld", 0, 3, 0));  // non-empty

            LitmusServerConfig config = new LitmusServerConfig(
                    tempDir.resolve("litmus.sock"), "test-token", 5000L, 64, 2, 64, shmPath, 8);
            SessionManager manager = new SessionManager(
                    config, new AuthPolicy("test-token"), new FakeServerAdapter(), botManager, ring);

            RecordingSink sink = new RecordingSink();
            ClientSession session = manager.openSession(sink);
            AuthRequest authReq = AuthRequest.newBuilder()
                    .setProtocolVersion(Frame.PROTOCOL_VERSION)
                    .setToken("test-token")
                    .setSupportsShm(true)
                    .setClientName("shm-test")
                    .build();
            manager.onFrameReceived(session, Frame.request(MessageType.AUTH_REQ, 1L, authReq.toByteArray()));

            AuthResponse authOk = AuthResponse.parseFrom(sink.sent.get(0).payload());
            assertTrue(authOk.hasShmArena());
            assertEquals(8, authOk.getShmArena().getSlotCount());

            sink.sent.clear();
            manager.onFrameReceived(session, Frame.request(
                    MessageType.BOT_SPAWN, 2L, BotSpawnRequest.newBuilder().setName("bot1").build().toByteArray()));
            manager.onServerTickStart();

            sink.sent.clear();
            manager.onServerTickEnd(1L);

            List<Frame> batches = sink.sent.stream()
                    .filter(f -> f.type() == MessageType.SHM_SECTION_BATCH)
                    .toList();
            assertEquals(1, batches.size());
            ShmSectionBatch batch = ShmSectionBatch.parseFrom(batches.get(0).payload());
            // All 4 sections delivered in 1 tick because the 2 empty sections don't consume extraction budget
            assertEquals(4, batch.getSectionsCount());
            assertEquals(-1, batch.getSections(0).getSlotIndex());
            assertEquals(ShmSectionRing.FLAG_EMPTY, batch.getSections(0).getFlags());
            assertEquals(0, batch.getSections(1).getSlotIndex());
            assertEquals(2L, batch.getSections(1).getGeneration());

            // Next tick with no unload sends nothing
            sink.sent.clear();
            manager.onServerTickEnd(2L);
            assertTrue(sink.sent.stream().noneMatch(f -> f.type() == MessageType.SHM_SECTION_BATCH));

            // Unload chunk (0, 0) -> sends FLAG_UNMAPPED immediately and re-publishes on next tick
            sink.sent.clear();
            manager.onChunkUnloaded("minecraft:overworld", 0, 0);
            List<Frame> unmapFrames = sink.sent.stream()
                    .filter(f -> f.type() == MessageType.SHM_SECTION_BATCH)
                    .toList();
            assertEquals(1, unmapFrames.size());
            ShmSectionBatch unmapBatch = ShmSectionBatch.parseFrom(unmapFrames.get(0).payload());
            assertEquals(2, unmapBatch.getSectionsCount());
            assertEquals(ShmSectionRing.FLAG_UNMAPPED, unmapBatch.getSections(0).getFlags());

            sink.sent.clear();
            manager.onServerTickEnd(3L);
            List<Frame> reloaded = sink.sent.stream()
                    .filter(f -> f.type() == MessageType.SHM_SECTION_BATCH)
                    .toList();
            assertEquals(1, reloaded.size());
            assertEquals(4, ShmSectionBatch.parseFrom(reloaded.get(0).payload()).getSectionsCount());
        }
    }

    private static ChunkSectionKey section(int x, int y, int z) {
        return new ChunkSectionKey("minecraft:overworld", x, y, z);
    }

    private static BlockDelta stone(int x, int y, int z) {
        return BlockDelta.newBuilder().setX(x).setY(y).setZ(z).setStateId(1).setSemanticMask(1).build();
    }

    private static final class Streaming {
        final FakeBotManager bots = new FakeBotManager();
        final RecordingSink sink = new RecordingSink();
        final SessionManager manager;
        final ClientSession session;
        long tick;

        Streaming(ShmSectionRing ring, int budget) {
            var config = new LitmusServerConfig(ring.path().resolveSibling("litmus.sock"),
                    "test-token", 5000L, 64, budget, 64, ring.path(), ring.slotCount());
            manager = new SessionManager(config, new AuthPolicy("test-token"), new FakeServerAdapter(), bots, ring);
            session = manager.openSession(sink);
            manager.onFrameReceived(session, Frame.request(MessageType.AUTH_REQ, 1L, AuthRequest.newBuilder()
                    .setProtocolVersion(Frame.PROTOCOL_VERSION).setToken("test-token").setSupportsShm(true)
                    .build().toByteArray()));
            bots.spawnCount.set(2);
            session.setSubscription(1, ClientSession.defaultProfile(1));
            session.setSubscription(2, ClientSession.defaultProfile(2));
        }

        List<ShmSectionEntry> step(BlockDelta... changes) throws Exception {
            sink.sent.clear();
            bots.attempts.clear();
            bots.deltas = List.of(changes);
            manager.onServerTickEnd(++tick);
            List<ShmSectionEntry> entries = new ArrayList<>();
            int observed = 0;
            for (Frame frame : sink.sent) {
                if (frame.type() == MessageType.BOT_TICK_STATE) observed++;
                if (frame.type() == MessageType.SHM_SECTION_BATCH) {
                    assertEquals(0, observed, "mapping must precede both bots' states");
                    entries.addAll(ShmSectionBatch.parseFrom(frame.payload()).getSectionsList());
                }
            }
            assertEquals(session.subscriptions().size(), observed);
            return entries;
        }
    }

    @Test
    void republishesOnlyChangedEmptySectionsWithinBudget(@TempDir Path dir) throws Exception {
        try (var ring = new ShmSectionRing(dir.resolve("sections"), 4, true)) {
            var stream = new Streaming(ring, 2);
            var low = section(-2, 3, -1);
            var middle = section(-2, 4, -1);
            var high = section(-2, 5, -1);
            stream.bots.sections = List.of(low, middle, high, section(-2, 6, -1));
            assertEquals(4, stream.step().size());
            assertEquals(0, ring.activeSlotCount());
            stream.bots.populated.addAll(List.of(low, middle, high));
            var entries = stream.step(stone(-17, 63, -1), stone(-17, 64, -1),
                    stone(-18, 79, -1), stone(-17, 80, -1));
            assertEquals(List.of(3, 4), entries.stream().map(ShmSectionEntry::getSectionY).toList());
            assertEquals(List.of(low, middle), stream.bots.attempts);
            assertEquals(5, stream.step().get(0).getSectionY());
            assertEquals(List.of(high), stream.bots.attempts);
            assertEquals(3, ring.activeSlotCount());
            var original = ring.getActiveSlot(0, -2, 4, -1);
            // The fake publishes a single stone at local (0,0,0). Removing its
            // last block should not discard or replace the existing mapping.
            stream.bots.populated.remove(middle);
            var air = BlockDelta.newBuilder().setX(-32).setY(64).setZ(-16).build();
            assertTrue(stream.step(air).isEmpty());
            stream.bots.populated.add(middle);
            assertTrue(stream.step(stone(-32, 64, -16)).isEmpty());
            assertEquals(original, ring.getActiveSlot(0, -2, 4, -1));
            assertTrue(stream.bots.attempts.isEmpty());
        }
    }

    @Test
    void remembersInvalidationOutsideRadiusAndWithoutSubscribers(@TempDir Path dir) throws Exception {
        try (var ring = new ShmSectionRing(dir.resolve("sections"), 2, true)) {
            var stream = new Streaming(ring, 2);
            var key = section(0, 4, 0);
            stream.bots.sections = List.of(key);
            assertEquals(ShmSectionRing.FLAG_EMPTY, stream.step().get(0).getFlags());
            stream.session.removeSubscription(1);
            stream.session.removeSubscription(2);
            stream.bots.populated.add(key);
            assertTrue(stream.step(stone(1, 64, 1)).isEmpty());
            stream.session.setSubscription(1, ClientSession.defaultProfile(1));
            stream.bots.sections = List.of();
            assertTrue(stream.step().isEmpty());
            assertEquals(0, ring.activeSlotCount());
            stream.bots.sections = List.of(key);
            assertEquals(0, stream.step().get(0).getSlotIndex());
            assertTrue(stream.step().isEmpty());
        }
    }

    @Test
    void retriesOneFailedAllocationPerSectionAfterGracePeriod(@TempDir Path dir) throws Exception {
        try (var ring = new ShmSectionRing(dir.resolve("sections"), 1, true, 2)) {
            var stream = new Streaming(ring, 2);
            var first = section(0, 4, 0);
            var second = section(1, 4, 0);
            stream.bots.sections = List.of(first, second);
            stream.bots.populated.add(first);
            var original = stream.step().get(0);
            stream.bots.populated.add(second);
            assertTrue(stream.step(stone(16, 64, 0)).isEmpty());
            assertEquals(List.of(second), stream.bots.attempts);
            stream.manager.onChunkUnloaded(first.dimension(), 0, 0);
            stream.bots.sections = List.of(second);
            assertTrue(stream.step().isEmpty());
            assertEquals(List.of(second), stream.bots.attempts);
            var replacement = stream.step().get(0);
            assertEquals(1, replacement.getChunkX());
            assertEquals(original.getSlotIndex(), replacement.getSlotIndex());
            assertTrue(replacement.getGeneration() > original.getGeneration());
            assertTrue(stream.step().isEmpty());
        }
    }

    private static SessionManager newManager(BotManager botManager) {
        LitmusServerConfig config = new LitmusServerConfig(
                Path.of("/tmp/litmus-test.sock"),
                "test-token",
                5000L,
                64,
                2,
                64);
        return new SessionManager(config, new AuthPolicy("test-token"), new FakeServerAdapter(), botManager);
    }

    private static final class RecordingSink implements FrameSink {
        final List<Frame> sent = new ArrayList<>();
        boolean open = true;
        boolean writable = true;

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public boolean isWritable() {
            return writable;
        }

        @Override
        public void writeAndFlush(Frame frame, boolean allowCompression) {
            sent.add(frame);
        }

        @Override
        public void close() {
            open = false;
        }
    }

    private static final class FakeServerAdapter implements ServerAdapter {
        @Override public String serverVersion() { return "test"; }
        @Override public String mcVersion() { return "1.19.4"; }
        @Override public float targetTps() { return 20.0f; }
        @Override public long currentTick() { return 1L; }
        @Override public List<String> dimensionIds() { return List.of("minecraft:overworld"); }
        @Override public PaletteSync paletteSync() { return PaletteSync.newBuilder().setPaletteHash(123L).build(); }
        @Override public TickControlResponse controlTick(TickControlRequest request) {
            return TickControlResponse.getDefaultInstance();
        }
    }

    private static final class FakeBotManager implements BotManager {
        final AtomicInteger spawnCount = new AtomicInteger();
        List<ChunkSectionKey> sections = List.of(new ChunkSectionKey("minecraft:overworld", 0, 0, 0));

        @Override
        public BotSpawnResponse spawnBot(BotSpawnRequest request) {
            int id = spawnCount.incrementAndGet();
            return BotSpawnResponse.newBuilder().setBotId(id).setName(request.getName()).build();
        }

        @Override
        public BotDespawnResponse despawnBot(BotDespawnRequest request) {
            return BotDespawnResponse.newBuilder().setBotId(request.getBotId()).setRemoved(true).build();
        }

        final List<BotActionFrame> actions = new ArrayList<>();

        @Override public BotListResponse listBots() {
            var list = BotListResponse.newBuilder();
            for (int id = 1; id <= spawnCount.get(); id++) {
                list.addBots(BotSummary.newBuilder().setBotId(id));
            }
            return list.build();
        }
        @Override public boolean hasBot(int botId) { return botId <= spawnCount.get(); }
        @Override public void applyActionFrame(BotActionFrame action) { actions.add(action); }

        @Override
        public BotTickState collectBotState(int botId, ObservationProfile profile, long serverTick, long lastInvHash) {
            return BotTickState.newBuilder().setBotId(botId).setServerTick(serverTick).build();
        }

        @Override
        public List<ChunkSectionKey> visibleChunkSections(int botId, int chunkRadius) {
            return sections;
        }

        @Override
        public ChunkSectionData extractChunkSection(ChunkSectionKey key, boolean includeLight, boolean maskOnly) {
            return ChunkSectionData.newBuilder().setDimension(key.dimension()).build();
        }

        @Override
        public ShmSectionEntry publishChunkSectionToShm(
                ShmSectionRing ring, int dimId, ChunkSectionKey key, boolean includeLight) {
            attempts.add(key);
            if (!populated.contains(key)) {
                return ShmSectionEntry.newBuilder()
                        .setDimId(dimId)
                        .setChunkX(key.chunkX())
                        .setSectionY(key.sectionY())
                        .setChunkZ(key.chunkZ())
                        .setSlotIndex(-1)
                        .setFlags(ShmSectionRing.FLAG_EMPTY)
                        .build();
            }
            byte[] masks = new byte[ShmSectionRing.MASK_PLANE_BYTES];
            byte[] states = new byte[ShmSectionRing.STATE_ID_PLANE_BYTES];
            masks[0] = 1;
            states[0] = 1;
            ShmSectionRing.PublishedSlot slot = ring.publishSection(
                    dimId, key.chunkX(), key.sectionY(), key.chunkZ(), 0, (short) 1,
                    masks, states, null, null);
            if (slot == null) return null;
            return ShmSectionEntry.newBuilder()
                    .setDimId(dimId)
                    .setChunkX(key.chunkX())
                    .setSectionY(key.sectionY())
                    .setChunkZ(key.chunkZ())
                    .setSlotIndex(slot.slotIndex())
                    .setDataOffset(slot.dataOffset())
                    .setDataSize(slot.dataSize())
                    .setGeneration(slot.generation())
                    .setFlags(slot.flags())
                    .build();
        }

        final Set<ChunkSectionKey> populated = new HashSet<>();
        final List<ChunkSectionKey> attempts = new ArrayList<>();
        List<BlockDelta> deltas = List.of();
        @Override public List<BlockDeltaBatch> drainBlockDeltas(long serverTick) {
            if (deltas.isEmpty()) return List.of();
            return List.of(BlockDeltaBatch.newBuilder().setDimension("minecraft:overworld")
                    .setServerTick(serverTick).addAllDeltas(deltas).build());
        }
        @Override public List<EntitySnapshotBatch> collectEntitySnapshots(long t, Map<Integer, ObservationProfile> p) {
            return List.of();
        }
        BotEventType event;
        @Override public List<BotEventBatch> drainEvents(long serverTick) {
            if (event == null) return List.of();
            return List.of(BotEventBatch.newBuilder().setBotId(1).setServerTick(serverTick)
                    .addEvents(BotEvent.newBuilder().setType(event)).build());
        }
    }
}
