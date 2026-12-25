package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class PackUniformsTest {
    @Test void cameraVisionDefaultsAndBlindnessMatchIris() {
        var buffer = ByteBuffer.allocate(12);
        PackUniforms.writeVision(buffer, null, null, 0.25f);
        assertEquals(12, buffer.position());
        assertEquals(0f, buffer.getFloat(0));
        assertEquals(0f, buffer.getFloat(4));
        assertEquals(0f, buffer.getFloat(8));
        assertEquals(1f, PackUniforms.blindnessScale(-1, true));
        assertEquals(1f, PackUniforms.blindnessScale(200, false));
        assertEquals(.5f, PackUniforms.blindnessScale(10, false));
        assertEquals(0f, PackUniforms.blindnessScale(0, false));
    }

    @Test void onlySkipLightningScanIfNoPackSourceCanReferenceIt() {
        assertTrue(ShaderPack.mayUseLightning("uniform vec4 lightningBoltPosition;"));
        assertTrue(ShaderPack.mayUseLightning("#define JOIN(x,y) x ## y"));
        assertTrue(ShaderPack.mayUseLightning("uniform.float.flash=lightningBoltPosition.w"));
        assertFalse(ShaderPack.mayUseLightning("uniform float rainStrength;"));
        assertFalse(ShaderPack.mayUseLightning(null));
    }
    @Test
    void animationClockStartsOnFirstDrawAndRestartsWhenReactivatingAPack() {
        var uniforms = new PackUniforms();
        long now = 123_456_789_000_000_000L;
        assertEquals(0.0F, uniforms.beginFrame(now));
        assertEquals(0.0F, uniforms.frameTimeCounter());
        assertEquals(0.008F, uniforms.beginFrame(now + 8_000_000L), 1e-7F);
        assertEquals(0.008F, uniforms.frameTimeCounter(), 1e-7F);
        uniforms.beginFrame(now + 3_600_000_000_000L);
        assertEquals(0.0F, uniforms.frameTimeCounter());
        uniforms.beginFrame(now + 3_601_000_000_000L);
        assertEquals(1.0F, uniforms.frameTimeCounter());
        uniforms.resetHistory();
        assertEquals(0.0F, uniforms.beginFrame(now + 4_000_000_000_000L));
        assertEquals(0.0F, uniforms.frameTimeCounter());
    }

    @Test
    void eyeLightUsesBlockThenSkyAndFollowsTheConfiguredHalfLife() {
        var buffer = ByteBuffer.allocate(16);
        PackUniforms.writeEyeBrightness(buffer, 2, 15, 41, 214);
        assertEquals(32, buffer.getInt(0));
        assertEquals(240, buffer.getInt(4));
        assertEquals(41, buffer.getInt(8));
        assertEquals(214, buffer.getInt(12));
        assertEquals(0.5F, PackUniforms.brightnessBlend(0.3F, 3), 1e-6F);
        assertEquals(1, PackUniforms.brightnessBlend(0.01F, 0));
    }

    @Test
    void weatherSeedsAtFirstDrawThenUsesSeparateDefaultWettingAndDryingRates() {
        var uniforms = new PackUniforms();
        var world = new Object();
        assertEquals(0.0F, weather(uniforms, world, 0.0F, 0.0F));
        assertEquals(0.5F, weather(uniforms, world, 1.0F, 60.0F), 1e-6F);
        assertEquals(0.25F, weather(uniforms, world, 0.0F, 20.0F), 1e-6F);
    }

    @Test
    void weatherHalfLivesComeFromIndependentPackDirectives() {
        var uniforms = new PackUniforms();
        uniforms.readWeatherSettings("""
            const float drynessHalflife = 5.0;
            const float wetnessHalflife = 3.0e1f;
            // const float drynessHalflife = 15.0;
            /*
            const float wetnessHalflife = 100.0;
            */
            """);
        var world = new Object();
        weather(uniforms, world, 0.0F, 0.0F);
        assertEquals(0.5F, weather(uniforms, world, 1.0F, 3.0F), 1e-6F);
        assertEquals(0.25F, weather(uniforms, world, 0.0F, 0.5F), 1e-6F);
    }

    @Test
    void aNewWorldOrReactivatedPackDoesNotInheritWeather() {
        var uniforms = new PackUniforms();
        var oldWorld = new Object();
        var newWorld = new Object();
        assertEquals(1.0F, weather(uniforms, oldWorld, 1.0F, 0.0F));
        assertEquals(0.0F, weather(uniforms, newWorld, 0.0F, 0.0F));
        uniforms.resetHistory();
        assertEquals(0.7F, weather(uniforms, newWorld, 0.7F, 0.0F));
    }

    @Test
    void wetnessDependsOnElapsedTimeNotTheNumberOfFrames() {
        var uniforms = new PackUniforms();
        uniforms.readWeatherSettings("const float wetnessHalflife = 10.0;");
        var world = new Object();
        weather(uniforms, world, 0.0F, 0.0F);
        float wetness = 0.0F;
        for (int i = 0; i < 120; i++) {
            wetness = weather(uniforms, world, 1.0F, 1.0F / 120.0F);
        }
        assertEquals(0.5F, wetness, 1e-6F);
    }

    private static float weather(PackUniforms uniforms, Object world, float rain, float delta) {
        var out = ByteBuffer.allocate(8);
        uniforms.writeWeather(out, world, rain, delta);
        assertEquals(8, out.position());
        assertEquals(rain, out.getFloat(0));
        return out.getFloat(4);
    }

    @Test
    void skyAnglesWrapAtSunrise() {
        assertEquals(0, PackUniforms.skyAngle(-90));
        assertEquals(0.25F, PackUniforms.skyAngle(0));
        assertEquals(0.5F, PackUniforms.skyAngle(90));
        assertEquals(0, PackUniforms.skyAngle(270));
    }

    @Test
    void shadowViewFollowsTheCelestialLightEvenAtExtremeTilts() {
        var uniforms = new PackUniforms();
        for (float tilt : new float[]{-90, -35, 0, 25, 90}) {
            uniforms.sunPathRotation = tilt;
            for (float angle : new float[]{-89, 0, 25, 90, 180, 270}) {
                uniforms.lightMatrices(angle, -1248.5, 65, 305.25);
                var light = uniforms.shadowView.transform(PackUniforms.celestialPosition(angle, tilt));
                assertEquals(0, light.x, 0.0001F);
                assertEquals(0, light.y, 0.0001F);
                assertEquals(100, light.z, 0.0001F);
                assertTrue(uniforms.shadowProjection.isFinite());
            }
        }
    }
}
