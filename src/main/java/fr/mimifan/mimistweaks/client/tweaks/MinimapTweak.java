package fr.mimifan.mimistweaks.client.tweaks;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import fr.mimifan.mimistweaks.client.TweaksClient;
import fr.mimifan.mimistweaks.utils.TweaksClientSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

import java.io.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimap tweak: renders a circular minimap in the top-right corner of the HUD.
 * Architecture (two-phase, like JourneyMap):
 *  1. refreshVisibleChunks()  – samples only newly visible or stale chunks around
 *     the player and stores one ARGB color per block in a persistent cache.
 *     Once sampled, a chunk stays available from cache even if later unloaded.
 *  2. recomposeTexture()       – rebuilds the NativeImage only when the cache
 *     changed or when player movement produces a visible pixel shift.
 *  3. Player marker            – recomputed at every GUI render frame from the real
 *     (sub-block) player position → perfectly smooth even between texture recomposes.
 * Chunks never yet sampled remain dark grey until the next refresh sweeps over them.
 */
public final class MinimapTweak implements ClientTweak {

    // ── Configurable constants ───────────────────────────────────────────────
    /** Chunk render radius from config (3-12), stored as instance var to allow changes. */
    private int chunkRenderRadius = 7;
    /** Diameter = radius * 2 + 1. */
    private int diameter = 15;  // 7 * 2 + 1
    /** Sampling batch radius = render radius + 2. */
    private int chunkSampleRadius = 9;  // 7 + 2
    private int sampleDiameter = 19;  // 9 * 2 + 1
    /** Small visual overscan so the circular minimap is fully covered at the edges. */
    private static final int DISPLAY_EXTRA_CHUNKS = 1;

    // ── Legacy constants (keep for reference, no longer used) ─────────────────
    /** Ticks between world re-samples (~5 s at 20 TPS). */
    private static final int CHUNK_REFRESH_INTERVAL_TICKS = 20 * 5;
    /** Minimum age before a visible cached chunk may be re-sampled. */
    private static final int CHUNK_STALE_RESAMPLE_TICKS = 20 * 30;
    /** Hard upper bound for in-memory cached chunk snapshots. */
    private static final int MAX_CACHED_CHUNKS = 8192;
    /** ARGB color for chunks not yet in the cache. */
    private static final int UNRENDERED_CHUNK_ARGB = 0xFF242424;

    private static final class ChunkSnapshot {
        private final int[] colors = new int[256];
        private boolean hasData = false;
        private long lastSampleTick = Long.MIN_VALUE;
        private long lastAccessTick = Long.MIN_VALUE;
    }

    private boolean enabled = true;

    // ── Texture objects ──────────────────────────────────────────────────────
    private NativeImage      mapImage;
    private DynamicTexture   mapTexture;
    private ResourceLocation mapTextureLocation;
    private DynamicTexture   borderTexture;
    private ResourceLocation borderTextureLocation;
    private DynamicTexture   markerTexture;
    private ResourceLocation markerTextureLocation;
    private static final int MARKER_SIZE = 15; // odd so center pixel is exact
    private boolean textureReady   = false;
    private boolean textureDirty   = false;
    private int currentDisplaySize = -1;
    private float[] edgeAlphaMask;
    /**
     * Scratch window populated once per recomposeTexture() call — avoids a
     * per-pixel HashMap lookup (only diameter² lookups per recompose).
     */
    private int[][] chunkDataWindow = new int[17 * 17][];  // Initial size ((7+1)*2+1)^2

    // ── World color cache ────────────────────────────────────────────────────
    /** Chunk key → 16×16 ARGB block-color snapshot. World-relative, survives display-size changes. */
    private final HashMap<Long, ChunkSnapshot> chunkColorCache = new HashMap<>();

    // ── Snapshot / update state ──────────────────────────────────────────────
    private boolean snapshotReady         = false;
    private int     snapshotCenterBlockX;
    private int     snapshotCenterBlockZ;
    private float   snapshotBlockPerPixel = 1.0f;
    private long    nextChunkRefreshTick  = 0L;
    private int     lastVisibleCenterChunkX = Integer.MIN_VALUE;
    private int     lastVisibleCenterChunkZ = Integer.MIN_VALUE;
    private int     lastPlayerBlockX      = Integer.MIN_VALUE;
    private int     lastPlayerBlockZ      = Integer.MIN_VALUE;
    /** Whether to overlay the chunk grid (cached per recompose to avoid settings lookup per pixel). */
    private boolean cachedShowGrid        = false;

