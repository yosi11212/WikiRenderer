package com.pigicial.wikirenderer.render.area.live;

import com.mojang.blaze3d.Blaze3D;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.pigicial.wikirenderer.WikiRenderer;
import com.pigicial.wikirenderer.WikiRendererKeybinds;
import com.pigicial.wikirenderer.property.GlobalProperties;
import com.pigicial.wikirenderer.render.area.AreaEntityRefreshMode;
import com.pigicial.wikirenderer.render.area.AreaPropertyBundle;
import com.pigicial.wikirenderer.render.area.AreaRenderable;
import com.pigicial.wikirenderer.render.export.CropData;
import com.pigicial.wikirenderer.render.export.ExportPathSpec;
import com.pigicial.wikirenderer.render.export.ImageCropper;
import com.pigicial.wikirenderer.render.export.RenderableDispatcher;
import com.pigicial.wikirenderer.render.export.animation.AnimationFormat;
import com.pigicial.wikirenderer.render.export.animation.ffmpeg.FFmpegDispatcher;
import com.pigicial.wikirenderer.render.export.animation.gifski.GifskiDispatcher;
import com.pigicial.wikirenderer.render.particle.ParticleDisplayCondition;
import com.pigicial.wikirenderer.screen.RenderScreen;
import com.pigicial.wikirenderer.screen.ScreenSchedulerAndSaver;
import com.pigicial.wikirenderer.util.Translate;
import com.pigicial.wikirenderer.util.compatibility.ShaderCheck;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Records an area render in real time while the player keeps playing, then turns the frames into an animation.
 * <p>
 * Unlike the animation export, which loops a render while the render screen is open, this captures whatever
 * actually happens inside the area (the player, other entities, particles and block changes).
 */
public class LiveAreaRecorder {

    private static final long COUNTDOWN_NANOS = 3_000_000_000L;
    private static final int MAX_SECONDS = 60;
    // frames that have been captured but not written to disk yet, each one holds a full size image in memory
    private static final int MAX_PENDING_FRAMES = 60;
    private static final int MAX_GIF_FRAMERATE = 50;
    // how far from the middle of the area a character that walked out is still drawn, far enough to leave any picture
    private static final double FOLLOW_DISTANCE = 96;

    @Nullable
    private static Session session = null;
    private static boolean saving = false;

    private static final class Session {
        private final RenderScreen screen;
        private final AreaRenderable area;
        private final ClientLevel level;
        private final AnimationFormat format;
        private final int framerate;
        private final int resolution;
        private final String framesFolderName = "sequence_frames/live_area-" + UUID.randomUUID();
        private final Path framesFolder = ExportPathSpec.exportRoot().resolve(framesFolderName);

        private final AreaEntityRefreshMode previousRefreshMode;
        private final boolean previousFreezeBlocks;

        private final ExecutorService writer = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
        private final List<CompletableFuture<@Nullable CropData>> frames = new ArrayList<>();
        // how many output frames each captured frame covers, above 1 when the game could not keep up
        private final List<Integer> repeats = new ArrayList<>();
        private final AtomicInteger pendingFrames = new AtomicInteger();

        // entities that have been in the area, these stay in the picture when they walk out of it
        private final Set<Integer> followedEntities = new HashSet<>();
        private final Set<Integer> framesWithEntitiesOutside = new HashSet<>();
        private boolean entityOutside = false;

        private long countdownEndNanos = System.nanoTime() + COUNTDOWN_NANOS;
        private long startNanos = -1;
        private long pausedAtNanos = -1;
        private int outputFrameCount = 0;

        private Session(RenderScreen screen, AreaRenderable area, ClientLevel level) {
            this.screen = screen;
            this.area = area;
            this.level = level;

            GlobalProperties globalProperties = GlobalProperties.get();
            this.format = globalProperties.animationFormat;
            this.framerate = format == AnimationFormat.GIF
                    ? Math.min(MAX_GIF_FRAMERATE, globalProperties.exportFramerate.get())
                    : globalProperties.exportFramerate.get();
            this.resolution = area.getExportResolution();

            AreaPropertyBundle properties = area.getProperties();
            this.previousRefreshMode = properties.entityRefreshMode;
            this.previousFreezeBlocks = properties.freezeBlocks.get();
        }
    }

