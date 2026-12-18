package com.example.memecloud;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Camera;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;

/** Meme Cloud (NeoForge 1.21.1): a cloud above your head that plays a random GIF from GIPHY. */
@Mod(value = "memecloud", dist = Dist.CLIENT)
public class MemeCloudMod {
    private static final Logger LOG = LoggerFactory.getLogger("memecloud");

    private static final long REFRESH_MS = 20_000;
    private static final int MAX_FRAMES = 120;
    private static final int MAX_DIM = 512;

    private static final float CLOUD_W = 1.6f, CLOUD_H = 1.2f;
    private static final float MEME_MAX_W = 1.05f, MEME_MAX_H = 0.62f;
    private static final float MEME_CENTER_Y = 0.72f;

    private static final ResourceLocation CLOUD_ID = ResourceLocation.fromNamespaceAndPath("memecloud", "cloud");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(8)).build();

    private static String apiKey = "", tag = "meme funny", rating = "pg";

    private static KeyMapping newMemeKey;
    private static boolean cloudReady = false, warnedNoKey = false;

    private record Anim(int w, int h, int[][] frames, int[] delaysMs) {}

    private static volatile boolean loading = false;
    private static volatile Anim pending = null;
    private static long lastFetch = -REFRESH_MS;

    private static Anim anim = null;
    private static DynamicTexture memeTex = null;
    private static ResourceLocation memeId = null;
    private static int frameIdx = 0;
    private static long nextFrameAt = 0;
    private static int counter = 0;

    public MemeCloudMod(IEventBus modBus) {
        loadConfig();
        newMemeKey = new KeyMapping("key.memecloud.new", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_M, "category.memecloud");
        modBus.addListener((RegisterKeyMappingsEvent e) -> e.register(newMemeKey));
        NeoForge.EVENT_BUS.addListener((ClientTickEvent.Post e) -> tick(Minecraft.getInstance()));
        NeoForge.EVENT_BUS.addListener((RenderLevelStageEvent e) -> {
            if (e.getStage() != RenderLevelStageEvent.Stage.AFTER_ENTITIES) return;
            Minecraft mc = Minecraft.getInstance();
            Player p = mc.player;
            if (p == null || mc.level == null || !cloudReady) return;
            render(e.getPoseStack(), mc.renderBuffers().bufferSource(), e.getCamera(), p,
                    e.getPartialTick().getGameTimeDeltaPartialTick(false), mc.level.getGameTime());
        });
    }

    // ---------------------------------------------------------------- config

    private static void loadConfig() {
        Path file = FMLPaths.CONFIGDIR.get().resolve("memecloud.properties");
        Properties props = new Properties();
        try {
            if (Files.exists(file)) {
                try (InputStream in = Files.newInputStream(file)) { props.load(in); }
            } else {
                props.setProperty("api_key", "");
                props.setProperty("tag", tag);
                props.setProperty("rating", rating);
                try (OutputStream out = Files.newOutputStream(file)) {
                    props.store(out, "Meme Cloud - get a free key at https://developers.giphy.com/ ; rating: g, pg, pg-13 or r");
                }
            }
        } catch (IOException e) {
            LOG.warn("Could not read/write config: {}", e.toString());
        }
        apiKey = props.getProperty("api_key", "").trim();
        tag = props.getProperty("tag", tag).trim();
        rating = props.getProperty("rating", rating).trim();
    }

    // ------------------------------------------------------------------ tick

    private static void tick(Minecraft mc) {
        if (mc.player == null) return;
        if (!cloudReady) { registerCloudTexture(mc); cloudReady = true; }

        if (apiKey.isEmpty()) {
            if (!warnedNoKey) {
                warnedNoKey = true;
                mc.player.displayClientMessage(Component.literal("[Meme Cloud] Add your free GIPHY API key to "
                        + "config/memecloud.properties and restart."), false);
            }
            return;
        }

        Anim next = pending;
        if (next != null) {
            pending = null;
            ResourceLocation old = memeId;
            DynamicTexture tex = new DynamicTexture(next.w(), next.h(), true);
            ResourceLocation id = ResourceLocation.fromNamespaceAndPath("memecloud", "gif_" + (counter++));
            mc.getTextureManager().register(id, tex);
            if (old != null) mc.getTextureManager().release(old);
            anim = next; memeTex = tex; memeId = id;
            frameIdx = 0;
            uploadFrame();
            nextFrameAt = System.currentTimeMillis() + anim.delaysMs()[0];
        }

        long now = System.currentTimeMillis();
        if (anim != null && anim.frames().length > 1 && now >= nextFrameAt) {
            frameIdx = (frameIdx + 1) % anim.frames().length;
            uploadFrame();
            nextFrameAt = now + anim.delaysMs()[frameIdx];
        }

        boolean manual = false;
        while (newMemeKey.consumeClick()) manual = true;
        if (!loading && (manual || now - lastFetch > REFRESH_MS)) fetchGif();
    }

    private static void uploadFrame() {
        NativeImage ni = memeTex.getPixels();
        if (ni == null) return;
        int w = anim.w(), h = anim.h();
        int[] f = anim.frames()[frameIdx];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int argb = f[y * w + x];
                int abgr = (argb & 0xFF00FF00) | ((argb >> 16) & 0xFF) | ((argb & 0xFF) << 16);
                ni.setPixelRGBA(x, y, abgr);
            }
        }
        memeTex.upload();
    }

    // ----------------------------------------------------------------- GIPHY

    private static void fetchGif() {
        loading = true;
        lastFetch = System.currentTimeMillis();
        CompletableFuture.runAsync(() -> {
            try {
                for (int attempt = 0; attempt < 4; attempt++) {
                    try {
                        String url = "https://api.giphy.com/v1/gifs/random"
                                + "?api_key=" + enc(apiKey) + "&tag=" + enc(tag) + "&rating=" + enc(rating);
                        String json = HTTP.send(req(url), HttpResponse.BodyHandlers.ofString()).body();
                        JsonObject data = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("data");
                        String gifUrl = data.getAsJsonObject("images").getAsJsonObject("fixed_height")
                                .get("url").getAsString();
                        byte[] bytes = HTTP.send(req(gifUrl), HttpResponse.BodyHandlers.ofByteArray()).body();
                        if (bytes.length > 8_000_000) continue;
                        Anim a = decodeGif(bytes);
                        if (a != null) { pending = a; return; }
                    } catch (Exception e) {
                        LOG.warn("GIPHY fetch attempt failed: {}", e.toString());
                    }
                }
            } finally {
                loading = false;
            }
        });
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    private static HttpRequest req(String url) {
        return HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "MemeCloudMod/1.0")
                .timeout(Duration.ofSeconds(15)).GET().build();
    }

    private static Anim decodeGif(byte[] bytes) throws IOException {
        ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(in, false);
            int n = Math.min(reader.getNumImages(true), MAX_FRAMES);
            if (n <= 0) return null;

            int W, H;
            try {
                IIOMetadataNode sm = (IIOMetadataNode) reader.getStreamMetadata()
                        .getAsTree("javax_imageio_gif_stream_1.0");
                Element lsd = (Element) sm.getElementsByTagName("LogicalScreenDescriptor").item(0);
                W = Integer.parseInt(lsd.getAttribute("logicalScreenWidth"));
                H = Integer.parseInt(lsd.getAttribute("logicalScreenHeight"));
            } catch (Exception e) {
                BufferedImage first = reader.read(0);
                W = first.getWidth(); H = first.getHeight();
            }
            if (W <= 0 || H <= 0 || W > MAX_DIM || H > MAX_DIM) return null;

            BufferedImage canvas = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
            BufferedImage saved = null;
            String prevDisp = "none";
            int px = 0, py = 0, pw = 0, ph = 0;
            int[][] frames = new int[n][];
            int[] delays = new int[n];

            for (int i = 0; i < n; i++) {
                BufferedImage fr = reader.read(i);
                IIOMetadataNode root = (IIOMetadataNode) reader.getImageMetadata(i)
                        .getAsTree("javax_imageio_gif_image_1.0");
                Element desc = (Element) root.getElementsByTagName("ImageDescriptor").item(0);
                int left = Integer.parseInt(desc.getAttribute("imageLeftPosition"));
                int top = Integer.parseInt(desc.getAttribute("imageTopPosition"));
                String disp = "none";
                int delayMs = 100;
                if (root.getElementsByTagName("GraphicControlExtension").getLength() > 0) {
                    Element gce = (Element) root.getElementsByTagName("GraphicControlExtension").item(0);
                    disp = gce.getAttribute("disposalMethod");
                    delayMs = Integer.parseInt(gce.getAttribute("delayTime")) * 10;
                }
                if (delayMs <= 10) delayMs = 100;
                delays[i] = Math.max(delayMs, 40);

                Graphics2D g = canvas.createGraphics();
                if (prevDisp.equals("restoreToBackgroundColor")) {
                    g.setComposite(AlphaComposite.Clear);
                    g.fillRect(px, py, pw, ph);
                } else if (prevDisp.equals("restoreToPrevious") && saved != null) {
                    g.setComposite(AlphaComposite.Src);
                    g.drawImage(saved, 0, 0, null);
                }
                g.setComposite(AlphaComposite.SrcOver);
                if (disp.equals("restoreToPrevious")) {
                    saved = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
                    Graphics2D sg = saved.createGraphics();
                    sg.setComposite(AlphaComposite.Src);
                    sg.drawImage(canvas, 0, 0, null);
                    sg.dispose();
                }
                g.drawImage(fr, left, top, null);
                g.dispose();

                frames[i] = canvas.getRGB(0, 0, W, H, null, 0, W);
                prevDisp = disp; px = left; py = top; pw = fr.getWidth(); ph = fr.getHeight();
            }
            return new Anim(W, H, frames, delays);
        } finally {
            reader.dispose();
        }
    }

    // ------------------------------------------------------------- rendering

    private static void registerCloudTexture(Minecraft mc) {
        final int W = 128, H = 96;
        float[][] blobs = {
                {30, 40, 26}, {55, 28, 28}, {82, 30, 28}, {100, 44, 22},
                {64, 48, 30}, {45, 52, 22}, {85, 54, 22},
                {40, 78, 7}, {24, 88, 4}
        };
        NativeImage img = new NativeImage(NativeImage.Format.RGBA, W, H, true);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                float cov = 0;
                for (float[] b : blobs) {
                    float d = (float) Math.hypot(x - b[0], y - b[1]);
                    cov = Math.max(cov, Math.max(0f, Math.min(1f, (b[2] - d) / 2.5f)));
                }
                img.setPixelRGBA(x, y, ((int) (cov * 255) << 24) | 0x00FFFFFF);
            }
        }
        mc.getTextureManager().register(CLOUD_ID, new DynamicTexture(img));
    }

    private static void render(PoseStack ps, MultiBufferSource.BufferSource buf, Camera camera,
                               Player p, float delta, long time) {
        Vec3 cam = camera.getPosition();
        Vec3 pos = p.getPosition(delta);
        float bob = (float) Math.sin((time + delta) * 0.1) * 0.06f;

        ps.pushPose();
        ps.translate(pos.x - cam.x, pos.y - cam.y + p.getBbHeight() + 0.35 + bob, pos.z - cam.z);
        ps.mulPose(camera.rotation());   // billboard toward the camera
        PoseStack.Pose pose = ps.last();

        quad(buf, pose, CLOUD_ID, -CLOUD_W / 2, 0, CLOUD_W / 2, CLOUD_H, 0f);

        if (memeId != null && anim != null) {
            float s = Math.min(MEME_MAX_W / anim.w(), MEME_MAX_H / anim.h());
            float hw = anim.w() * s / 2, hh = anim.h() * s / 2;
            quad(buf, pose, memeId, -hw, MEME_CENTER_Y - hh, hw, MEME_CENTER_Y + hh, 0.02f);
        }
        ps.popPose();
    }

    private static void quad(MultiBufferSource.BufferSource buf, PoseStack.Pose pose, ResourceLocation tex,
                             float x0, float y0, float x1, float y1, float z) {
        RenderType rt = RenderType.entityTranslucent(tex);
        VertexConsumer b = buf.getBuffer(rt);
        v(b, pose, x0, y0, z, 1, 1);
        v(b, pose, x0, y1, z, 1, 0);
        v(b, pose, x1, y1, z, 0, 0);
        v(b, pose, x1, y0, z, 0, 1);
        buf.endBatch(rt);
    }

    private static void v(VertexConsumer b, PoseStack.Pose pose, float x, float y, float z, float u, float vv) {
        b.addVertex(pose, x, y, z).setColor(255, 255, 255, 255).setUv(u, vv)
                .setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT)
                .setNormal(pose, 0f, 1f, 0f);
    }
}