    // ── Disk persistence ─────────────────────────────────────────────────────
    private static final int CACHE_MAGIC   = 0x4D494D49; // 'MIMI'
    private static final int CACHE_VERSION = 2;
    private static final int SAVE_INTERVAL_TICKS = 20 * 30; // save every 30 s
    private File cacheFile          = null;
    private boolean cacheLoaded     = false;
    private boolean cacheDirty      = false;
    private long    nextSaveTick    = 0L;
    private ResourceLocation activeDimensionId = null;

    // ── ClientTweak implementation ───────────────────────────────────────────

    @Override public TweaksClient.Tweak id() { return TweaksClient.Tweak.MAP; }
    @Override public boolean isEnabled()      { return enabled; }
    public void syncEnabledFromSettings()     { this.enabled = TweaksClientSettings.isMinimapEnabled(); }

    @Override
    public void setEnabled(boolean enabled, LocalPlayer player, Minecraft mc) {
        this.enabled = enabled;
        TweaksClientSettings.setMinimapEnabled(enabled);
        player.displayClientMessage(Component.translatable(
                enabled ? "message.mimistweaks.minimap.enabled"
                        : "message.mimistweaks.minimap.disabled"), true);
        if (!enabled) releaseTexture();
    }

    @Override
    public void onClientTick(Minecraft mc, LocalPlayer player) {
        if (!enabled || mc.level == null) return;
        ensureTexture(mc);
        if (!textureReady) return;
        tickMapUpdate(mc, player);
    }

    public void onRenderGui(GuiGraphics guiGraphics, Minecraft mc) {
        if (!enabled || mc.player == null || mc.level == null) return;
        if (mc.screen != null) return;
        ensureTexture(mc);
        if (!textureReady) return;
        if (textureDirty) { mapTexture.upload(); textureDirty = false; }
        drawMinimap(guiGraphics, mc);
    }

    // ── Texture lifecycle ────────────────────────────────────────────────────

    private void ensureTexture(Minecraft mc) {
        int size = TweaksClientSettings.getMinimapDisplaySize();
        syncConfigRadius();  // Update radius from config
        if (textureReady && currentDisplaySize == size) return;
        releaseTextureOnly();   // keep chunkColorCache — block colors are display-independent
        mapImage         = new NativeImage(NativeImage.Format.RGBA, size, size, false);
        mapTexture       = new DynamicTexture(mapImage);
        mapTextureLocation = mc.getTextureManager().register("mimistweaks_minimap", mapTexture);
        mapTexture.setFilter(false, false);
        buildBorderTexture(mc, size);
        buildMarkerTexture(mc);
        edgeAlphaMask    = buildEdgeAlphaMask(size);
        currentDisplaySize = size;
        textureReady     = true;
        textureDirty     = true;
        snapshotReady    = false;
        nextChunkRefreshTick = 0L;          // force chunk refresh on next tick
        lastPlayerBlockX = Integer.MIN_VALUE;
        lastPlayerBlockZ = Integer.MIN_VALUE;
    }

    private void syncConfigRadius() {
        int newRadius = TweaksClientSettings.getMinimapChunkRadius();
        if (chunkRenderRadius != newRadius) {
            chunkRenderRadius = newRadius;
            diameter = chunkRenderRadius * 2 + 1;
            chunkSampleRadius = chunkRenderRadius + 2;
            sampleDiameter = chunkSampleRadius * 2 + 1;
            // Allocate the data window for the displayed diameter (base radius + small overscan).
            chunkDataWindow = new int[getComposeDiameter() * getComposeDiameter()][];
            // Reset viewport on radius change
            snapshotReady = false;
            lastVisibleCenterChunkX = Integer.MIN_VALUE;
            lastVisibleCenterChunkZ = Integer.MIN_VALUE;
        }
    }