    public static boolean isActive() {
        return session != null;
    }

    @Nullable
    public static AreaRenderable getRecordedArea() {
        return session == null ? null : session.area;
    }

    /**
     * Adds back the characters that walked out of the recorded area, so they leave the picture gradually instead of
     * vanishing at the edge of the selection. The player is always included, which also covers walking in.
     *
     * @param inArea the entities that the area render would normally show
     */
    public static List<Entity> includeEntitiesLeavingArea(AreaRenderable area, List<Entity> inArea) {
        Session current = session;
        LocalPlayer player = Minecraft.getInstance().player;
        if (current == null || current.area != area || player == null) return inArea;

        AABB bounds = AABB.encapsulatingFullBlocks(area.mesh.bounds.getMinCorner(), area.mesh.bounds.getMaxCorner());
        Set<Entity> shown = new LinkedHashSet<>(inArea);
        inArea.forEach(entity -> current.followedEntities.add(entity.getId()));
        current.followedEntities.add(player.getId());

        current.entityOutside = false;
        for (int id : current.followedEntities) {
            Entity entity = current.level.getEntity(id);
            if (entity == null || entity.isRemoved() || entity.position().distanceTo(bounds.getCenter()) > FOLLOW_DISTANCE) continue;

            boolean outsideFootprint = entity.getX() < bounds.minX || entity.getX() > bounds.maxX
                    || entity.getZ() < bounds.minZ || entity.getZ() > bounds.maxZ;
            boolean added = shown.add(entity);
            if (outsideFootprint && (added || entity == player)) {
                current.entityOutside = true;
            }
        }

        return new ArrayList<>(shown);
    }

    public static void toggle() {
        if (session != null) {
            stop();
            return;
        }

        RenderScreen savedScreen = ScreenSchedulerAndSaver.getSavedScreen();
        if (savedScreen == null || !(savedScreen.renderable instanceof AreaRenderable)) {
            Translate.sendMessage("live_recording_no_area");
            return;
        }
        start(savedScreen);
    }

    /**
     * Starts a countdown, after which the area shown by {@code screen} gets recorded. The screen must be closed
     * (or about to be closed) so the player can move around.
     */
    public static boolean start(RenderScreen screen) {
        ClientLevel level = Minecraft.getInstance().level;
        if (session != null || level == null || !(screen.renderable instanceof AreaRenderable area)) return false;

        if (saving) {
            Translate.sendMessage("live_recording_still_saving");
            return false;
        }
        if (ShaderCheck.isUsingShaders()) {
            Translate.sendMessage("live_recording_no_shaders");
            return false;
        }
        if (area.mesh.world.getDelegate() != level) {
            Translate.sendMessage("live_recording_no_area");
            return false;
        }

        if (GlobalProperties.get().animationFormat == AnimationFormat.GIF) {
            GifskiDispatcher.createGifskiTemporaryPath();
        } else {
            if (FFmpegDispatcher.wasFFmpegDetected() && !FFmpegDispatcher.ffmpegAvailable()) {
                Translate.sendMessage("live_recording_no_ffmpeg");
                return false;
            }
            FFmpegDispatcher.detectFFmpeg();
        }

        session = new Session(screen, area, level);

        AreaPropertyBundle properties = area.getProperties();
        properties.entityRefreshMode = AreaEntityRefreshMode.REFRESHING_WITHIN_BOUNDS;
        properties.freezeBlocks.set(false);
        // blocks that changed while nothing was watching the area need to be picked up again
        area.mesh.scheduleRebuild(true);

        Translate.sendMessage("live_recording_countdown", WikiRendererKeybinds.KEYBIND_LIVE_RECORDING.getTranslatedKeyMessage());
        return true;
    }

    /**
     * Ends the current recording and saves it. Cancels it if nothing has been captured yet.
     */
    public static void stop() {
        Session current = session;
        if (current == null) return;
        session = null;

        AreaPropertyBundle properties = current.area.getProperties();
        properties.entityRefreshMode = current.previousRefreshMode;
        properties.freezeBlocks.set(current.previousFreezeBlocks);
        current.area.reloadEntities();

        if (current.frames.isEmpty()) {
            current.writer.shutdown();
            Translate.sendMessage("live_recording_cancelled");
            return;
        }

        saving = true;
        Translate.sendMessage("live_recording_saving", String.valueOf(current.outputFrameCount), current.format.extension);
        save(current);
    }

