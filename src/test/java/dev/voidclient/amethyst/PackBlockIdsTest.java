package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class PackBlockIdsTest {
    @Test
    void pixelsAreArgbWithTheLowByteInRed() {
        // The terrain shader reads red as the low byte, green as the high byte and blue as the marker.
        for (int id : new int[] {8, 255, 256, 10008, 65535}) {
            int pixel = PackBlockIds.pixelFor(id);
            assertEquals(0xff, pixel >>> 24, "alpha");
            assertEquals(id & 0xff, pixel >> 16 & 0xff, "red");
            assertEquals(id >> 8 & 0xff, pixel >> 8 & 0xff, "green");
            assertEquals(0xff, pixel & 0xff, "blue");
        }
    }

    @Test
    void areasCoverTheImageAndItsPadding() {
        // A 16 pixel sprite whose padded corner is at 480,1504 with 16 pixels of padding: its image is at 496,1520.
        int[] area = PackBlockIds.area(480, 1504, 496 / 2048F, 1520 / 2048F, 512 / 2048F, 1536 / 2048F, 2048, 2048);
        Assertions.assertArrayEquals(new int[] {480, 1504, 528, 1552}, area);
        // Without padding the area is just the image.
        area = PackBlockIds.area(32, 64, 32 / 256F, 64 / 256F, 48 / 256F, 80 / 256F, 256, 256);
        Assertions.assertArrayEquals(new int[] {32, 64, 48, 80}, area);
    }

    @Test
    void spritesFindTheirBlocks() {
        var ids = PackBlockIds.parse("block.8=minecraft:water minecraft:flowing_water\nblock.31=oak_leaves wheat\n"
            + "block.10=minecraft:grass_block:snowy=true potatoes");
        assertEquals(8, PackBlockIds.idFor("block/water_still", ids));
        assertEquals(8, PackBlockIds.idFor("block/water_flow", ids));
        assertEquals(31, PackBlockIds.idFor("block/oak_leaves", ids));
        assertEquals(31, PackBlockIds.idFor("block/wheat_stage7", ids));
        assertEquals(10, PackBlockIds.idFor("block/grass_block_top", ids));
        assertEquals(10, PackBlockIds.idFor("block/potatoes_stage3", ids));
        assertEquals(-1, PackBlockIds.idFor("block/stone", ids));
    }

    @Test
    void statesWithTheirOwnTextureHaveTheirOwnNumber() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        String text = "block.17=minecraft:cave_vines:berries=false\nblock.178=cave_vines:berries=true\n"
            + "block.170=furnace:lit=true\nblock.3=tall_grass:half=upper\nblock.4=tall_grass:half=lower\n"
            + "block.171=campfire:lit=true:signal_fire=false campfire:lit=true\nblock.8=water";
        var ids = PackBlockIds.parse(text);
        var rules = PackBlockIds.rules(text);
        var vines = states(Blocks.CAVE_VINES);
        assertEquals(17, PackBlockIds.idFor("block/cave_vines", with(vines, "berries", "false"), rules, ids));
        assertEquals(178, PackBlockIds.idFor("block/cave_vines_lit", with(vines, "berries", "true"), rules, ids));
        var furnaces = states(Blocks.FURNACE);
        assertEquals(170, PackBlockIds.idFor("block/furnace_front_on", with(furnaces, "lit", "true"), rules, ids));
        // Shared by both: the usual, unlit furnace decides, and the pack gives that one no number.
        assertEquals(-1, PackBlockIds.idFor("block/furnace_side", furnaces, rules, ids));
        var grass = states(Blocks.TALL_GRASS);
        assertEquals(3, PackBlockIds.idFor("block/tall_grass_top", with(grass, "half", "upper"), rules, ids));
        assertEquals(4, PackBlockIds.idFor("block/tall_grass_bottom", with(grass, "half", "lower"), rules, ids));
        // No block has this texture's name; its states tell.
        assertEquals(171, PackBlockIds.idFor("block/campfire_log_lit", with(states(Blocks.CAMPFIRE), "lit", "true"),
            rules, ids));
        assertEquals(8, PackBlockIds.idFor("block/water_still", List.of(), rules, ids));
        // Dirt has no number here, though a numbered block shows its texture too.
        var dirt = new ArrayList<>(furnaces);
        dirt.addAll(states(Blocks.DIRT));
        assertEquals(-1, PackBlockIds.idFor("block/dirt", dirt, rules, ids));
    }

    private static List<BlockState> states(Block block) {
        return block.getStateDefinition().getPossibleStates();
    }

    private static List<BlockState> with(List<BlockState> states, String property, String value) {
        var rule = new PackBlockIds.Rule("", Map.of(property, value), 0);
        return states.stream().filter(rule::matches).toList();
    }
}