    private void releaseTextureOnly() {
        if (mapTexture    != null) { mapTexture.close();    mapTexture    = null; }
        if (borderTexture != null) { borderTexture.close(); borderTexture = null; }
        if (markerTexture != null) { markerTexture.close(); markerTexture = null; }
        mapImage              = null;
        mapTextureLocation    = null;
        borderTextureLocation = null;
        markerTextureLocation = null;
        textureReady       = false;
        textureDirty       = false;
        currentDisplaySize = -1;
        edgeAlphaMask      = null;
        snapshotReady      = false;
        snapshotBlockPerPixel = 1.0f;
        lastPlayerBlockX   = Integer.MIN_VALUE;
        lastPlayerBlockZ   = Integer.MIN_VALUE;
    }

    private void releaseTexture() {
        saveCacheToDisk();
        releaseTextureOnly();
        clearWorldCacheState();
    }

    private void clearWorldCacheState() {
        chunkColorCache.clear();
        nextChunkRefreshTick = 0L;
        lastVisibleCenterChunkX = Integer.MIN_VALUE;
        lastVisibleCenterChunkZ = Integer.MIN_VALUE;
        snapshotReady = false;
        cacheDirty   = false;
        cacheFile    = null;
        cacheLoaded  = false;
        nextSaveTick = 0L;
        activeDimensionId = null;
    }

    // ── Edge-alpha mask (precomputed per display size) ───────────────────────

    private static float[] buildEdgeAlphaMask(int size) {
        int halfSize = size / 2;
        float radius  = halfSize - 0.5f;   // tighter edge for better circle
        float feather = 0.85f;              // smoother feathering
        float[] mask  = new float[size * size];
        for (int pz = 0; pz < size; pz++) {
            for (int px = 0; px < size; px++) {
                mask[pz * size + px] = softCircleCoverage(px, pz, halfSize, halfSize, radius, feather);
            }
        }
        return mask;
    }

    // ── Border texture (precomputed per display size) ────────────────────────

