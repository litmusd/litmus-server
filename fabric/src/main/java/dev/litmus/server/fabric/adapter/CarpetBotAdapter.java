package dev.litmus.server.fabric.adapter;

import dev.litmus.server.core.shm.ShmSectionRing;
import dev.litmus.server.core.spi.BotManager;
import dev.litmus.server.core.spi.ChunkSectionKey;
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
import dev.litmus.server.protocol.v1.ClickContainerSlot;
import dev.litmus.server.protocol.v1.DiscreteAction;
import dev.litmus.server.protocol.v1.EntitySnapshotBatch;
import dev.litmus.server.protocol.v1.ObservationProfile;
import dev.litmus.server.protocol.v1.ShmSectionEntry;
import dev.litmus.server.protocol.v1.StopAllActions;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fabric + Carpet implementation of {@link BotManager}.
 * All methods execute on the Minecraft server main thread.
 */
public final class CarpetBotAdapter implements BotManager {
    private final MinecraftServer server;
    private final WorldDeltaCollector worldDeltaCollector;
    private final EventBridge eventBridge;
    private final boolean carpetLoaded;

    private final Set<Integer> swimJumps = new HashSet<>();
    private final AtomicInteger nextBotId = new AtomicInteger(1);
    private final ConcurrentHashMap<Integer, ServerPlayer> botsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> botIdsByUuid = new ConcurrentHashMap<>();

    public CarpetBotAdapter(MinecraftServer server, WorldDeltaCollector worldDeltaCollector) {
        this.server = server;
        this.worldDeltaCollector = worldDeltaCollector;
        this.eventBridge = new EventBridge(botIdsByUuid::get);
        this.carpetLoaded = FabricLoader.getInstance().isModLoaded("carpet");
    }

    public EventBridge eventBridge() {
        return eventBridge;
    }

    @Override
    public BotSpawnResponse spawnBot(BotSpawnRequest request) {
        if (!carpetLoaded) {
            throw new IllegalStateException("Fabric Carpet is not installed");
        }
        String name = request.getName();
        if (name == null || name.isBlank() || name.length() > 16) {
            throw new IllegalArgumentException("Bot name must be 1..16 characters");
        }
        if (server.getPlayerList().getPlayerByName(name) != null) {
            throw new IllegalArgumentException("Player already online: " + name);
        }

        ResourceLocation dimLoc = request.getDimension().isBlank()
                ? Level.OVERWORLD.location()
                : ResourceLocation.tryParse(request.getDimension());
        if (dimLoc == null) {
            throw new IllegalArgumentException("Invalid dimension: " + request.getDimension());
        }
        ResourceKey<Level> dimKey = ResourceKey.create(Registries.DIMENSION, dimLoc);
        ServerLevel level = server.getLevel(dimKey);
        if (level == null) {
            throw new IllegalArgumentException("Unknown dimension: " + dimLoc);
        }

        GameType gameType = switch (request.getGamemode()) {
            case GAME_MODE_CREATIVE -> GameType.CREATIVE;
            case GAME_MODE_ADVENTURE -> GameType.ADVENTURE;
            case GAME_MODE_SPECTATOR -> GameType.SPECTATOR;
            default -> GameType.SURVIVAL;
        };

        ServerPlayer fake = CarpetBridge.spawnFake(
                server,
                name,
                request.getX(),
                request.getY(),
                request.getZ(),
                request.getYaw(),
                request.getPitch(),
                dimKey,
                gameType,
                request.getFlying());
        if (fake == null) {
            throw new IllegalStateException("Carpet failed to spawn fake player: " + name);
        }

        int botId = nextBotId.getAndIncrement();
        botsById.put(botId, fake);
        botIdsByUuid.put(fake.getUUID(), botId);
        eventBridge.initBotQueue(botId);

        return BotSpawnResponse.newBuilder()
                .setBotId(botId)
                .setName(fake.getGameProfile().getName())
                .setUuid(fake.getUUID().toString())
                .setDimension(fake.getLevel().dimension().location().toString())
                .setX(fake.getX())
                .setY(fake.getY())
                .setZ(fake.getZ())
                .build();
    }

    private ServerPlayer unregister(int botId) {
        ServerPlayer player = botsById.remove(botId);
        if (player != null) {
            botIdsByUuid.remove(player.getUUID(), botId);
            eventBridge.removeBotQueue(botId);
            swimJumps.remove(botId);
        }
        return player;
    }

