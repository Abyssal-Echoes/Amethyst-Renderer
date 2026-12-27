package dev.voidclient.amethyst;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector4f;

/**
 * Fills the frame uniform block that translated shader pack programs read, in the order
 * {@link PackTranslator#UNIFORMS} declares it.
 */
final class PackUniforms {
    static final int SIZE = 2048;
    private static final float NEAR = 0.05F;
    // Ignore comments and accept ordinary GLSL float literals in expanded shader sources.
    private static final Pattern WEATHER_HALF_LIFE = Pattern.compile(
        "(?s:/\\*.*?\\*/)|//[^\\r\\n]*|(?m:^\\h*const\\h+float\\h+(wetnessHalflife|drynessHalflife)\\h*=\\h*"
            + "(\\+?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?)[fF]?\\h*;)");
    /** The near plane of the distant terrain's projection, in blocks. */
    static final float DH_NEAR = 16.0F;
    /** The part of the distant terrain's reach reported to packs as dhRenderDistance, where their fog ends. */
    static final float DH_FOG_FRACTION = 0.85F;
    /** This frame's distant terrain projection, as packs see it. */
    final Matrix4f dhProjection = new Matrix4f();
    /** This frame's projection as packs see it. */
    final Matrix4f gbufferProjection = new Matrix4f();
    private final Matrix4f previousDhProjection = new Matrix4f();

    private final Matrix4f previousView = new Matrix4f();
    private final Matrix4f previousProjection = new Matrix4f();
    private final Vector3f previousCamera = new Vector3f();
    private long firstFrameNanos;
    private long lastFrameNanos;
    private boolean clockStarted;
    private int frame;
    boolean usesLightning = true;

    void resetHistory() {
        clockStarted = false;
        frame = 0;
        smoothSky = smoothBlock = -1;
        wetness = Float.NaN;
        weatherWorld.clear();
    }

    // Measure animation time from the first rendered frame, excluding pack compilation and warm-cache time.
    // Subtract in nanoseconds before converting to float so long system uptimes cannot quantize animation.
    float beginFrame(long now) {
        if (!clockStarted) {
            firstFrameNanos = lastFrameNanos = now;
            clockStarted = true;
        }
        float delta = (now - lastFrameNanos) / 1.0e9F;
        lastFrameNanos = now;
        if (now - firstFrameNanos >= 3_600_000_000_000L) firstFrameNanos = now;
        return delta;
    }

    float frameTimeCounter() {
        return (lastFrameNanos - firstFrameNanos) / 1.0e9F;
    }
    private float smoothSky = -1;
    private float smoothBlock = -1;
    // Pack settings use tenths of a second. A cached pack must not keep an old ClientLevel alive.
    private float wetnessHalflife = 600.0F;
    private float drynessHalflife = 200.0F;
    private float wetness = Float.NaN;
    private WeakReference<Object> weatherWorld = new WeakReference<>(null);
    /** The light's view and projection of the last frame, shared with the shadow map so the two agree. */
    final Matrix4f shadowView = new Matrix4f();
    final Matrix4f shadowProjection = new Matrix4f();
    float shadowDistance = 160.0F;
    /** Whether the camera was under water in the last frame drawn with a pack. */
    static boolean underWater;
    /** The End flash's intensity last frame. */
    private float previousEndFlash;
    int shadowResolution = 1024;
    float sunPathRotation;
    float eyeBrightnessHalflife = 10.0F;
    /** The pack's item.properties and block.properties numbers by name, for heldItemId. */
    Map<String, Integer> itemIds = Map.of();
    Map<String, Integer> blockIds = Map.of();

    private final double[] previousCameraExact = new double[3];

