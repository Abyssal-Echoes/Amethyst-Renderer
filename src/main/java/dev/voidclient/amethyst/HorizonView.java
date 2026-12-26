package dev.voidclient.amethyst;

import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Camera and light calculations for distant terrain. */
final class HorizonView {
    /**
     * The depth of distant terrain one block away. Normal terrain uses reverse-Z with a 0.05 near plane, so
     * this keeps the distant mesh behind it. A 32-bit float still separates distant surfaces at this scale.
     */
    static final float DEPTH_SCALE = 1.0e-12F;

    private final Matrix4f clip = new Matrix4f();
    private final Vector4f[] planes = {new Vector4f(), new Vector4f(), new Vector4f(), new Vector4f()};

    /**
     * Keeps the x, y and w rows of the projection used for normal terrain and removes its far plane. View
     * bobbing and camera tilts are part of that projection, so all four values in the z row must be replaced.
     */
    static Matrix4f projection(Matrix4fc level) {
        return new Matrix4f(level).m02(0.0F).m12(0.0F).m22(0.0F).m32(DEPTH_SCALE);
    }

    /** Where the haze of clear weather would become solid near the camera, as a part of the distance drawn. */
    static final float CLEAR_HAZE = 0.5F;

    /** Whether the weather is clear: 1 with the game's usual fog, about half in rain, and 0 in the fog of a biome. */
    static float clearness(FogData fog) {
        float t = Math.clamp((fog.environmentalEnd - 512.0F) / 512.0F, 0.0F, 1.0F);
        return t * t * (3.0F - 2.0F * t);
    }

    /** Moves the game's fog toward another range. In between, every distance has a mix of both fogs' strengths. */
    static void blendFog(FogData fog, float start, float end, float amount) {
        if (amount <= 0.0F || !(start < end) || !(fog.environmentalStart < fog.environmentalEnd)) {
            return;
        }
        float before = 1.0F / (fog.environmentalEnd - fog.environmentalStart), after = 1.0F / (end - start);
        float slope = before + (after - before) * amount;
        float offset = fog.environmentalStart * before * (1.0F - amount) + start * after * amount;
        fog.environmentalStart = offset / slope;
        fog.environmentalEnd = (1.0F + offset) / slope;
    }

    /**
     * Returns the start and end of the distant fog, in blocks. The game's normal fog is solid after 1024 blocks.
     * This matches it at the render distance, then thickens more slowly. It is never thicker than the game's fog,
     * and the thicker the game's fog already is at the render distance, the more of the distance it hides.
     */
    static float[] fog(FogData fog, float near, float far) {
        float start = fog.environmentalStart;
        float end = fog.environmentalEnd;
        float from = Math.max(near, start);
        if (!(start < end) || from >= far || from >= end) {
            return new float[] {start, end};
        }
        float value = (from - start) / (end - start);
        float limit = 0.5F + 0.5F * value;
        if ((far - start) / (end - start) <= limit) {
            return new float[] {start, end};
        }
        float length = (far - from) / (limit - value);
        float stretchedStart = from - value * length;
        return new float[] {stretchedStart, stretchedStart + length};
    }

    /**
     * Prepares the four side planes in camera-relative coordinates. They meet at the eye, so they also
     * reject everything behind it. The game's own frustum stops at the normal far plane.
     */
    void set(Matrix4fc projection, Matrix4fc rotation) {
        projection.mul(rotation, clip);
        for (int i = 0; i < planes.length; i++) {
            int row = i >> 1;
            float sign = (i & 1) == 0 ? 1.0F : -1.0F;
            planes[i].set(clip.get(0, 3) + sign * clip.get(0, row), clip.get(1, 3) + sign * clip.get(1, row),
                clip.get(2, 3) + sign * clip.get(2, row), clip.get(3, 3) + sign * clip.get(3, row));
        }
    }

    /** Whether all of a box is in view, so that nothing in it needs a check of its own. */
    boolean holds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (var plane : planes) {
            double x = plane.x >= 0 ? minX : maxX;
            double y = plane.y >= 0 ? minY : maxY;
            double z = plane.z >= 0 ? minZ : maxZ;
            if (plane.x * x + plane.y * y + plane.z * z + plane.w < 0) return false;
        }
        return true;
    }

    boolean isVisible(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (var plane : planes) {
            double x = plane.x >= 0 ? maxX : minX;
            double y = plane.y >= 0 ? maxY : minY;
            double z = plane.z >= 0 ? maxZ : minZ;
            if (plane.x * x + plane.y * y + plane.z * z + plane.w < 0) {
                return false;
            }
        }
        return true;
    }

    /** Matches {@code lightmap.fsh} for a surface with full sky light and no block light. */
    static Vector4f skyLight(LightmapRenderState light) {
        var color = new Vector3f(light.nightVisionColor).mul(light.nightVisionEffectIntensity)
            .max(light.ambientColor);
        color.add(light.skyLightColor.x() * light.skyFactor, light.skyLightColor.y() * light.skyFactor,
            light.skyLightColor.z() * light.skyFactor);
        float boss = light.bossOverlayWorldDarkening;
        color.mul(1.0F - 0.3F * boss, 1.0F - 0.4F * boss, 1.0F - 0.4F * boss);
        color.sub(light.darknessEffectScale, light.darknessEffectScale, light.darknessEffectScale);
        color.max(new Vector3f()).min(new Vector3f(1.0F));
        float brightest = Math.max(color.x, Math.max(color.y, color.z));
        if (brightest > 0.0F) {
            float inverted = 1.0F - brightest;
            float scaled = 1.0F - inverted * inverted * inverted * inverted;
            color.mul(1.0F + light.brightness * (scaled / brightest - 1.0F));
        }
        return new Vector4f(color, 1.0F);
    }
}