    /**
     * Called once per rendered frame, outside of any render pass.
     */
    public static void onFrame() {
        Session current = session;
        if (current == null) return;

        Minecraft client = Minecraft.getInstance();
        if (client.level != current.level || client.player == null || client.gui.screen() instanceof RenderScreen) {
            stop();
            return;
        }

        long now = System.nanoTime();
        if (client.isPaused()) {
            if (current.pausedAtNanos == -1) current.pausedAtNanos = now;
            return;
        }
        if (current.pausedAtNanos != -1) {
            long pausedFor = now - current.pausedAtNanos;
            current.countdownEndNanos += pausedFor;
            if (current.startNanos != -1) current.startNanos += pausedFor;
            current.pausedAtNanos = -1;
        }

        if (current.startNanos == -1) {
            boolean gif = current.format == AnimationFormat.GIF;
            boolean encoderChecked = gif ? GifskiDispatcher.isGifskiAvailable() : FFmpegDispatcher.wasFFmpegDetected();
            if (now >= current.countdownEndNanos && !gif && encoderChecked && !FFmpegDispatcher.ffmpegAvailable()) {
                Translate.sendMessage("live_recording_no_ffmpeg");
                stop();
                return;
            }
            if (now < current.countdownEndNanos || !encoderChecked || current.area.mesh.getMeshState().isBuildStage) {
                // draws and discards, which lets the mesh finish building before the first real frame
                draw(current).close();
                return;
            }
            current.startNanos = now;
            current.area.onAnimationStart();
        }

        int dueFrameCount = (int) ((now - current.startNanos) * current.framerate / 1_000_000_000L) + 1;
        int missing = dueFrameCount - current.outputFrameCount;
        if (missing <= 0 || current.pendingFrames.get() >= MAX_PENDING_FRAMES) return;

        missing = Math.min(missing, MAX_SECONDS * current.framerate - current.outputFrameCount);
        capture(current, missing);

        if (current.outputFrameCount >= MAX_SECONDS * current.framerate) {
            stop();
        }
    }

    private static GpuTexture draw(Session current) {
        ParticleDisplayCondition previousCondition = WikiRenderer.particleDisplayCondition;
        WikiRenderer.particleDisplayCondition = current.area.getParticleDisplayCondition();
        try {
            float tickDelta = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
            return RenderableDispatcher.drawIntoTexture(current.screen, current.area, tickDelta, current.screen.getTimeSinceCreationMs(), current.resolution);
        } finally {
            WikiRenderer.particleDisplayCondition = previousCondition;
        }
    }