    @Override
    public BotDespawnResponse despawnBot(BotDespawnRequest request) {
        ServerPlayer player = unregister(request.getBotId());
        if (player == null) {
            return BotDespawnResponse.newBuilder()
                    .setBotId(request.getBotId())
                    .setRemoved(false)
                    .build();
        }
        if (carpetLoaded && !player.hasDisconnected()) {
            stopInputs(request.getBotId(), player);
            CarpetBridge.killFake(player, request.getReason());
        }
        return BotDespawnResponse.newBuilder()
                .setBotId(request.getBotId())
                .setRemoved(true)
                .build();
    }

    @Override
    public BotListResponse listBots() {
        BotListResponse.Builder builder = BotListResponse.newBuilder();
        for (Map.Entry<Integer, ServerPlayer> entry : botsById.entrySet()) {
            ServerPlayer p = entry.getValue();
            if (p.hasDisconnected()) {
                unregister(entry.getKey());
                continue;
            }
            builder.addBots(BotSummary.newBuilder()
                    .setBotId(entry.getKey())
                    .setName(p.getGameProfile().getName())
                    .setUuid(p.getUUID().toString())
                    .setDimension(p.getLevel().dimension().location().toString())
                    .setX(p.getX())
                    .setY(p.getY())
                    .setZ(p.getZ())
                    .setAlive(p.isAlive())
                    .build());
        }
        return builder.build();
    }

    @Override
    public boolean hasBot(int botId) {
        ServerPlayer player = botsById.get(botId);
        if (player != null && player.hasDisconnected()) {
            unregister(botId);
            return false;
        }
        return player != null;
    }

    private Integer managedId(ServerPlayer player) {
        Integer id = botIdsByUuid.get(player.getUUID());
        return id != null && botsById.get(id) == player ? id : null;
    }

    public boolean manages(ServerPlayer player) {
        return managedId(player) != null;
    }

    /** Called immediately after vanilla death, only for the current managed instance. */
    public boolean stopOnDeath(ServerPlayer player) {
        Integer id = managedId(player);
        if (id == null) {
            return false;
        }
        stopInputs(id, player);
        return true;
    }

    private void stopInputs(int id, ServerPlayer player) {
        swimJumps.remove(id);
        CarpetBridge.applyActionPack(player, BotActionFrame.newBuilder().setBotId(id).setHasMovement(true)
                .addDiscreteActions(DiscreteAction.newBuilder().setStopAll(StopAllActions.getDefaultInstance()))
                .build());
    }

    /** Release held swim input on water or lava exit even when no new movement frame arrives. */
    public void releaseDrySwimJumps() {
        swimJumps.removeIf(id -> {
            ServerPlayer player = botsById.get(id);
            if (player == null || player.hasDisconnected()) {
                return true;
            }
            if (CarpetBridge.needsHeldJump(player)) {
                return false;
            }
            CarpetBridge.releaseJump(player);
            return true;
        });
    }