    private void buildBorderTexture(Minecraft mc, int size) {
        NativeImage img   = new NativeImage(NativeImage.Format.RGBA, size, size, false);
        int   halfSize    = size / 2;
        float outerRadius = halfSize - 0.5f;
        float innerRadius = halfSize - 2.3f;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int argb = 0;
                float outer = softRingCoverage(x, y, halfSize, halfSize, outerRadius, 0.9f);
                if (outer > 0.0f) argb = ((int)(outer * 140.0f) << 24) | 0x1E3A5A;
                float inner = softRingCoverage(x, y, halfSize, halfSize, innerRadius, 0.85f);
                if (inner > 0.0f) argb = alphaBlend(argb, ((int)(inner * 110.0f) << 24) | 0x0E2238);
                img.setPixelRGBA(x, y, argbToAbgr(argb));
            }
        }
        borderTexture = new DynamicTexture(img);
        borderTexture.setFilter(false, false);
        borderTextureLocation = mc.getTextureManager().register("mimistweaks_minimap_border", borderTexture);
        borderTexture.upload();
    }

    // ── Marker texture (precomputed once — zero sqrt per frame) ─────────────

    private void buildMarkerTexture(Minecraft mc) {
        int s = MARKER_SIZE;
        float cx = (s - 1) / 2.0f;
        NativeImage img = new NativeImage(NativeImage.Format.RGBA, s, s, false);
        for (int y = 0; y < s; y++) {
            for (int x = 0; x < s; x++) {
                int argb = blendMarkerDiscs(x, y, cx, cx);
                img.setPixelRGBA(x, y, argbToAbgr(argb));
            }
        }
        if (markerTexture != null) markerTexture.close();
        markerTexture = new DynamicTexture(img);
        markerTexture.setFilter(false, false);
        markerTextureLocation = mc.getTextureManager().register("mimistweaks_minimap_marker", markerTexture);
        markerTexture.upload();
    }

    /** Composites all marker disc layers at a single pixel (cx,cy = float centre). */
    private static int blendMarkerDiscs(int px, int py, float cx, float cy) {
        // Layers bottom→top, same radii and colours as the old drawSoftDisc calls.
        int argb = 0;
        argb = blendDisc(argb, px, py, cx, cy, 5.3f, 0xAF1E2830);
        argb = blendDisc(argb, px, py, cx, cy, 4.3f, 0xEAD9EFFF);
        argb = blendDisc(argb, px, py, cx, cy, 3.2f, 0xFF4A91C7);
        argb = blendDisc(argb, px, py, cx, cy, 1.8f, 0xFFF6F9FD);
        argb = blendDisc(argb, px, py, cx, cy, 1.0f, 0xFFF0D64A);
        return argb;
    }

    private static int blendDisc(int dst, int px, int py, float cx, float cy, float radius, int color) {
        float dx = px - cx, dy = py - cy;
        float dist = (float) Math.sqrt(dx * dx + dy * dy); // sqrt once per layer per pixel, precomputed
        float feather = 1.0f;
        float cov;
        if (dist <= radius) cov = 1.0f;
        else if (dist < radius + feather) {
            float t = (dist - radius) / feather;
            cov = 1.0f - t * t * (3.0f - 2.0f * t);
        } else return dst;
        int srcA = (int)((((color >>> 24) & 0xFF) * cov));
        int srcR = (color >> 16) & 0xFF, srcG = (color >> 8) & 0xFF, srcB = color & 0xFF;
        return alphaBlend(dst, (srcA << 24) | (srcR << 16) | (srcG << 8) | srcB);
    }

    // ── Main tick ────────────────────────────────────────────────────────────

    private void tickMapUpdate(Minecraft mc, LocalPlayer player) {
        Level level = mc.level;
        if (level == null) return;

        syncConfigRadius();  // Update radius from config every tick
        ensureCacheSession(mc, level);

        int  pX       = Mth.floor(player.getX());
        int  pZ       = Mth.floor(player.getZ());
        int  centerChunkX = pX >> 4;
        int  centerChunkZ = pZ >> 4;
        long gameTime = level.getGameTime();

        // Periodic save.
        if (gameTime >= nextSaveTick) {
            pruneChunkCache();
            saveCacheToDisk();
            nextSaveTick = gameTime + SAVE_INTERVAL_TICKS;
        }

        boolean needRefresh = gameTime >= nextChunkRefreshTick;
        boolean chunkWindowChanged = centerChunkX != lastVisibleCenterChunkX || centerChunkZ != lastVisibleCenterChunkZ;
        boolean showGrid = TweaksClientSettings.isMinimapShowChunkGrid();
        boolean renderSettingsChanged = cachedShowGrid != showGrid;
        cachedShowGrid = showGrid;
        boolean visibleChunksChanged = false;

        // Phase 1 – world sampling: strict periodic batches only.
        // Moving into a new area will display cached/unrendered data until next batch tick.
        if (needRefresh) {
            visibleChunksChanged = refreshVisibleChunks(level, centerChunkX, centerChunkZ, gameTime);
        }
        if (needRefresh) {
            nextChunkRefreshTick = gameTime + CHUNK_REFRESH_INTERVAL_TICKS;
        }

        if (chunkWindowChanged) {
            lastVisibleCenterChunkX = centerChunkX;
            lastVisibleCenterChunkZ = centerChunkZ;
        }

        boolean playerMoved = (pX != lastPlayerBlockX || pZ != lastPlayerBlockZ);
        boolean visibleShift = playerMoved && hasVisibleTextureShift(pX, pZ);

        // Phase 2 – texture recomposition (light, cache reads only)
        if (visibleChunksChanged || renderSettingsChanged || visibleShift || !snapshotReady) {
            recomposeTexture(pX, pZ);
            snapshotCenterBlockX = pX;
            snapshotCenterBlockZ = pZ;
            snapshotReady        = true;
            textureDirty         = true;
        }
        lastPlayerBlockX = pX;
        lastPlayerBlockZ = pZ;
    }

    // ── Disk persistence ─────────────────────────────────────────────────────

    private void ensureCacheSession(Minecraft mc, Level level) {
        ResourceLocation dimensionId = level.dimension().location();
        if (activeDimensionId != null && !activeDimensionId.equals(dimensionId)) {
            saveCacheToDisk();
            clearWorldCacheState();
        }

        if (!cacheLoaded) {
            activeDimensionId = dimensionId;
            cacheFile = resolveCacheFile(mc, level);
            loadCacheFromDisk();
            cacheLoaded = true;
            nextSaveTick = level.getGameTime() + SAVE_INTERVAL_TICKS;
            nextChunkRefreshTick = 0L;
            snapshotReady = false;
        }
    }

    private static File resolveCacheFile(Minecraft mc, Level level) {
        String dimKey = level.dimension().location().toString()
                .replace(':', '_').replace('/', '_');
        File dir = new File(mc.gameDirectory, "mimistweaks/mapcache");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, dimKey + ".bin");
    }

    private void loadCacheFromDisk() {
        if (cacheFile == null || !cacheFile.exists()) return;
        chunkColorCache.clear();
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(cacheFile)))) {
            if (in.readInt() != CACHE_MAGIC || in.readInt() != CACHE_VERSION) return;
            int count = in.readInt();
            for (int i = 0; i < count; i++) {
                long key = in.readLong();
                ChunkSnapshot snapshot = new ChunkSnapshot();
                for (int j = 0; j < 256; j++) snapshot.colors[j] = in.readInt();
                snapshot.hasData = true;
                snapshot.lastSampleTick = 0L;
                snapshot.lastAccessTick = 0L;
                chunkColorCache.put(key, snapshot);
            }
        } catch (IOException ignored) {}
    }

    private void saveCacheToDisk() {
        if (cacheFile == null || chunkColorCache.isEmpty() || !cacheDirty) return;
        try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(cacheFile)))) {
            int savedCount = 0;
            for (ChunkSnapshot snapshot : chunkColorCache.values()) {
                if (snapshot.hasData) savedCount++;
            }
            if (savedCount <= 0) return;
            out.writeInt(CACHE_MAGIC);
            out.writeInt(CACHE_VERSION);
            out.writeInt(savedCount);
            for (Map.Entry<Long, ChunkSnapshot> entry : chunkColorCache.entrySet()) {
                ChunkSnapshot snapshot = entry.getValue();
                if (!snapshot.hasData) continue;
                out.writeLong(entry.getKey());
                for (int color : snapshot.colors) out.writeInt(color);
            }
            cacheDirty = false;
        } catch (IOException ignored) {}
    }

    private void pruneChunkCache() {
        if (chunkColorCache.isEmpty()) return;

        if (chunkColorCache.size() > MAX_CACHED_CHUNKS) {
            ArrayList<Map.Entry<Long, ChunkSnapshot>> entries = new ArrayList<>(chunkColorCache.entrySet());
            entries.sort(Comparator.comparingLong(entry -> entry.getValue().lastAccessTick));
            int removeCount = chunkColorCache.size() - MAX_CACHED_CHUNKS;
            for (int i = 0; i < removeCount; i++) {
                chunkColorCache.remove(entries.get(i).getKey());
            }
            cacheDirty = true;
        }
    }

    // ── Phase 1: world sampling → cache ─────────────────────────────────────

    private boolean refreshVisibleChunks(Level level, int centerChunkX, int centerChunkZ, long gameTime) {
        boolean changed = false;
        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

        for (int relCZ = 0; relCZ < sampleDiameter; relCZ++) {
            int chunkZ = centerChunkZ - chunkSampleRadius + relCZ;
            int dz = relCZ - chunkSampleRadius;
            int baseBlockZ = chunkZ << 4;
            for (int relCX = 0; relCX < sampleDiameter; relCX++) {
                int dx = relCX - chunkSampleRadius;
                // Circular filter: skip corners far outside the display circle.
                // Use a slightly larger radius to ensure render bounds are covered.
                if (dx * dx + dz * dz > (chunkRenderRadius + 3) * (chunkRenderRadius + 3)) continue;
                int chunkX = centerChunkX - chunkSampleRadius + relCX;
                long key = chunkKey(chunkX, chunkZ);
                ChunkSnapshot snapshot = chunkColorCache.get(key);
                if (snapshot != null) {
                    snapshot.lastAccessTick = gameTime;
                }
                if (!level.getChunkSource().hasChunk(chunkX, chunkZ)) {
                    continue;
                }
                if (snapshot == null) {
                    snapshot = new ChunkSnapshot();
                    snapshot.lastAccessTick = gameTime;
                    chunkColorCache.put(key, snapshot);
                }
                if (snapshot.hasData && gameTime - snapshot.lastSampleTick < CHUNK_STALE_RESAMPLE_TICKS) {
                    continue;
                }

                int baseBlockX = chunkX << 4;
                for (int bz = 0; bz < 16; bz++) {
                    for (int bx = 0; bx < 16; bx++) {
                        snapshot.colors[bz * 16 + bx] = sampleBlockColor(
                                level, baseBlockX + bx, baseBlockZ + bz, mutablePos);
                    }
                }
                snapshot.hasData = true;
                snapshot.lastSampleTick = gameTime;
                cacheDirty = true;
                changed = true;
            }
        }
        return changed;
    }

    private static int sampleBlockColor(Level level, int worldX, int worldZ, BlockPos.MutableBlockPos pos) {
        if (!level.getChunkSource().hasChunk(worldX >> 4, worldZ >> 4)) {
            return UNRENDERED_CHUNK_ARGB;
        }
        int topY   = level.getHeight(Heightmap.Types.WORLD_SURFACE, worldX, worldZ);
        int northY = level.getHeight(Heightmap.Types.WORLD_SURFACE, worldX, worldZ - 1);
        pos.set(worldX, Math.max(topY - 1, level.getMinBuildHeight()), worldZ);
        BlockState bs     = level.getBlockState(pos);
        MapColor   mapCol = bs.getMapColor(level, pos);

        float shade;
        if      (topY > northY) shade = 0.78f;
        else if (topY < northY) shade = 0.96f;
        else                    shade = 0.89f;

        int argb;
        if (mapCol == MapColor.NONE || mapCol.col == 0) {
            argb = 0xFF1E1E1E;
        } else {
            int col = mapCol.col;
            int r = (int)(((col >> 16) & 0xFF) * shade);
            int g = (int)(((col >>  8) & 0xFF) * shade);
            int b = (int)( (col        & 0xFF) * shade);
            argb = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return argb;
    }

    // ── Phase 2: texture recomposition from cache ────────────────────────────

    private void recomposeTexture(int centerBlockX, int centerBlockZ) {
        if (mapImage == null) return;
        int   displaySize   = currentDisplaySize;
        int   halfSize      = displaySize / 2;
        float blockPerPixel = getBlockPerPixel(displaySize);
        snapshotBlockPerPixel = blockPerPixel;

        int composeDiameter = getComposeDiameter();
        int composeRadius = composeDiameter / 2;

        int originChunkX = (centerBlockX >> 4) - composeRadius;
        int originChunkZ = (centerBlockZ >> 4) - composeRadius;

        // One HashMap lookup per chunk (composeDiameter² total), not per pixel.
        for (int relCZ = 0; relCZ < composeDiameter; relCZ++) {
            for (int relCX = 0; relCX < composeDiameter; relCX++) {
                ChunkSnapshot snapshot = chunkColorCache.get(chunkKey(originChunkX + relCX, originChunkZ + relCZ));
                chunkDataWindow[relCZ * composeDiameter + relCX] = snapshot != null && snapshot.hasData ? snapshot.colors : null;
            }
        }

        // Compose each pixel from the scratch window — pure array reads, zero HashMap.
        for (int pz = 0; pz < displaySize; pz++) {
            for (int px = 0; px < displaySize; px++) {
                float edgeAlpha = edgeAlphaMask != null ? edgeAlphaMask[pz * displaySize + px] : 1.0f;
                if (edgeAlpha <= 0.0f) { mapImage.setPixelRGBA(px, pz, 0); continue; }

                int worldX = centerBlockX + Math.round((px - halfSize) * blockPerPixel);
                int worldZ = centerBlockZ + Math.round((pz - halfSize) * blockPerPixel);

                // Continuous world coordinates (without rounding) for accurate chunk-grid projection.
                double worldXd = centerBlockX + (px - halfSize) * (double) blockPerPixel;
                double worldZd = centerBlockZ + (pz - halfSize) * (double) blockPerPixel;

                int relCX = (worldX >> 4) - originChunkX;
                int relCZ = (worldZ >> 4) - originChunkZ;

                int argb;
                if (relCX >= 0 && relCX < composeDiameter && relCZ >= 0 && relCZ < composeDiameter) {
                    int[] colors = chunkDataWindow[relCZ * composeDiameter + relCX];
                    argb = (colors != null)
                            ? colors[(worldZ & 15) * 16 + (worldX & 15)]
                            : UNRENDERED_CHUNK_ARGB;
                } else {
                    argb = UNRENDERED_CHUNK_ARGB;
                }

                // Chunk grid overlay applied to ALL pixels (including unrendered grey chunks)
                // so the grid is always visible as a navigation reference.
                if (cachedShowGrid && (crossesChunkBoundary(worldXd, blockPerPixel)
                        || crossesChunkBoundary(worldZd, blockPerPixel))) {
                    int a = (argb >>> 24) & 0xFF;
                    int r = (int)(((argb >> 16) & 0xFF) * 0.65f);
                    int g = (int)(((argb >>  8) & 0xFF) * 0.65f);
                    int b = (int)( (argb        & 0xFF) * 0.65f);
                    argb = (a << 24) | (r << 16) | (g << 8) | b;
                }

                if (edgeAlpha < 1.0f) argb = applyAlpha(argb, edgeAlpha);
                mapImage.setPixelRGBA(px, pz, argbToAbgr(argb));
            }
        }
    }

    private boolean hasVisibleTextureShift(int centerBlockX, int centerBlockZ) {
        if (!snapshotReady || currentDisplaySize <= 0) {
            return true;
        }
        float blockPerPixel = getBlockPerPixel(currentDisplaySize);
        return Math.round((snapshotCenterBlockX - centerBlockX) / blockPerPixel) != 0
                || Math.round((snapshotCenterBlockZ - centerBlockZ) / blockPerPixel) != 0;
    }

    private float getBlockPerPixel(int displaySize) {
        return (getComposeDiameter() * 16) / (float) displaySize;
    }

    private int getComposeDiameter() {
        return (chunkRenderRadius + DISPLAY_EXTRA_CHUNKS) * 2 + 1;
    }

    private static boolean crossesChunkBoundary(double worldCoordCenter, float blockPerPixel) {
        double halfSpan = blockPerPixel * 0.5d;
        double min = worldCoordCenter - halfSpan + 1.0e-6d;
        double max = worldCoordCenter + halfSpan - 1.0e-6d;
        int minChunk = Math.floorDiv((int) Math.floor(min), 16);
        int maxChunk = Math.floorDiv((int) Math.floor(max), 16);
        return minChunk != maxChunk;
    }

    // ── HUD rendering ────────────────────────────────────────────────────────

    private void drawMinimap(GuiGraphics guiGraphics, Minecraft mc) {
        int displaySize = currentDisplaySize;
        int halfSize    = displaySize / 2;
        int screenW     = mc.getWindow().getGuiScaledWidth();
        final int margin = 8;
        int mapX = screenW - displaySize - margin;
        int mapY = Math.max(4, margin - 4);

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        guiGraphics.blit(mapTextureLocation, mapX, mapY, 0, 0,
                displaySize, displaySize, displaySize, displaySize);

        drawSoftBorder(guiGraphics, mapX, mapY, displaySize);

        // Player marker — real sub-block position every frame, perfectly smooth.
        int markerX = mapX + halfSize;
        int markerY = mapY + halfSize;
        if (snapshotReady && snapshotBlockPerPixel > 0.0f && mc.player != null) {
            float relX = (float)((mc.player.getX() - snapshotCenterBlockX) / snapshotBlockPerPixel);
            float relZ = (float)((mc.player.getZ() - snapshotCenterBlockZ) / snapshotBlockPerPixel);
            float maxR = halfSize - 2.5f;
            float distSq = relX * relX + relZ * relZ;
            if (distSq > maxR * maxR) {
                float s = maxR / (float) Math.sqrt(distSq);
                relX *= s; relZ *= s;
            }
            markerX = Math.round(mapX + halfSize + relX);
            markerY = Math.round(mapY + halfSize + relZ);
        }
        drawPlayerArrow(guiGraphics, markerX, markerY);
        guiGraphics.fill(markerX - 1, markerY - 1, markerX + 2, markerY + 2, 0xF2F8FBFF);

        if (TweaksClientSettings.isMinimapShowCardinals()) {
            Font font    = mc.font;
            int centerX  = mapX + halfSize;
            int centerY  = mapY + halfSize;
            int labelInset = 5;
            guiGraphics.drawString(font, "N",
                    centerX - font.width("N") / 2, centerY - halfSize + labelInset, 0xFFFF4444, true);
            guiGraphics.drawString(font, "S",
                    centerX - font.width("S") / 2, centerY + halfSize - labelInset - font.lineHeight, 0xFFDDDDDD, true);
            guiGraphics.drawString(font, "W",
                    centerX - halfSize + labelInset, centerY - font.lineHeight / 2, 0xFFDDDDDD, true);
            guiGraphics.drawString(font, "E",
                    centerX + halfSize - labelInset - font.width("E"), centerY - font.lineHeight / 2, 0xFFDDDDDD, true);
        }
    }

    private void drawPlayerArrow(GuiGraphics g, int cx, int cy) {
        if (markerTextureLocation == null) return;
        int half = MARKER_SIZE / 2;
        g.blit(markerTextureLocation, cx - half, cy - half, 0, 0,
                MARKER_SIZE, MARKER_SIZE, MARKER_SIZE, MARKER_SIZE);
    }

    private void drawSoftBorder(GuiGraphics g, int mapX, int mapY, int size) {
        if (borderTextureLocation == null) return;
        g.blit(borderTextureLocation, mapX, mapY, 0, 0, size, size, size, size);
    }


    // ── Anti-aliasing helpers ────────────────────────────────────────────────

    private static float softCircleCoverage(float x, float y, float cx, float cy,
                                            float radius, float feather) {
        final int N = 12;  // Increased from 8 for better quality
        float cov = 0.0f;
        for (int sy = 0; sy < N; sy++) {
            for (int sx = 0; sx < N; sx++) {
                float sX = x + (sx + 0.5f) / N, sY = y + (sy + 0.5f) / N;
                float dx = sX - cx, dy = sY - cy;
                float dist = (float) Math.sqrt(dx * dx + dy * dy);
                if (dist <= radius) {
                    cov += 1.0f;
                } else if (dist < radius + feather) {
                    float t = Mth.clamp((dist - radius) / feather, 0.0f, 1.0f);
                    cov += 1.0f - t * t * (3.0f - 2.0f * t);
                }
            }
        }
        return cov / (N * N);
    }

    private static float softRingCoverage(float x, float y, float cx, float cy,
                                          float radius, float halfWidth) {
        final int N = 14;  // Increased from 10 for better quality
        float cov = 0.0f;
        for (int sy = 0; sy < N; sy++) {
            for (int sx = 0; sx < N; sx++) {
                float sX = x + (sx + 0.5f) / N, sY = y + (sy + 0.5f) / N;
                float dx = sX - cx, dy = sY - cy;
                float dist  = (float) Math.sqrt(dx * dx + dy * dy);
                float delta = Math.abs(dist - radius);
                if (delta < halfWidth) {
                    float t = 1.0f - delta / halfWidth;
                    cov += t * t * (3.0f - 2.0f * t);
                }
            }
        }
        return cov / (N * N);
    }

    // ── Color / encoding helpers ─────────────────────────────────────────────

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long)(chunkX) & 0xFFFFFFFFL) | (((long)(chunkZ) & 0xFFFFFFFFL) << 32);
    }

    private static int argbToAbgr(int argb) {
        return (argb & 0xFF00FF00)
                | ((argb & 0x00FF0000) >> 16)
                | ((argb & 0x000000FF) << 16);
    }


    private static int applyAlpha(int argb, float alphaScale) {
        int a = (int)(((argb >>> 24) & 0xFF) * alphaScale);
        return (argb & 0x00FFFFFF) | (a << 24);
    }

    private static int alphaBlend(int dstArgb, int srcArgb) {
        int srcA = (srcArgb >>> 24) & 0xFF;
        if (srcA <= 0)   return dstArgb;
        if (srcA >= 255) return srcArgb;
        int dstA = (dstArgb >>> 24) & 0xFF;
        int outA = srcA + ((dstA * (255 - srcA) + 127) / 255);
        if (outA <= 0) return 0;
        int srcR = (srcArgb >>> 16) & 0xFF, srcG = (srcArgb >>> 8) & 0xFF, srcB = srcArgb & 0xFF;
        int dstR = (dstArgb >>> 16) & 0xFF, dstG = (dstArgb >>> 8) & 0xFF, dstB = dstArgb & 0xFF;
        return (outA << 24)
                | (((srcR * srcA + dstR * (255 - srcA) + 127) / 255) << 16)
                | (((srcG * srcA + dstG * (255 - srcA) + 127) / 255) << 8)
                |  ((srcB * srcA + dstB * (255 - srcA) + 127) / 255);
    }
}