    void write(ByteBuffer out, CameraRenderState camera, Matrix4fc levelProjection, int width, int height) {
        int blockStart = out.position();
        if (frame == 0) {
            previousCameraExact[0] = camera.pos.x;
            previousCameraExact[1] = camera.pos.y;
            previousCameraExact[2] = camera.pos.z;
        }
        var minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        float far = minecraft.options.getEffectiveRenderDistance() * 16.0F;
        var view = new Matrix4f(camera.viewRotationMatrix);
        // Packs expect an OpenGL projection, with depth from -1 at the near plane to 1 at the far plane.
        float m11 = levelProjection.m11();
        float fov = 2.0F * (float) Math.atan(1.0 / Math.abs(m11));
        // The depth range reaches past normal terrain, like Minecraft's own projection does, and far enough for
        // distant terrain, so packs do not mistake it for sky.
        int reach = HorizonRenderer.reach();
        float depthFar = Math.max(Math.max(camera.depthFar, far * 4.0F), Math.max(reach * 1.5F, 8192.0F));
        var projection = new Matrix4f().perspective(fov, (float) width / height, NEAR, depthFar);
        if (m11 < 0) {
            projection.m11(-projection.m11());
        }
        // Amethyst's distant terrain stands in for Distant Horizons, with its own projection reaching all of it.
        // It dithers out from 91% of its reach (HorizonPipeline.FADE). Packs fog toward dhRenderDistance and often
        // reach full fog only there (Complementary 95% at it), so it is reported inside where the dither starts;
        // reported at the full reach, the dither showed as speckled patches on the horizon.
        int dhDistance = Math.round(reach * DH_FOG_FRACTION);
        float dhFar = Math.max(reach * 2.0F, 512.0F);
        var dhProjection = new Matrix4f().perspective(fov, (float) width / height, DH_NEAR, dhFar);
        if (m11 < 0) {
            dhProjection.m11(-dhProjection.m11());
        }
        this.dhProjection.set(dhProjection);
        gbufferProjection.set(projection);
        float frameTime = beginFrame(System.nanoTime());
        long time = level == null ? 6000 : level.getOverworldClockTime();
        // Use the same interpolated environment as Minecraft's sky, including dimension overrides.
        var probe = minecraft.gameRenderer.mainCamera().attributeProbe();
        float partial = camera.cameraEntityPartialTicks;
        float sunDegrees = level == null ? 0 : probe.getValue(EnvironmentAttributes.SUN_ANGLE, partial);
        float moonDegrees = level == null ? 180 : probe.getValue(EnvironmentAttributes.MOON_ANGLE, partial);
        float sunAngle = skyAngle(sunDegrees);
        boolean day = sunAngle < 0.5F;
        var sun = view.transform(celestialPosition(sunDegrees, sunPathRotation));
        var moon = view.transform(celestialPosition(moonDegrees, sunPathRotation));
        var up = view.transform(new Vector4f(0, 100, 0, 0));
        var cameraPosition = new Vector3f((float) camera.pos.x, (float) camera.pos.y, (float) camera.pos.z);
        lightMatrices(day ? sunDegrees : moonDegrees, camera.pos.x, camera.pos.y, camera.pos.z);

        int sky = 15;
        int block = 0;
        var player = minecraft.player;
        var observer = minecraft.getCameraEntity();
        if (level != null && observer != null) {
            var pos = BlockPos.containing(observer.getEyePosition());
            sky = level.getBrightness(LightLayer.SKY, pos);
            block = level.getBrightness(LightLayer.BLOCK, pos);
        }
        float blend = brightnessBlend(frameTime, eyeBrightnessHalflife);
        smoothSky = smoothSky < 0 ? sky * 16 : smoothSky + (sky * 16 - smoothSky) * blend;
        smoothBlock = smoothBlock < 0 ? block * 16 : smoothBlock + (block * 16 - smoothBlock) * blend;

        matrix(out, view);
        matrix(out, new Matrix4f(view).invert());
        matrix(out, projection);
        matrix(out, new Matrix4f(projection).invert());
        matrix(out, frame == 0 ? view : previousView);
        matrix(out, frame == 0 ? projection : previousProjection);
        matrix(out, shadowView);
        matrix(out, new Matrix4f(shadowView).invert());
        matrix(out, shadowProjection);
        matrix(out, new Matrix4f(shadowProjection).invert());
        matrix(out, new Matrix4f(levelProjection).invert());
        matrix(out, dhProjection);
        matrix(out, new Matrix4f(dhProjection).invert());
        matrix(out, frame == 0 ? dhProjection : previousDhProjection);
        vec3(out, cameraPosition.x, cameraPosition.y, cameraPosition.z);
        var previous = frame == 0 ? cameraPosition : previousCamera;
        vec3(out, previous.x, previous.y, previous.z);
        vec3(out, sun.x, sun.y, sun.z);
        vec3(out, moon.x, moon.y, moon.z);
        var light = day ? sun : moon;
        vec3(out, light.x, light.y, light.z);
        vec3(out, up.x, up.y, up.z);
        var fog = camera.fogData;
        vec3(out, fog == null ? 0.7F : fog.color.x, fog == null ? 0.8F : fog.color.y, fog == null ? 1.0F : fog.color.z);
        if (level == null) {
            vec3(out, 0, 0, 0);
        } else {
            var skyColor = probe.getValue(EnvironmentAttributes.SKY_COLOR, partial);
            vec3(out, skyColor.x(), skyColor.y(), skyColor.z());
        }
        writeEyeBrightness(out, block, sky, smoothBlock, smoothSky);
        out.putFloat(width).putFloat(height).putFloat((float) width / height).putFloat(NEAR).putFloat(far);
        out.putFloat(frameTimeCounter()).putFloat(frameTime);
        out.putFloat(sunAngle).putFloat(day ? sunAngle : skyAngle(moonDegrees));
        float rain = level == null ? 0 : level.getRainLevel(1.0F);
        writeWeather(out, level, rain, frameTime);
        out.putFloat((float) camera.pos.y).putFloat(0.5F);
        out.putFloat(minecraft.options.gamma().get().floatValue());
        writeVision(out, observer instanceof LivingEntity living ? living : null, player, partial);
        out.putFloat(fog == null ? far * 0.8F : fog.renderDistanceStart).putFloat(fog == null ? far : fog.renderDistanceEnd)
            .putFloat(0.0F);
        out.putInt(frame % 720720).putInt((int) (((time % 24000) + 24000) % 24000)).putInt((int) (time / 24000))
            .putInt(level == null ? 0 : (int) ((time / 24000 % 8 + 8) % 8));
        underWater = camera.fogType == FogType.WATER;
        out.putInt(camera.fogType == FogType.WATER ? 1 : camera.fogType == FogType.LAVA ? 2
            : camera.fogType == FogType.POWDER_SNOW ? 3 : 0);
        out.putInt(minecraft.gui != null && minecraft.gui.hud.isHidden() ? 1 : 0);
        var main = player == null ? ItemStack.EMPTY
            : player.getItemInHand(InteractionHand.MAIN_HAND);
        var off = player == null ? ItemStack.EMPTY
            : player.getItemInHand(InteractionHand.OFF_HAND);
        out.putInt(heldId(main)).putInt(heldLight(main)).putInt(heldId(off)).putInt(heldLight(off));
        out.putFloat(DH_NEAR).putFloat(dhFar).putInt(dhDistance);
        // Iris's own uniforms, in the order PackTranslator declares them; each vec3 starts on 16 bytes.
        align(out, blockStart);
        var eye = player == null || minecraft.options.getCameraType().isFirstPerson() ? cameraPosition
            : new Vector3f((float) player.getEyePosition().x, (float) player.getEyePosition().y,
                (float) player.getEyePosition().z);
        vec3(out, eye.x, eye.y, eye.z);
        vec3(out, cameraPosition.x - eye.x, cameraPosition.y - eye.y, cameraPosition.z - eye.z);
        positionParts(out, camera.pos.x, camera.pos.y, camera.pos.z);
        positionParts(out, previousCameraExact[0], previousCameraExact[1], previousCameraExact[2]);
        // lightningBoltPosition: a bolt's position from the camera and 1, or all 0 with no bolt, as Iris gives it.
        var bolt = !usesLightning || level == null ? null : lightningBolt(level);
        if (bolt != null) {
            var position = bolt.getPosition(minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(true));
            out.putFloat((float) (position.x - camera.pos.x)).putFloat((float) (position.y - camera.pos.y))
                .putFloat((float) (position.z - camera.pos.z)).putFloat(1.0F);
        } else {
            out.putFloat(0).putFloat(0).putFloat(0).putFloat(0);
        }
        float cloudHeight = 192.0F;
        try {
            cloudHeight = minecraft.gameRenderer.mainCamera().attributeProbe()
                .getValue(EnvironmentAttributes.CLOUD_HEIGHT, 1.0F);
        } catch (RuntimeException ignored) {
            // No level yet.
        }
        var dimension = level == null ? null : level.dimensionType();
        out.putFloat(cloudHeight);
        out.putInt(dimension == null ? -64 : dimension.minY()).putInt(dimension == null ? 384 : dimension.height())
            .putInt(dimension == null ? 384 : dimension.logicalHeight());
        out.putFloat(dimension == null ? 0.0F : dimension.ambientLight());
        out.putInt(minecraft.options.mainHand().get() == HumanoidArm.RIGHT ? 1 : 0);
        out.putInt(player != null && player.isSpectator() ? 1 : 0);
        if (player != null) {
            float maxHealth = Math.max(player.getMaxHealth(), 1.0F);
            out.putFloat(player.getHealth() / maxHealth).putFloat(maxHealth);
            out.putFloat(player.getFoodData().getFoodLevel() / 20.0F).putFloat(20.0F);
            float maxAir = Math.max(player.getMaxAirSupply(), 1);
            out.putFloat(Math.max(player.getAirSupply(), 0) / maxAir).putFloat(maxAir);
        } else {
            out.putFloat(-1).putFloat(-1).putFloat(-1).putFloat(-1).putFloat(-1).putFloat(-1);
        }
        out.putFloat(level == null ? 0.0F : level.getThunderLevel(1.0F));
        out.putInt(dimension != null && dimension.hasCeiling() ? 1 : 0);
        out.putInt(dimension == null || dimension.hasSkyLight() ? 1 : 0);
        // The End's sky flashes: where the flash is, in view space like sunPosition, and how bright it is now and
        // was last frame.
        align(out, blockStart);
        float flash = 0.0F;
        var flashView = new Vector3f();
        var flashState = level == null ? null : level.endFlashState();
        if (flashState != null) {
            flash = flashState.getIntensity(minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false));
            var flashWorld = new Quaternionf()
                .rotationY((float) Math.toRadians(180.0F - flashState.getYAngle()))
                .rotateX((float) Math.toRadians(-90.0F - flashState.getXAngle()))
                .transform(new Vector3f(0.0F, 100.0F, 0.0F));
            new Matrix4f(view).transformDirection(flashWorld, flashView);
        }
        out.putFloat(flashView.x).putFloat(flashView.y).putFloat(flashView.z).putFloat(flash).putFloat(previousEndFlash);
        var biome = level == null || player == null ? PackBiome.NONE : PackBiome.at(level, player.blockPosition());
        out.putInt(biome.id()).putInt(biome.category()).putInt(biome.precipitation()).putFloat(biome.temperature())
            .putFloat(biome.rainfall());
        previousEndFlash = flash;
        previousCameraExact[0] = camera.pos.x;
        previousCameraExact[1] = camera.pos.y;
        previousCameraExact[2] = camera.pos.z;
        previousDhProjection.set(dhProjection);
        previousView.set(view);
        previousProjection.set(projection);
        previousCamera.set(cameraPosition);
        frame++;
    }

    /**
     * Points the light's view along the light, centered on the camera. The center moves in whole shadow-map
     * texels, so shadow edges do not crawl as the player walks.
     */
    void lightMatrices(float degrees, double x, double y, double z) {
        // Keep the map's axes tied to the sky even for a tilted sun path. A fixed world-up
        // lookAlong rolls the map as the sun moves, and is singular at a 90 degree tilt.
        var rotation = new Matrix4f().rotationX((float) (Math.PI * 0.5))
            .rotateZ((float) Math.toRadians(-degrees)).rotateX((float) Math.toRadians(sunPathRotation));
        double texel = 2.0 * shadowDistance / shadowResolution;
        double lightX = rotation.m00() * x + rotation.m10() * y + rotation.m20() * z;
        double lightY = rotation.m01() * x + rotation.m11() * y + rotation.m21() * z;
        float offsetX = (float) (lightX - Math.floor(lightX / texel) * texel);
        float offsetY = (float) (lightY - Math.floor(lightY / texel) * texel);
        shadowView.translation(offsetX, offsetY, 0.0F).mul(rotation);
        shadowProjection.setOrtho(-shadowDistance, shadowDistance, -shadowDistance, shadowDistance, -100.05F, 156.0F);
    }

    /** The pack's number for a held item, from item.properties, then block.properties for block items, or -1. */
    private int heldId(ItemStack stack) {
        if (stack.isEmpty()) {
            return 0;
        }
        String name = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
        Integer id = itemIds.get(name);
        if (id == null && itemIds.isEmpty()) {
            id = blockIds.get(name);
        }
        return id == null ? -1 : id;
    }

    /** The light a held block gives off, as Iris passes it in heldBlockLightValue. */
    private static int heldLight(ItemStack stack) {
        if (stack.getItem() instanceof BlockItem block) {
            return block.getBlock().defaultBlockState().getLightEmission();
        }
        return 0;
    }

    static float blindnessScale(int remainingTicks, boolean infinite) {
        return infinite ? 1f : Math.clamp(remainingTicks / 20f, 0f, 1f);
    }

    /** Iris uses the camera entity, not necessarily the local player. The three
     * scalars have different expiration curves; a boolean makes the sky pop. */
    static void writeVision(ByteBuffer out, LivingEntity observer, LocalPlayer player, float partialTick) {
        float night = 0, blind = 0, dark = 0;
        if (observer != null) {
            if (observer.hasEffect(MobEffects.NIGHT_VISION)) {
                night = Math.clamp(GameRenderer.nightVisionScale(observer, partialTick), 0f, 1f);
            }
            var blindness = observer.getEffect(MobEffects.BLINDNESS);
            if (blindness != null) blind = blindnessScale(blindness.getDuration(), blindness.isInfiniteDuration());
            var darkness = observer.getEffect(MobEffects.DARKNESS);
            if (darkness != null) dark = darkness.getBlendFactor(observer, partialTick);
        }
        if (night <= 0f && player != null && player.hasEffect(MobEffects.CONDUIT_POWER)) {
            night = Math.clamp(player.getWaterVision(), 0f, 1f);
        }
        out.putFloat(night).putFloat(blind).putFloat(dark);
    }

    /** The first lightning bolt in the level, as Iris picks one, or null. */
    private static Entity lightningBolt(ClientLevel level) {
        for (var entity : level.entitiesForRendering()) {
            if (entity instanceof LightningBolt) {
                return entity;
            }
        }
        return null;
    }

    static float skyAngle(float degrees) {
        float turns = (degrees + 90.0F) / 360.0F;
        return turns - (float) Math.floor(turns);
    }

    static Vector4f celestialPosition(float degrees, float tilt) {
        return new Vector4f(0, 100, 0, 0).rotateZ((float) Math.toRadians(degrees))
            .rotateX((float) Math.toRadians(-tilt));
    }

    void readWeatherSettings(String source) {
        if (!source.contains("wetnessHalflife") && !source.contains("drynessHalflife")) {
            return;
        }
        var settings = WEATHER_HALF_LIFE.matcher(source);
        while (settings.find()) {
            String name = settings.group(1);
            if (name == null) {
                continue;
            }
            float halfLife = Float.parseFloat(settings.group(2));
            if (!Float.isFinite(halfLife)) {
                continue;
            }
            if (name.equals("wetnessHalflife")) {
                wetnessHalflife = halfLife;
            } else {
                drynessHalflife = halfLife;
            }
        }
    }

    /** The world is an identity token; no weather history carries over to another level. */
    void writeWeather(ByteBuffer out, Object world, float rain, float frameTime) {
        if (!weatherWorld.refersTo(world)) {
            weatherWorld = new WeakReference<>(world);
            wetness = Float.NaN;
        }
        if (world == null || Float.isNaN(wetness)) {
            wetness = rain;
        } else if (rain != wetness) {
            float halfLife = rain > wetness ? wetnessHalflife : drynessHalflife;
            wetness += (rain - wetness) * brightnessBlend(frameTime, halfLife);
        }
        out.putFloat(rain).putFloat(wetness);
    }

    static float brightnessBlend(float seconds, float halfLife) {
        // Shader pack half-lives are measured in tenths of a second.
        return halfLife <= 0 ? 1 : (float) -Math.expm1(-Math.log(2) * seconds * 10 / halfLife);
    }

    static void writeEyeBrightness(ByteBuffer out, int block, int sky, float smoothBlock, float smoothSky) {
        // Both ivec2s use the lightmap's X (block), Y (sky) order.
        out.putInt(block * 16).putInt(sky * 16);
        out.putInt(Math.round(smoothBlock)).putInt(Math.round(smoothSky));
    }

    private static void matrix(ByteBuffer out, Matrix4fc matrix) {
        matrix.get(out.position(), out);
        out.position(out.position() + 64);
    }

    /** Moves to the next 16-byte boundary from the block's start, as std140 places a vec3 or vec4. */
    private static void align(ByteBuffer out, int start) {
        while ((out.position() - start) % 16 != 0) {
            out.put((byte) 0);
        }
    }

    /** A position as Iris's whole-block ivec3 and the vec3 remainder, which keep precision far from 0. */
    private static void positionParts(ByteBuffer out, double x, double y, double z) {
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        int iz = (int) Math.floor(z);
        out.putInt(ix).putInt(iy).putInt(iz).putInt(0);
        vec3(out, (float) (x - ix), (float) (y - iy), (float) (z - iz));
    }

    private static void vec3(ByteBuffer out, float x, float y, float z) {
        out.putFloat(x).putFloat(y).putFloat(z).putFloat(0);
    }
}