    @Override
    public void applyActionFrame(BotActionFrame action) {
        if (!carpetLoaded) {
            return;
        }
        ServerPlayer player = botsById.get(action.getBotId());
        if (player == null || player.hasDisconnected()) {
            return;
        }
        if (action.getDiscreteActionsList().stream().anyMatch(DiscreteAction::hasRespawn)) {
            // Never replay movement bundled with a respawn, even on a duplicate.
            // Vanilla's request path also updates the connection's player reference.
            if (!player.isAlive()) {
                var connection = player.connection;
                connection.handleClientCommand(new ServerboundClientCommandPacket(
                        ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
                botsById.put(action.getBotId(), connection.player);
                stopInputs(action.getBotId(), connection.player);
            }
            return;
        }
        if (!player.isAlive()) {
            return;
        }
        CarpetBridge.applyActionPack(player, action);
        if (action.getHasMovement()) {
            if (action.getJump() && CarpetBridge.needsHeldJump(player)) {
                swimJumps.add(action.getBotId());
            } else {
                swimJumps.remove(action.getBotId());
            }
        }

        for (DiscreteAction discrete : action.getDiscreteActionsList()) {
            switch (discrete.getActionCase()) {
                case STOP_ALL -> swimJumps.remove(action.getBotId());
                case CLICK_CONTAINER_SLOT -> handleContainerClick(action.getBotId(), player, discrete.getClickContainerSlot());
                case CLOSE_CONTAINER -> {
                    int containerId = player.containerMenu.containerId;
                    player.closeContainer();
                    eventBridge.push(action.getBotId(), BotEvent.newBuilder()
                            .setType(BotEventType.BOT_EVENT_CONTAINER_CLOSED)
                            .setContainerId(containerId)
                            .setSuccess(true)
                            .build());
                }
                case SEND_CHAT -> {
                    String text = discrete.getSendChat().getText();
                    if (!text.isBlank()) {
                        server.getPlayerList().broadcastSystemMessage(
                                net.minecraft.network.chat.Component.literal(
                                        "<" + player.getGameProfile().getName() + "> " + text),
                                false);
                    }
                }
                case RUN_COMMAND -> {
                    String cmd = discrete.getRunCommand().getCommand();
                    if (!cmd.isBlank()) {
                        server.getCommands().performPrefixedCommand(
                                player.createCommandSourceStack(), cmd);
                    }
                }
                default -> {
                    // Handled in CarpetBridge
                }
            }
        }
    }

    private void handleContainerClick(int botId, ServerPlayer player, ClickContainerSlot click) {
        if (player.containerMenu.containerId != click.getContainerId()) {
            eventBridge.push(botId, BotEvent.newBuilder()
                    .setType(BotEventType.BOT_EVENT_ACTION_RESULT)
                    .setSource("click_container_slot")
                    .setMessage("Container ID mismatch")
                    .setSuccess(false)
                    .build());
            return;
        }
        ClickType clickType = switch (click.getClickType()) {
            case CLICK_QUICK_MOVE -> ClickType.QUICK_MOVE;
            case CLICK_SWAP -> ClickType.SWAP;
            case CLICK_CLONE -> ClickType.CLONE;
            case CLICK_THROW -> ClickType.THROW;
            case CLICK_QUICK_CRAFT -> ClickType.QUICK_CRAFT;
            case CLICK_PICKUP_ALL -> ClickType.PICKUP_ALL;
            default -> ClickType.PICKUP;
        };
        player.containerMenu.clicked(click.getSlot(), click.getButton(), clickType, player);
        player.containerMenu.broadcastChanges();
        eventBridge.push(botId, BotEvent.newBuilder()
                .setType(BotEventType.BOT_EVENT_ACTION_RESULT)
                .setSource("click_container_slot")
                .setSuccess(true)
                .build());
    }

    @Override
    public BotTickState collectBotState(
            int botId,
            ObservationProfile profile,
            long serverTick,
            long lastInventoryHash) {
        ServerPlayer player = botsById.get(botId);
        if (player == null || player.hasDisconnected()) {
            return null;
        }
        if (!player.isAlive()) {
            profile = profile.toBuilder().setIncludeInventory(false).setIncludeRaycast(false).build();
        }
        return PlayerStateCollector.collect(botId, player, profile, serverTick, lastInventoryHash);
    }

    @Override
    public List<ChunkSectionKey> visibleChunkSections(int botId, int chunkRadius) {
        ServerPlayer player = botsById.get(botId);
        if (player == null || player.hasDisconnected()) {
            return List.of();
        }
        return worldDeltaCollector.visibleChunkSections(player, chunkRadius);
    }

    @Override
    public ChunkSectionData extractChunkSection(
            ChunkSectionKey key,
            boolean includeLight,
            boolean semanticMaskOnly) {
        ResourceLocation dimLoc = ResourceLocation.tryParse(key.dimension());
        if (dimLoc == null) {
            return null;
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimLoc));
        if (level == null) {
            return null;
        }
        return worldDeltaCollector.extractChunkSection(level, key, includeLight, semanticMaskOnly);
    }

    @Override
    public ShmSectionEntry publishChunkSectionToShm(
            ShmSectionRing ring,
            int dimId,
            ChunkSectionKey key,
            boolean includeLight) {
        ResourceLocation dimLoc = ResourceLocation.tryParse(key.dimension());
        if (dimLoc == null) {
            return null;
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimLoc));
        if (level == null) {
            return null;
        }
        return worldDeltaCollector.publishChunkSectionToShm(level, ring, dimId, key, includeLight);
    }

    @Override
    public List<BlockDeltaBatch> drainBlockDeltas(long serverTick) {
        return worldDeltaCollector.drainBlockDeltas(serverTick);
    }

    @Override
    public List<EntitySnapshotBatch> collectEntitySnapshots(
            long serverTick,
            Map<Integer, ObservationProfile> activeProfiles) {
        return worldDeltaCollector.collectEntitySnapshots(serverTick, botsById, activeProfiles);
    }

    @Override
    public List<BotEventBatch> drainEvents(long serverTick) {
        return eventBridge.drain(serverTick);
    }
}
