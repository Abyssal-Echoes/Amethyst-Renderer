package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;

class HorseMarkingsTest {
    @Test
    void knownCoplanarOverlaysAreNotRealTranslucentSurfaces() {
        assertTrue(EntityDraws.horseMarking("textures/entity/horse/horse_markings_whitedots.png"));
        assertTrue(EntityDraws.horseMarking("textures/entity/horse/horse_markings_blackdots_baby.png"));
        assertFalse(EntityDraws.horseMarking("textures/entity/horse/horse_black.png"));
        assertFalse(EntityDraws.horseMarking("textures/block/ice.png"));
        assertFalse(EntityDraws.horseMarking("atlas/blocks.png"));
        assertFalse(EntityDraws.horseMarking(null));
    }
    @Test
    void markingUsesTheSameLayoutAsTheKnownEntityPipeline() {
        var opaque = GamePipelines.of(EntityDraws.Kind.OPAQUE);
        var translucent = GamePipelines.of(EntityDraws.Kind.TRANSLUCENT);
        var marking = GamePipelines.of(EntityDraws.Kind.COPLANAR_MARKING);
        org.junit.jupiter.api.Assertions.assertEquals(GamePipelines.vertexFormats(opaque),
            GamePipelines.vertexFormats(translucent));
        org.junit.jupiter.api.Assertions.assertEquals(GamePipelines.vertexFormats(translucent),
            GamePipelines.vertexFormats(marking));
        org.junit.jupiter.api.Assertions.assertEquals(GamePipelines.name(translucent), GamePipelines.name(marking));
    }

    @Test
    void onlyCompiledWorldMarkingPassReplacesVanilla() {
        assertTrue(EntityDraws.deferVanillaDraw(EntityDraws.Kind.COPLANAR_MARKING, false, true));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.COPLANAR_MARKING, false, false));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.COPLANAR_MARKING, true, true));
    }
}
