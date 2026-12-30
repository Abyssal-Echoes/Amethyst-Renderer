package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class OitEntitiesTest {
    @Test
    void onlyReplayKnownTranslucentMaterialsWithAWorkingPackPass() {
        var ready = Set.of(EntityDraws.Kind.TRANSLUCENT, EntityDraws.Kind.BEACON_TRANSLUCENT);
        assertTrue(EntityDraws.replacesOit(EntityDraws.kind("pipeline/entity_translucent"), ready));
        assertTrue(EntityDraws.replacesOit(EntityDraws.kind("pipeline/item_translucent"), ready));
        assertTrue(EntityDraws.replacesOit(EntityDraws.kind("pipeline/beacon_beam_translucent"), ready));
        assertFalse(EntityDraws.replacesOit(EntityDraws.kind("pipeline/entity_translucent"), Set.of()));
        assertFalse(EntityDraws.replacesOit(EntityDraws.kind("pipeline/item_cutout"), ready));
        assertFalse(EntityDraws.replacesOit(EntityDraws.kind("pipeline/unknown_mod_overlay"), ready));
    }
}