    private static void capture(Session current, int repeatCount) {
        int index = current.frames.size();
        GpuTexture texture = draw(current);
        if (current.entityOutside) {
            current.framesWithEntitiesOutside.add(index);
        }
        // before the frame's own copy, so this one is done by the time all frames are
        current.area.trackBlockCrop(current.screen, 0, current.screen.getTimeSinceCreationMs(), current.resolution);

        current.pendingFrames.incrementAndGet();
        CompletableFuture<CropData> frame = RenderableDispatcher.copyTextureIntoImage(texture)
                .whenComplete((_, _) -> texture.close())
                .thenApplyAsync(image -> {
                    try (image) {
                        Files.createDirectories(current.framesFolder);
                        image.writeToFile(rawFrame(current, index));
                        return ImageCropper.getCropData(image);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }, current.writer)
                .whenComplete((_, _) -> current.pendingFrames.decrementAndGet());

        current.frames.add(frame);
        current.repeats.add(repeatCount);
        current.outputFrameCount += repeatCount;
    }

    private static Path rawFrame(Session current, int index) {
        return current.framesFolder.resolve("raw_" + index + ".png");
    }

    private static void save(Session current) {
        boolean crop = current.area.shouldCropForFFmpeg();

        CompletableFuture.allOf(current.frames.toArray(CompletableFuture[]::new))
                .thenComposeAsync(_ -> {
                    try {
                        writeSequence(current, crop ? combinedCrop(current) : null);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }

                    ExportPathSpec target = current.area.getExportPath()
                            .differentFileName(current.area.getCustomFileName());
                    if (current.format == AnimationFormat.GIF) {
                        return GifskiDispatcher.exportAnimation(target, current.framesFolder, current.framerate, null);
                    }
                    return FFmpegDispatcher.exportAnimation(target, current.framesFolder, current.format, current.framerate, null, encodingFilter(current), encodingArguments(current));
                }, current.writer)
                .whenComplete((file, error) -> Minecraft.getInstance().execute(() -> {
                    saving = false;
                    current.writer.shutdown();
                    report(file, error);
                }));
    }

    // mp4 can't encode odd dimensions
    @Nullable
    private static String encodingFilter(Session current) {
        return current.format == AnimationFormat.MP4 ? "pad=ceil(iw/2)*2:ceil(ih/2)*2" : null;
    }

    // lossy webp smears pixel art, particularly small particles
    private static List<String> encodingArguments(Session current) {
        return current.format == AnimationFormat.WEBP ? List.of("-lossless", "1") : List.of();
    }

    // one crop shared by all frames, so the picture does not jitter as things move
    // frames where something walked out of the area don't widen it, otherwise the picture would stretch to follow
    @Nullable
    private static CropData combinedCrop(Session current) {
        CropData blockCrop = current.area.getAnimationBlockCrop();
        if (blockCrop != null) return blockCrop;

        List<CropData> crops = IntStream.range(0, current.frames.size())
                .filter(i -> !current.framesWithEntitiesOutside.contains(i))
                .mapToObj(i -> current.frames.get(i).join())
                .filter(Objects::nonNull)
                .toList();
        if (crops.isEmpty()) {
            crops = current.frames.stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();
        }
        if (crops.isEmpty()) return null;

        return new CropData(
                crops.stream().mapToInt(CropData::minX).min().orElseThrow(),
                crops.stream().mapToInt(CropData::maxX).max().orElseThrow(),
                crops.stream().mapToInt(CropData::minY).min().orElseThrow(),
                crops.stream().mapToInt(CropData::maxY).max().orElseThrow()
        );
    }

    private static void writeSequence(Session current, @Nullable CropData crop) throws IOException {
        int sequenceIndex = 0;
        for (int i = 0; i < current.frames.size(); i++) {
            Path raw = rawFrame(current, i);
            Path first = current.framesFolder.resolve("seq_" + sequenceIndex++ + ".png");

            if (crop == null) {
                Files.move(raw, first, StandardCopyOption.REPLACE_EXISTING);
            } else {
                try (InputStream stream = Files.newInputStream(raw);
                     NativeImage cropped = ImageCropper.cropTransparentAndCloseSource(NativeImage.read(stream), crop)) {
                    cropped.writeToFile(first);
                }
                Files.delete(raw);
            }

            for (int repeat = 1; repeat < current.repeats.get(i); repeat++) {
                Files.copy(first, current.framesFolder.resolve("seq_" + sequenceIndex++ + ".png"));
            }
        }
    }

    private static void report(@Nullable File file, @Nullable Throwable error) {
        if (file == null || error != null) {
            WikiRenderer.LOGGER.error("Failed to save live recording", error);
            Translate.sendMessage("live_recording_failed");
            return;
        }

        Component link = Component.literal(ExportPathSpec.exportRoot().relativize(file.toPath()).toString())
                .withStyle(style -> style
                        .withColor(ChatFormatting.WHITE)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.OpenFile(file)));
        Translate.sendMessage("live_recording_saved", link);
        Blaze3D.openPath(file.toPath().getParent());
    }

    /**
     * Text for the on-screen indicator, or null when there is nothing to show.
     */
    @Nullable
    public static Component getStatusText() {
        Session current = session;
        if (current == null) {
            return saving ? Translate.gui("hud.live_recording.saving") : null;
        }

        Component key = WikiRendererKeybinds.KEYBIND_LIVE_RECORDING.getTranslatedKeyMessage();
        if (current.startNanos == -1) {
            long secondsLeft = Math.max(0, (current.countdownEndNanos - System.nanoTime() + 999_999_999L) / 1_000_000_000L);
            return Translate.gui("hud.live_recording.countdown", String.valueOf(secondsLeft));
        }

        String seconds = String.valueOf(current.outputFrameCount / current.framerate);
        return Translate.gui("hud.live_recording.recording", seconds, String.valueOf(MAX_SECONDS), key);
    }
}
