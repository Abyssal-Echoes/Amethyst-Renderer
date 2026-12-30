package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.InputConstants;
import dev.voidclient.amethyst.GraphicsProfiles.Setting;
import dev.voidclient.amethyst.mixin.OptionInstanceAccessor;
import dev.voidclient.amethyst.mixin.VideoSettingsScreenAccessor;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntUnaryOperator;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;
import org.slf4j.LoggerFactory;

/**
 * Each frame records controls in menu coordinates. The HUD scale remains unchanged.
 */
public final class AmethystSettingsScreen extends Screen {
    // Palette, shared with the logo and the Modrinth images.
    static final int SCRIM = 0xB00A0612;
    static final int PANEL = 0xFB14121E;
    static final int PANEL_EDGE = 0xFF403553;
    static final int SIDEBAR = 0xFF191624;
    static final int CARD = 0xFF242034;
    static final int CARD_HOVER = 0xFF342C49;
    static final int CONTROL = 0xFF453A5C;
    static final int CONTROL_HOVER = 0xFF5C497D;
    static final int ACCENT = 0xFFC192FF;
    static final int ACCENT_LIGHT = 0xFFDABFFF;
    static final int ACCENT_DEEP = 0xFF7042AD;
    static final int TEXT = 0xFFFAF8FF;
    static final int MUTED = 0xFFD2CBDF;
    static final int DIM = 0xFFB4A9C6;
    static final int GOOD = 0xFF6EE7B7;
    static final int WARN = 0xFFFBBF6A;
    /** Rows of the legacy menu let the world show through. */
    private static final int LEGACY_ROW = 0xA0080610;
    private static final int LEGACY_HOVER = 0xD0201830;
    private static final int LEGACY_HEIGHT = 18;
    private static final int LEGACY_GAP = 4;

    /** The logo as pixels. H edge highlight, T top, E front edge, L and l left faces, R and r right faces, S sparkle. */
    private static final String[] LOGO = {
        "......HHH......",
        "....HHTTTHH....",
        "..HHTTTSTTTHH..",
        "LHTTTTSSSTTTTHR",
        "LLLTTTTSTTTTRRR",
        "LLLLLTTTTTRRRRR",
        "LLLLLLLERRRRRRR",
        "LlLLLLLErRRRRRR",
        "LLlLLLLERrRRRRR",
        "LLLlLLLERRrRRRR",
        "LLLLlLLERRRrRRR",
        "LLLLLlLERRRRrRR",
        "..LLLLLERRRRR..",
        "....LLLERRR....",
        "......LER......",
    };

    private enum Page {
        GENERAL("General"), QUALITY("Quality"), TERRAIN("Terrain"), GENERATION("Generation"),
        UPSCALING("Upscaling"), PERFORMANCE("Performance"), SHADERS("Shader packs"),
        PROFILES("Profiles"),
        ABOUT("About");

        final String label;

        Page(String label) {
            this.label = label;
        }
    }

    private enum Scope {
        DEFAULTS("All worlds"), WORLD("This world"), DIMENSION("Dimension");

        final String label;

        Scope(String label) {
            this.label = label;
        }
    }

    /** Something that reacts to the mouse, recorded while drawing. */
    private interface Control {
        void press(double x, double y);

        default void drag(double x, double y) {}

        default void release() {}

        default boolean isSlider() { return false; }

        /** Returns whether the wheel changed something. */
        default boolean scroll(int direction) {
            return false;
        }
    }

    private record Hit(int x0, int y0, int x1, int y1, boolean clipped, Control control) {
        boolean contains(double x, double y) {
            return x >= x0 && y >= y0 && x < x1 && y < y1;
        }
    }

    private final Screen parent;
    private final String samplingAtOpen;
    private final List<Hit> hits = new ArrayList<>();
    private final List<Hit> drawing = new ArrayList<>();
    private Page page = Page.GENERAL;
    private Scope scope;
    private Control dragged;
    /** Where the page scrolls to, and where it is on the way there. */
    private int scroll;
    private float scrolled;
    private int view;
    /** The plain list look, read once a frame. */
    private boolean legacy;
    /** While search draws the pages, only rows that match are drawn. */
    private boolean filtering;
    /** Counts the rows search found. */
    private int matched;
    private int contentHeight;
    private int clipX0;
    private int clipY0;
    private int clipX1;
    private int clipY1;
    private int mouseX;
    private final Map<String, Float> toggleMotion = new HashMap<>();
    private long lastFrame;
    private float frameSeconds;
    /** A profile that was clicked once to forget, and when, so a second click confirms. */
    private String forgetting;
    private long forgettingSince;
    private int mouseY;
    private MenuLayout layout;
    private int focus = -1, firstContent, focusCount;
    private int helpX, helpY;
    private long hoverStart;
    private String query = "";
    private String[] searchTerms = {};
    private boolean searching;
    private boolean inContent;
    private String controlName = "";
    private final List<String> descriptions = new ArrayList<>();

    /** Opens the screen on a page by its name, such as {@code SHADERS}, for development screenshots. */
    static AmethystSettingsScreen onPage(Screen parent, String name) {
        var screen = new AmethystSettingsScreen(parent);
        if (name.equalsIgnoreCase("PACKOPTIONS")) {
            // The selected pack's own options.
            screen.page = Page.SHADERS;
            screen.optionsOnOpen = true;
            return screen;
        }
        if (name.startsWith("FIND:")) {
            screen.setQuery(name.substring(5));
            return screen;
        }
        screen.page = Page.valueOf(name.toUpperCase(Locale.ROOT));
        return screen;
    }

    public AmethystSettingsScreen(Screen parent) {
        super(Component.literal("Amethyst Renderer"));
        this.parent = parent;
        this.samplingAtOpen = TerrainSampling.mode();
        var options = Minecraft.getInstance().options;
        this.mipmapsAtOpen = options.mipmapLevels().get();
        this.anisotropyAtOpen = options.maxAnisotropyBit().get();
        this.filteringAtOpen = options.textureFiltering().get();
    }

    private final int mipmapsAtOpen;
    private final int anisotropyAtOpen;
    private final Object filteringAtOpen;

    /** With {@code -Damethyst.vanillaVideoSettings=true}, Video Settings opens the game's own screen again. */
    public static boolean vanillaVideoSettings() {
        return Boolean.getBoolean("amethyst.vanillaVideoSettings");
    }

    @Override
    protected void init() {
        if (scope == null) {
            scope = Scope.DEFAULTS;
        }
    }

    @Override
    public void onClose() {
        leaveTo(parent);
    }

    private void leaveTo(Screen next) {
        // What the game's own video screen does when it closes: the fullscreen mode, saving, and new textures
        // when mipmaps or filtering changed.
        var options = minecraft.options;
        minecraft.getWindow().changeFullscreenVideoMode();
        options.save();
        boolean textures = options.mipmapLevels().get() != mipmapsAtOpen
            || options.maxAnisotropyBit().get() != anisotropyAtOpen || options.textureFiltering().get() != filteringAtOpen;
        // A new sampling mode takes effect when the terrain shaders are compiled again.
        if (!samplingAtOpen.equals(TerrainSampling.mode()) && TerrainBatches.isVulkan()) {
            minecraft.reloadResourcePacks();
        } else if (textures) {
            minecraft.updateMaxMipLevel(options.mipmapLevels().get());
            minecraft.delayTextureReload();
        }
        minecraft.gui.setScreen(next);
    }

    // ---------------------------------------------------------------------------------------------------------
    // Drawing

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(graphics, mouseX, mouseY, partialTick);
        if (GraphicsProfiles.legacyMenu()) {
            graphics.fill(0, 0, width, height, 0x50000000);
        } else {
            graphics.fillGradient(0, 0, width, height, SCRIM, 0xC0140A24);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        layout = MenuLayout.fit(width, height, minecraft.getWindow().getGuiScale());
        this.mouseX = (int) Math.floor(mouseX / layout.zoom());
        this.mouseY = (int) Math.floor(mouseY / layout.zoom());
        long now = System.nanoTime();
        frameSeconds = lastFrame == 0 ? 0.0F : Math.min(0.1F, (now - lastFrame) * 1.0e-9F);
        lastFrame = now;
        drawing.clear();
        descriptions.clear();
        graphics.pose().pushMatrix().scale(layout.zoom());
        try {
            drawPanel(graphics);
        } finally {
            graphics.pose().popMatrix();
        }
        hits.clear();
        hits.addAll(drawing);
    }

    private void drawPanel(GuiGraphicsExtractor graphics) {
        int x0 = layout.left(), y0 = layout.top(), x1 = layout.right(), y1 = layout.bottom();
        int divider = x0 + layout.sidebar();
        legacy = GraphicsProfiles.legacyMenu();
        if (legacy) {
            clipX0 = divider + 4;
            clipY0 = y0 + 26;
            clipX1 = x1;
            clipY1 = y1 - 25;
            drawSearch(graphics, x0, y0, x1 - 90);
            button(graphics, x1 - 86, y0, x1, y0 + 22, "Modern menu", false,
                (mx, my) -> GraphicsProfiles.legacyMenu(false));
            drawLegacySidebar(graphics, x0, clipY0, divider, y1);
        } else {
            drawModernFrame(graphics, x0, y0, x1, y1, divider);
        }
        int startOfContent = drawing.size();
        scroll = Math.clamp(scroll, 0, maxScroll());
        scrolled += (scroll - scrolled) * Math.min(1.0F, frameSeconds * 20.0F);
        if (Math.abs(scroll - scrolled) < 0.5F) scrolled = scroll;
        view = Math.round(scrolled);
        graphics.enableScissor(clipX0, clipY0, clipX1, clipY1);
        int start = clipY0 + (legacy ? 0 : 8) - view;
        hoveredHelp = null;
        int left = clipX0 + (legacy ? 0 : 9), right = clipX1 - (legacy ? 0 : 12);
        controlName = page.label;
        inContent = true;
        int end = !query.isBlank() ? drawResults(graphics, left, start, right) : switch (page) {
            case GENERAL -> drawGeneral(graphics, left, start, right);
            case QUALITY -> drawQuality(graphics, left, start, right);
            case TERRAIN -> drawTerrain(graphics, left, start, right);
            case GENERATION -> drawGeneration(graphics, left, start, right);
            case UPSCALING -> drawUpscaling(graphics, left, start, right);
            case PERFORMANCE -> drawPerformance(graphics, left, start, right);
            case SHADERS -> drawShaders(graphics, left, start, right);
            case PROFILES -> drawProfiles(graphics, left, start, right);
            case ABOUT -> drawAbout(graphics, left, start, right);
        };
        inContent = false;
        graphics.disableScissor();
        contentHeight = end + view - clipY0 + 4;
        scroll = Math.min(scroll, maxScroll());
        drawFooter(graphics, divider, clipY1, x1, y1);
        firstContent = startOfContent;
        focusCount = drawing.size();
        if (maxScroll() > 0) drawScrollbar(graphics);
        if (focus >= focusCount) focus = -1;
        if (focus >= 0) {
            var hit = drawing.get(focus);
            if (hit.clipped) graphics.enableScissor(clipX0, clipY0, clipX1, clipY1);
            graphics.outline(hit.x0 - 1, hit.y0 - 1, hit.x1 - hit.x0 + 2, hit.y1 - hit.y0 + 2, 0xFFFFFFFF);
            if (hit.clipped) graphics.disableScissor();
        }
        if (helpX != mouseX || helpY != mouseY) {
            helpX = mouseX;
            helpY = mouseY;
            hoverStart = lastFrame;
        }
        if (lastFrame - hoverStart > 450_000_000L && focus < 0 && dragged == null && !searching) drawHelp(graphics);
    }

    private void drawModernFrame(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, int divider) {
        rounded(graphics, x0 - 1, y0 - 1, x1 + 1, y1 + 1, PANEL_EDGE);
        rounded(graphics, x0, y0, x1, y1, PANEL);
        graphics.fillGradient(x0, y0, x1, y0 + 34, 0xFF271E38, 0xFF211A30);
        graphics.fill(x0, y0 + 34, x1, y0 + 35, PANEL_EDGE);

        clipX0 = divider + 1;
        clipY0 = y0 + 35;
        clipX1 = x1;
        clipY1 = y1 - 29;
        drawHeader(graphics, x0, y0, x1);
        drawSidebar(graphics, x0, clipY0, divider, y1);
    }

    private void toTop() {
        scroll = 0;
        scrolled = 0.0F;
    }

    private int maxScroll() {
        return Math.max(0, contentHeight - (clipY1 - clipY0));
    }

    private void drawScrollbar(GuiGraphicsExtractor g) {
        int length = clipY1 - clipY0 - 8;
        int thumb = Math.max(18, length * (clipY1 - clipY0) / contentHeight);
        int travel = Math.max(1, length - thumb);
        int top = clipY0 + 4 + travel * Math.min(view, maxScroll()) / maxScroll();
        // The legacy menu's rows and buttons share one right edge, so its bar goes in the margin past it.
        int x = legacy ? clipX1 + 1 : clipX1 - 7;
        int end = legacy ? x + 4 : clipX1;
        boolean hover = inside(x - (legacy ? 1 : 3), clipY0, end, clipY1, !legacy);
        rounded(g, x, clipY0 + 4, x + 3, clipY1 - 4, PANEL_EDGE);
        rounded(g, x, top, x + 3, top + thumb, hover ? TEXT : ACCENT);
        hit(x - (legacy ? 1 : 3), clipY0, end, clipY1, !legacy, new Control() {
            private double handle;
            public void press(double mx, double my) {
                handle = my >= top && my < top + thumb ? my - top : thumb * 0.5;
                drag(mx, my);
            }
            public void drag(double mx, double my) {
                scroll = Math.clamp(Math.round((my - clipY0 - 4 - handle) * maxScroll() / travel), 0, maxScroll());
                scrolled = scroll;
            }
        });
    }

    private void drawHeader(GuiGraphicsExtractor g, int x0, int y, int x1) {
        CrystalIcon.draw(g, x0 + 6, y + 4, 26);
        var title = Component.literal("Amethyst").withStyle(ChatFormatting.BOLD);
        g.text(font, title, x0 + 38, y + 13, TEXT, false);
        if (x1 - x0 >= 400) g.text(font, "Renderer", x0 + 42 + font.width(title), y + 13, ACCENT_LIGHT, false);
        int right = x1 - 9;
        int searchX = Math.max(x0 + (x1 - x0 >= 400 ? 153 : 101), right - 6 - Math.min(216, (x1 - x0) * 2 / 5));
        int searchEnd = right;
        drawSearch(g, searchX, y + 6, searchEnd);
    }

    private void drawSearch(GuiGraphicsExtractor g, int searchX, int top, int searchEnd) {
        int y = top - 6;
        rounded(g, searchX, y + 6, searchEnd, y + 28, searching ? ACCENT : CONTROL);
        rounded(g, searchX + 1, y + 7, searchEnd - 1, y + 27, SIDEBAR);
        icon(g, searchX + 7, y + 12, 9, searching ? ACCENT_LIGHT : MUTED);
        boolean empty = query.isEmpty();
        int tx = searchX + 21;
        int tw = searchEnd - tx - (empty ? 5 : 20);
        String shown = empty && !searching ? (tw > 100 ? "Search settings" : "Search") : query;
        if (font.width(shown) > tw - 3) shown = font.plainSubstrByWidth(shown, tw - 3, true);
        g.text(font, shown, tx, y + 13, empty ? MUTED : TEXT, false);
        if (empty && !searching && tw > 122) {
            g.text(font, "Ctrl F", searchEnd - 38, y + 13, DIM, false);
        }
        if (searching && lastFrame / 500_000_000L % 2 == 0) {
            int cursor = tx + font.width(shown) + 1;
            g.fill(cursor, y + 11, cursor + 1, y + 22, ACCENT_LIGHT);
        }
        controlName = "Search settings " + query;
        hit(searchX, y + 6, searchEnd, y + 28, false, (mx, my) -> beginSearch());
        if (!empty) {
            g.text(font, "x", searchEnd - 13, y + 13, TEXT, false);
            controlName = "Clear search";
            hit(searchEnd - 19, y + 6, searchEnd, y + 28, false, (mx, my) -> clearSearch());
        }
    }

    /** The legacy menu's pages: plain names in one dark column. */
    private void drawLegacySidebar(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1) {
        g.fill(x0, y0, x1, y1, LEGACY_ROW);
        CrystalIcon.draw(g, x0 + 4, y0 + 3, 18);
        g.text(font, font.plainSubstrByWidth("Amethyst", x1 - x0 - 28), x0 + 26, y0 + 4, TEXT, false);
        g.text(font, font.plainSubstrByWidth(version(), x1 - x0 - 28), x0 + 26, y0 + 14, MUTED, false);
        int y = y0 + 27;
        var pages = Page.values();
        int spacing = Math.clamp((y1 - y - 4) / (pages.length + 1), 12, 18);
        for (var entry : pages) {
            boolean selected = entry == page && query.isBlank();
            boolean hover = inside(x0, y, x1, y + spacing, false);
            if (selected || hover) g.fill(x0, y, x1, y + spacing, selected ? LEGACY_HOVER : LEGACY_ROW);
            if (selected) g.fill(x1 - 2, y, x1, y + spacing, ACCENT);
            g.text(font, entry.label, x0 + 8, y + (spacing - 8) / 2, selected || hover ? TEXT : ACCENT_LIGHT, false);
            controlName = entry.label + " settings";
            hit(x0, y, x1, y + spacing, false, (mx, my) -> openPage(entry));
            y += spacing;
        }
        int top = y1 - spacing - 2;
        boolean hover = inside(x0, top, x1, top + spacing, false);
        String own = "Minecraft's menu >";
        g.text(font, font.width(own) > x1 - x0 - 12 ? "Minecraft >" : own, x0 + 8, top + (spacing - 8) / 2,
            hover ? TEXT : MUTED, false);
        controlName = "Open Minecraft's video settings";
        hit(x0, top, x1, top + spacing, false, (mx, my) -> openVanilla());
    }

    /** Minecraft's own Video Settings, which has a button back to this screen. */
    private void openVanilla() {
        leaveTo(new VideoSettingsScreen(parent, minecraft, minecraft.options));
    }

    // Nine-pixel symbols are independent of the selected language and resource pack font.
    private static final int[][] ICONS = {
        {511,257,257,257,257,511,16,124,0},
        {0,254,170,325,511,170,84,40,16},
        {0,32,80,82,141,277,273,511,0},
        {16,56,124,16,84,186,273,186,84},
        {455,257,325,0,16,0,325,257,455},
        {124,130,257,261,265,273,257,130,0},
        {16,84,16,56,511,56,16,84,16},
        {0,224,288,287,257,257,257,511,0},
        {124,130,273,257,305,273,273,130,124},
        {120,132,258,258,258,132,122,4,2}
    };

    private static void icon(GuiGraphicsExtractor g, int x, int y, int index, int color) {
        int[] bits = ICONS[index];
        for (int row = 0; row < bits.length; row++) {
            int line = bits[row];
            while (line != 0) {
                int from = Integer.numberOfTrailingZeros(line);
                int run = Integer.numberOfTrailingZeros(~(line >> from));
                g.fill(x + 9 - from - run, y + row, x + 9 - from, y + row + 1, color);
                line &= ~(((1 << run) - 1) << from);
            }
        }
    }

    private void drawSidebar(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1) {
        g.fill(x0, y0, x1, y1, SIDEBAR);
        g.fill(x1, y0, x1 + 1, y1, PANEL_EDGE);
        int spacing = layout.rowHeight();
        boolean symbols = x1 - x0 >= 103;
        int y = y0 + 4;
        for (var entry : Page.values()) {
            int bottom = y + spacing - 2;
            boolean selected = entry == page && query.isBlank();
            boolean hover = inside(x0 + 4, y, x1 - 4, bottom, false);
            if (selected || hover) {
                rounded(g, x0 + 4, y, x1 - 4, bottom, selected ? 0xFF433061 : CARD_HOVER);
                if (selected) g.fill(x0 + 4, y + 2, x0 + 7, bottom - 2, ACCENT);
            }
            int line = (y + bottom) / 2 - 4;
            if (symbols) icon(g, x0 + 13, line, entry.ordinal(), selected ? ACCENT_LIGHT : MUTED);
            g.text(font, entry.label, x0 + (symbols ? 30 : 10), line, selected || hover ? TEXT : MUTED, false);
            controlName = entry.label + " settings";
            hit(x0 + 4, y, x1 - 4, bottom, false, (mx, my) -> openPage(entry));
            y += spacing;
        }
        if (y1 - y >= 27) {
            g.fill(x0 + 10, y1 - 26, x1 - 10, y1 - 25, PANEL_EDGE);
            boolean vulkan = TerrainBatches.isVulkan();
            g.fill(x0 + 12, y1 - 15, x0 + 16, y1 - 11, vulkan ? GOOD : WARN);
            g.text(font, vulkan ? "Vulkan" : "OpenGL", x0 + 21, y1 - 17, vulkan ? GOOD : WARN, false);
        }
    }

    private void drawFooter(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1) {
        if (legacy) {
            y0 += 1;
            y1 += 4;
        } else {
            g.fill(x0 + 1, y0, x1, y1, 0xFF1C1729);
            g.fill(x0 + 1, y0, x1, y0 + 1, PANEL_EDGE);
        }
        boolean saved = lastFrame - GraphicsProfiles.lastSaved() < 1_800_000_000L;
        String hint = saved ? "Settings saved" : footerHint();
        int room = x1 - x0 - (legacy ? 103 : 191);
        if (room < 70 && !saved) hint = "";
        if (font.width(hint) > room) {
            var lines = font.split(Component.literal(hint), room);
            for (int i = 0; i < Math.min(2, lines.size()); i++) {
                g.text(font, lines.get(i), x0 + 10, y0 + 6 + 10 * i, MUTED, false);
            }
        } else {
            g.text(font, hint, x0 + 10, y0 + 11, saved ? GOOD : MUTED, false);
        }
        if (!legacy) {
            button(g, x1 - 172, y0 + 5, x1 - 88, y1 - 4, "Legacy menu", false,
                (mx, my) -> GraphicsProfiles.legacyMenu(true));
        }
        button(g, x1 - 84, y0 + 5, x1 - (legacy ? 0 : 9), y1 - 4, "Done", true, (mx, my) -> onClose());
    }

    private void openPage(Page next) {
        page = next;
        clearSearch();
    }

    private void beginSearch() {
        focus = -1;
        setSearchFocus(true);
    }

    private void setSearchFocus(boolean active) {
        if (searching == active) return;
        searching = active;
        minecraft.onTextInputFocusChange(this, active);
    }

    @Override
    public boolean isInputCaptured() {
        return searching || super.isInputCaptured();
    }

    @Override
    public void removed() {
        setSearchFocus(false);
        super.removed();
    }

    private void clearSearch() {
        setSearchFocus(false);
        focus = -1;
        setQuery("");
    }

    private void setQuery(String text) {
        query = text;
        searchTerms = text.toLowerCase(Locale.ROOT).strip().split("\\s+");
        toTop();
        hoverStart = lastFrame;
    }

    private boolean matches(String keywords) {
        String text = keywords.toLowerCase(Locale.ROOT);
        for (String term : searchTerms) {
            if (!text.contains(term)) return false;
        }
        return true;
    }

    private static String terms(Page page) {
        return switch (page) {
            case GENERAL -> "display fullscreen resolution monitor refresh rate interface brightness fps vsync";
            case QUALITY -> "render distance simulation distance graphics preset biome clouds mipmaps filtering";
            case TERRAIN -> "chunks distant terrain render distance limit radius lod horizon level of detail balanced detailed fast trees forests vegetation";
            case GENERATION -> "pre-generate radius automatic background generation disk cache progress terrain shapes full world";
            case UPSCALING -> "dlss nvidia resolution native quality amd fsr intel xess frame generation reflex latency boost";
            case PERFORMANCE -> "texture sampling culling hidden faces opengl warning fast exact trilinear";
            case SHADERS -> "shaderpacks options folder iris optifine reload shortcuts keybinds quick switch";
            case PROFILES -> "dimension world server settings reset forget";
            case ABOUT -> "version vulkan graphics api renderer abyssal echoes armazi neverite";
        };
    }

    private int drawResults(GuiGraphicsExtractor g, int x, int top, int right) {
        int y = top;
        for (var entry : Page.values()) {
            if (!matches(entry.label + " " + terms(entry))) continue;
            if (y == top) y = heading(g, x, y, "Pages");
            int bottom = y + 23;
            boolean hover = inside(x, y, right, bottom, true);
            rounded(g, x, y, right, bottom, hover ? CARD_HOVER : CARD);
            icon(g, x + 8, y + 7, entry.ordinal(), ACCENT_LIGHT);
            g.text(font, entry.label, x + 24, y + 8, TEXT, false);
            g.text(font, "Open  >", right - 50, y + 8, ACCENT_LIGHT, false);
            controlName = "Open " + entry.label;
            hit(x, y, right, bottom, true, (mx, my) -> openPage(entry));
            y += 26;
        }
        for (var entry : new Page[] {Page.TERRAIN, Page.GENERATION, Page.UPSCALING, Page.PERFORMANCE}) {
            int from = y + (legacy ? 23 : 17);
            int before = matched;
            filtering = true;
            int to = switch (entry) {
                case TERRAIN -> drawTerrain(g, x, from, right);
                case GENERATION -> drawGeneration(g, x, from, right);
                case UPSCALING -> drawUpscaling(g, x, from, right);
                default -> drawPerformance(g, x, from, right);
            };
            filtering = false;
            if (matched > before) {
                heading(g, x, y + 3, entry == Page.TERRAIN || entry == Page.UPSCALING
                    ? entry.label + ", " + scope.label.toLowerCase(Locale.ROOT) : entry.label);
                y = to;
            }
        }
        if (matches(MENU_STYLE + " legacy modern")) y = menuStyleRow(g, x, heading(g, x, y + 3, "Menu"), right);
        int first = y;
        var options = minecraft.options;
        var all = new ArrayList<OptionInstance<?>>();
        all.addAll(Arrays.asList(VideoSettingsScreenAccessor.amethyst$displayOptions(options)));
        all.addAll(Arrays.asList(VideoSettingsScreenAccessor.amethyst$preferenceOptions(options)));
        all.addAll(Arrays.asList(VideoSettingsScreenAccessor.amethyst$qualityOptions(options)));
        for (var option : all) {
            var access = (OptionInstanceAccessor<?>) (Object) option;
            if (!matches(access.amethyst$caption().getString())) continue;
            if (y == first) y = heading(g, x, y + 3, "Video settings");
            y = optionRow(g, x, y, right, option);
        }
        return y == top ? notice(g, x, y, right, "No matching settings",
            "Try a shorter name or press Esc to clear your search.", ACCENT_LIGHT) : y;
    }

    private String footerHint() {
        if (minecraft.options.isRestartRequiredToApplyVideoSettings()) {
            return "Restart Minecraft to apply the graphics backend";
        }
        if (!samplingAtOpen.equals(TerrainSampling.mode())) {
            return "Resources reload when you close this screen";
        }
        if (GraphicsProfiles.hiddenFaceCulling() != DirectionalTerrain.ENABLED && !forcedCulling()) {
            return "Restart Minecraft to apply face culling";
        }
        if (searching) return "Enter for results    Esc to clear";
        if (focus >= 0) return "Arrows adjust    Enter selects";
        return layout.width() < 430 ? "Tab to navigate" : "Tab to navigate    Ctrl F to search";
    }

    // ---------------------------------------------------------------------------------------------------------
    // Pages

    private int drawTerrain(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        y = drawScope(graphics, x0, y, x1);
        y = vulkanNotice(graphics, x0, y, x1);
        y = sliderRow(graphics, x0, y, x1, "Render distance limit",
            "Caps normal chunks for this profile.", Setting.RENDER_LIMIT, 31,
            value -> value == 0 ? 0 : value - 1, index -> index == 0 ? 0 : index + 1);
        y = sliderRow(graphics, x0, y, x1, "Distant terrain",
            "Distant land and water. Past 2,048 chunks only the shape of the land.", Setting.DISTANT_TERRAIN,
            DISTANT_STEPS.length - 1, AmethystSettingsScreen::distantIndex, index -> DISTANT_STEPS[index]);
        int quality = GraphicsProfiles.surfaceDetail();
        y = choice(graphics, x0, y + within(2), x1, "Distant detail", switch (quality) {
            case 0 -> "Simpler terrain and no preview trees for lower GPU load.";
            case 2 -> "Sharper shores and biome edges. Layered crowns and block textures extend farther.";
            default -> "Block textures up close. Forests merge into simpler patches farther away.";
        }, new String[] {"Fast", "Balanced", "Detailed"}, quality, true, GraphicsProfiles::surfaceDetail);
        boolean trees = GraphicsProfiles.distantTrees();
        y = toggleRow(graphics, x0, y, x1, "Distant trees",
            quality == 0 ? "Choose Balanced or Detailed to show trees on unexplored land."
                : "Preview trees by biome. Explored chunks always use their saved blocks.",
            quality != 0 && trees, quality != 0, () -> GraphicsProfiles.distantTrees(!trees));
        var profile = GraphicsProfiles.active(minecraft);
        if (profile != null && profile.singleplayer()) {
            boolean on = GraphicsProfiles.backgroundGeneration(profile.world());
            y = toggleRow(graphics, x0, y, x1, "Generate distant terrain",
                "Follow the player. Open Generation for progress and disk use.",
                on, true, () -> GraphicsProfiles.setBackgroundGeneration(profile.world(), !on));
        } else if (profile != null) {
            boolean on = GraphicsProfiles.serverTerrain();
            var status = HorizonRenderer.serverTerrainStatus();
            y = toggleRow(graphics, x0, y, x1, "Terrain from the server",
                on && status != null ? status : "Ask servers with Amethyst for land you have not visited.",
                on, true, () -> GraphicsProfiles.serverTerrain(!on));
        }
        return y;
    }

    private int drawGeneration(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        boolean parallel = GraphicsProfiles.parallelGeneration();
        if (legacy) y = heading(graphics, x0, y, "New chunks");
        y = toggleRow(graphics, x0, y, x1, "Parallel chunk generation",
            "Builds new chunks on all CPU cores. Applies to every singleplayer world.",
            parallel, true, () -> GraphicsProfiles.parallelGeneration(!parallel));
        if (legacy && !filtering) y += LEGACY_GAP;
        var profile = GraphicsProfiles.active(minecraft);
        if (filtering && profile != null && profile.singleplayer()) {
            return generationToggles(graphics, x0, y, x1, profile);
        }
        if (profile == null) {
            return notice(graphics, x0, y, x1, "No world open",
                "Join a singleplayer world to pre-generate terrain or view its cache.", ACCENT_LIGHT);
        }
        if (!TerrainBatches.isVulkan()) return vulkanNotice(graphics, x0, y, x1);
        int far = GraphicsProfiles.horizonDistance();
        if (filtering) return y;
        if (far == 0) {
            y = notice(graphics, x0, y, x1, "Distant terrain is off",
                "Choose a radius on the Terrain page to start caching this dimension.", ACCENT_LIGHT);
            return sliderRow(graphics, x0, y, x1, "Distant terrain", "Radius for the selected profile.",
                Setting.DISTANT_TERRAIN, DISTANT_STEPS.length - 1, AmethystSettingsScreen::distantIndex,
                index -> DISTANT_STEPS[index]);
        }
        var background = HorizonRenderer.background();
        if (background == null) {
            return notice(graphics, x0, y, x1, "Distant terrain unavailable",
                "Ceiling dimensions use normal chunk rendering.", MUTED);
        }
        var disk = HorizonRenderer.diskUsage();
        var shapes = background.shapes();
        var progress = shapes == null ? null : shapes.progress();
        boolean full = GraphicsProfiles.fullGeneration(profile.world());
        boolean automatic = GraphicsProfiles.backgroundGeneration(profile.world());
        if (!profile.singleplayer()) {
            y = notice(graphics, x0, y, x1, "Server terrain",
                "Only chunks sent by the server can be cached. Pre-generation is available in singleplayer.", MUTED);
        } else if (full) {
            y = heading(graphics, x0, y, "Full chunks");
            y = statusRow(graphics, x0, y, x1, "Generation", background.fullStatus(), ACCENT_LIGHT);
            y = statusRow(graphics, x0, y, x1, "Scanning ring", background.ring() + " / " + far, TEXT);
        } else if (progress != null) {
            int pct = progress.ready() * 100 / progress.total();
            if (legacy) {
                y = legacyProgress(graphics, x0, y, x1, progress, pct);
            } else {
                rounded(graphics, x0, y, x1, y + 56, CARD);
                graphics.text(font, "Terrain shape", x0 + 9, y + 8, TEXT, false);
                String percentage = pct + "%";
                graphics.text(font, percentage, x1 - 9 - font.width(percentage), y + 8,
                    pct == 100 ? GOOD : ACCENT_LIGHT, false);
                graphics.fill(x0 + 9, y + 22, x1 - 9, y + 26, CONTROL);
                int pixels = (x1 - x0 - 18) * progress.ready() / progress.total();
                if (pixels > 0) graphics.fill(x0 + 9, y + 22, x0 + 9 + pixels, y + 26, pct == 100 ? GOOD : ACCENT);
                String state = progress.state();
                String tiles = progress.ready() + " / " + progress.total();
                if (font.width(tiles + " tiles") + font.width(state) < x1 - x0 - 27) tiles += " tiles";
                graphics.text(font, tiles, x0 + 9, y + 31, MUTED, false);
                graphics.text(font, state, x1 - 9 - font.width(state), y + 31,
                    progress.failed() > 0 ? WARN : ACCENT_LIGHT, false);
                String center = progress.radius() + " chunks around " + progress.x() + ", " + progress.z();
                graphics.text(font, font.plainSubstrByWidth(center, x1 - x0 - 18), x0 + 9, y + 43, MUTED, false);
                y += 61;
            }
            String label = progress.pinned() ? (automatic ? "Follow player" : "Stop pre-generation") : "Pre-generate radius";
            int top = y;
            boolean hover = inside(x0, top, x1, top + 18, true);
            rounded(graphics, x0, top, x1, top + 18, hover ? 0xFFB487FF : ACCENT);
            graphics.text(font, label, (x0 + x1 - font.width(label)) / 2, top + 5, 0xFF1A0E2E, false);
            controlName = label;
            hit(x0, top, x1, top + 18, true, (mx, my) -> background.preGenerate(minecraft));
            if (hover) hoveredHelp = Component.literal(progress.pinned() ?
                "Release the fixed center. Finished terrain stays cached." :
                "Fill the radius set on Terrain around your current chunk, even with automatic generation off.");
            y += legacy ? 18 : 23;
        } else {
            y = notice(graphics, x0, y, x1, "Shape sampling unavailable",
                "Fast terrain needs the voxel renderer and an Overworld or flat generator. Explored areas still load.",
                MUTED);
        }
        y = heading(graphics, x0, y + gap(3), "Disk use in this dimension");
        y = statusRow(graphics, x0, y, x1, "Terrain shapes", disk == null ? "Measuring..." : bytes(disk.shapes()), TEXT);
        y = statusRow(graphics, x0, y, x1, "Detailed terrain", disk == null ? "Measuring..." : bytes(disk.detail()), TEXT);
        if (!profile.singleplayer()) return y;
        y = legacy ? heading(graphics, x0, y + LEGACY_GAP, "This world") : y + 3;
        return generationToggles(graphics, x0, y, x1, profile);
    }

    /** The progress of the terrain's shape as rows like the others, with the bar along the first. */
    private int legacyProgress(GuiGraphicsExtractor graphics, int x0, int y, int x1, TerrainShapes.Progress progress,
            int pct) {
        y = heading(graphics, x0, y, "Terrain shape");
        int row = y;
        y = statusRow(graphics, x0, y, x1, progress.state(), pct + "%",
            progress.failed() > 0 ? WARN : pct == 100 ? GOOD : ACCENT_LIGHT);
        int from = x0 + 6, to = x1 - 6;
        graphics.fill(from, row + 15, to, row + 17, CONTROL);
        graphics.fill(from, row + 15, from + (to - from) * progress.ready() / progress.total(), row + 17,
            pct == 100 ? GOOD : ACCENT);
        y = statusRow(graphics, x0, y, x1, "Tiles", progress.ready() + " / " + progress.total(), TEXT);
        y = statusRow(graphics, x0, y, x1, "Area", progress.radius() + " chunks around " + progress.x() + ", "
            + progress.z(), TEXT);
        return y + 2;
    }

    private int generationToggles(GuiGraphicsExtractor graphics, int x0, int y, int x1, GraphicsProfiles.Profile profile) {
        boolean automatic = GraphicsProfiles.backgroundGeneration(profile.world());
        boolean full = GraphicsProfiles.fullGeneration(profile.world());
        y = toggleRow(graphics, x0, y, x1, "Automatic generation",
            "Follow the player in this save.",
            automatic, true, () -> GraphicsProfiles.setBackgroundGeneration(profile.world(), !automatic));
        return toggleRow(graphics, x0, y, x1, "Full world generation",
            "Writes real chunks to this save.",
            full, true, () -> GraphicsProfiles.setFullGeneration(profile.world(), !full));
    }

    static String bytes(long value) {
        if (value < 0) return "Unavailable";
        if (value < 1024) return value + " B";
        if (value < 1L << 20) return String.format(Locale.ROOT, "%.1f KiB", value / 1024.0);
        if (value < 1L << 30) return String.format(Locale.ROOT, "%.1f MiB", value / (double) (1L << 20));
        return String.format(Locale.ROOT, "%.2f GiB", value / (double) (1L << 30));
    }

    /** Distant terrain radii the slider offers: fine steps nearby, coarser ones far out. */
    static final int[] DISTANT_STEPS = {0, 16, 32, 48, 64, 96, 128, 192, 256, 384, 512, 768, 1024, 1536, 2048,
        4096, 8192, 16_384, 32_768, 65_536, GraphicsProfiles.WHOLE_WORLD};

    static int distantIndex(int value) {
        int best = 0;
        for (int i = 0; i < DISTANT_STEPS.length; i++) {
            if (Math.abs(DISTANT_STEPS[i] - value) < Math.abs(DISTANT_STEPS[best] - value)) {
                best = i;
            }
        }
        return best;
    }

    private int drawUpscaling(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        y = drawScope(graphics, x0, y, x1);
        y = vulkanNotice(graphics, x0, y, x1);
        y = choiceRow(graphics, x0, y, x1, "World resolution",
            "Shader packs render at the chosen scale. Text and menus stay sharp.",
            Setting.UPSCALING, DlssProfiles.METHODS, true);
        if (GraphicsProfiles.inherited(Setting.UPSCALING, key()) == 1 && TerrainBatches.isVulkan()) {
            y = statusRow(graphics, x0, y, x1, "Super Resolution", DlssProfiles.dlssModel(), ACCENT_LIGHT);
        }
        y = choiceRow(graphics, x0, y, x1, "Image quality",
            "Quality renders at 67%, Balanced at 58% and Speed at 50%. Native AA keeps full resolution.",
            Setting.UPSCALE_QUALITY, DlssProfiles.QUALITIES, true);
        y = choiceRow(graphics, x0, y, x1, "Frame generation",
            "Interpolate a frame between rendered frames. Works independently of upscaling.",
            Setting.FRAME_GENERATION, DlssProfiles.GENERATORS, true);
        y = choiceRow(graphics, x0, y, x1, "NVIDIA Reflex",
            "Reduce the render queue. Boost can keep GPU clocks higher and use more power.",
            Setting.REFLEX, DlssProfiles.LATENCY, true);
        String problem = DlssProfiles.unavailable(GraphicsProfiles.inherited(Setting.UPSCALING, key()),
            GraphicsProfiles.inherited(Setting.FRAME_GENERATION, key()), GraphicsProfiles.inherited(Setting.REFLEX, key()));
        if (problem != null) y = notice(graphics, x0, y, x1, "Device support", problem, WARN);
        y = legacy ? heading(graphics, x0, y + LEGACY_GAP, "Status") : y + 4;
        y = statusRow(graphics, x0, y, x1, "Rendering now", DlssProfiles.running(), GOOD);
        y = statusRow(graphics, x0, y, x1, "Frame generation", DlssProfiles.frames(), TEXT);
        return y;
    }

    // ---------------------------------------------------------------------------------------------------------
    // The game's own video options, drawn in Amethyst's style

    /** The description of the option under the mouse, drawn last so it is not cut off. */
    private Component hoveredHelp;
    /** A slider value held while dragging, for options the game applies only when the slider is let go. */
    private OptionInstance<?> pendingOption;
    private Object pendingValue;

    private int drawGeneral(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        var options = minecraft.options;
        y = heading(graphics, x0, y, "Display");
        y = resolutionRow(graphics, x0, y, x1);
        for (var option : VideoSettingsScreenAccessor.amethyst$displayOptions(options)) {
            y = optionRow(graphics, x0, y, x1, option);
        }
        y = heading(graphics, x0, y + 4, "Interface");
        for (var option : VideoSettingsScreenAccessor.amethyst$preferenceOptions(options)) {
            y = optionRow(graphics, x0, y, x1, option);
        }
        y = menuStyleRow(graphics, x0, heading(graphics, x0, y + 4, "Menu"), x1);
        button(graphics, x0, y + 2, x1, y + 20, "Open Minecraft's video settings", false, (mx, my) -> openVanilla());
        return y + 24;
    }

    private static final String MENU_STYLE = "Menu style";

    private int menuStyleRow(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        String[] labels = {"Modern", "Legacy"};
        return labelsRow(graphics, x0, y, x1, Component.literal(MENU_STYLE),
            "Legacy shows every setting as a plain list.", labels, legacy ? 1 : 0, -1, true, 0,
            index -> GraphicsProfiles.legacyMenu(index == 1), null);
    }

    private int drawQuality(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        var options = minecraft.options;
        // The game's own list, sorted into groups. What a game version adds goes to the last one.
        var rest = new ArrayList<>(Arrays.asList(VideoSettingsScreenAccessor.amethyst$qualityOptions(options)));
        y = optionGroup(graphics, x0, y, x1, "Distance", rest, options.renderDistance(), options.simulationDistance(),
            options.entityDistanceScaling(), options.cloudRange(), options.weatherRadius());
        y = optionGroup(graphics, x0, y, x1, "Look", rest, options.ambientOcclusion(), options.cloudStatus(),
            options.particles(), options.entityShadows(), options.cutoutLeaves(), options.improvedTransparency(),
            options.biomeBlendRadius());
        y = optionGroup(graphics, x0, y, x1, "Textures", rest, options.textureFiltering(), options.maxAnisotropyBit(),
            options.mipmapLevels());
        return optionGroup(graphics, x0, y, x1, "Other", rest, rest.toArray(OptionInstance<?>[]::new));
    }

    /** Draws the wanted options that are still in {@code rest}, and takes them out of it. */
    private int optionGroup(GuiGraphicsExtractor graphics, int x0, int y, int x1, String title,
            List<OptionInstance<?>> rest, OptionInstance<?>... wanted) {
        boolean first = true;
        for (var option : wanted) {
            if (!rest.remove(option)) continue;
            if (first) y = heading(graphics, x0, y, title);
            first = false;
            y = optionRow(graphics, x0, y, x1, option);
        }
        return first ? y : y + 4;
    }

    private int heading(GuiGraphicsExtractor graphics, int x0, int y, String text) {
        if (filtering) return y;
        if (legacy) {
            graphics.fill(x0, y, clipX1, y + LEGACY_HEIGHT, LEGACY_HOVER);
            graphics.text(font, text, x0 + 6, y + 5, ACCENT, false);
            return y + LEGACY_HEIGHT + 2;
        }
        graphics.text(font, text, x0 + 2, y + 2, ACCENT_LIGHT, false);
        return y + 14;
    }

    /** One of the game's options: a switch, a row of choices, arrows through a longer list, or a slider. */
    @SuppressWarnings("unchecked")
    private <T> int optionRow(GuiGraphicsExtractor graphics, int x0, int y, int x1,
            OptionInstance<T> option) {
        var access = (OptionInstanceAccessor<T>) (Object) option;
        String title = access.amethyst$caption().getString();
        T value = pendingOption == option ? (T) pendingValue : option.get();
        String text = valueText(access, title, value);
        boolean enabled = optionEnabled(option);
        var values = option.values();
        boolean slider = values instanceof OptionInstance.SliderableValueSet<T>;
        controlName = title + " " + text;
        int controlWidth = Math.clamp((x1 - x0) * 9 / 20, 108, 208);
        int cx1 = x1 - 9;
        boolean stacked = !legacy && font.width(title) > x1 - x0 - controlWidth - 26;
        if (stacked) controlWidth = x1 - x0 - 18;
        int cx0 = cx1 - controlWidth;
        int height = legacy ? LEGACY_HEIGHT : (slider ? 32 : 26) + (stacked ? 15 : 0);
        int top = y + (legacy ? -5 : stacked ? 15 : 0);
        boolean hover = inside(x0, y, x1, y + height, true);
        if (legacy) {
            legacyRow(graphics, x0, y, x1, Component.literal(title), null, enabled);
        } else {
            rounded(graphics, x0, y, x1, y + height, hover ? CARD_HOVER : CARD);
            graphics.text(font, font.plainSubstrByWidth(title, x1 - x0 - 18), x0 + 9,
                y + (stacked ? 6 : (height - 8) / 2), enabled ? TEXT : DIM, false);
        }
        if (hover) {
            var tooltip = access.amethyst$tooltip().apply(value);
            hoveredHelp = tooltip == null ? null
                : GameGui.text(tooltip);
        }
        if (values instanceof OptionInstance.SliderableValueSet<T> range) {
            int steps = values instanceof OptionInstance.IntRangeBase ints
                ? Math.max(1, ints.maxInclusive() - ints.minInclusive()) : 100;
            int index = (int) Math.round(range.toSliderValue(value) * steps);
            if (legacy) controlName = title;
            slider(graphics, cx0, top + 5, legacy ? x1 : cx1, text, index, steps, false, enabled, new IntConsumer() {
                @Override
                public void accept(int chosen) {
                    T next = range.fromSliderValue(chosen / (double) steps);
                    if (range.applyValueImmediately() || dragged == null) {
                        option.set(next);
                    } else {
                        pendingOption = option;
                        pendingValue = next;
                    }
                }
            });
            // Values the game applies on release are set when the mouse lets go.
            var last = drawing.isEmpty() ? null : drawing.get(drawing.size() - 1);
            if (last != null && enabled) {
                var control = last.control();
                drawing.set(drawing.size() - 1, new Hit(last.x0(), last.y0(), last.x1(), last.y1(), last.clipped(),
                    new Control() {
                        public boolean isSlider() { return true; }

                        @Override
                        public void press(double mx, double my) {
                            control.press(mx, my);
                        }

                        @Override
                        public void drag(double mx, double my) {
                            control.drag(mx, my);
                        }

                        @Override
                        public void release() {
                            if (pendingOption == option) {
                                option.set((T) pendingValue);
                                pendingOption = null;
                                pendingValue = null;
                            }
                        }

                        @Override
                        public boolean scroll(int direction) {
                            return control.scroll(direction);
                        }
                    }));
            }
        } else if (values instanceof OptionInstance.CycleableValueSet<T> cycle) {
            List<T> list = cycle.valueListSupplier().getSelectedList();
            Consumer<T> choose = chosen -> GameGui.choose(cycle, option, chosen);
            int cy = top + 6;
            if (legacy && value instanceof Boolean on) {
                checkbox(graphics, x0, y, x1, on, enabled, () -> choose.accept((T) Boolean.valueOf(!on)));
            } else if (legacy) {
                legacyValue(graphics, x0, y, x1, text, false, enabled, direction -> {
                    int at = list.indexOf(value);
                    choose.accept(list.get(Math.floorMod((at < 0 ? 0 : at) + direction, list.size())));
                });
            } else if (value instanceof Boolean on) {
                drawSwitch(graphics, cx1, cy, title, on, enabled, () -> choose.accept((T) Boolean.valueOf(!on)));
                if (enabled) expandLastHit(x0, y, x1, y + height);
            } else if (list.size() <= 3 && fits(access, title, list, controlWidth)) {
                String[] labels = list.stream().map(entry -> valueText(access, title, entry)).toArray(String[]::new);
                segmented(graphics, cx0, cy - 2, cx1, labels, list.indexOf(value), -1, enabled,
                    index -> choose.accept(list.get(index)));
            } else {
                arrows(graphics, cx0, cy, cx1, text, enabled, direction -> {
                    int at = list.indexOf(value);
                    choose.accept(list.get(Math.floorMod((at < 0 ? 0 : at) + direction, list.size())));
                });
            }
        }
        return y + height + (legacy ? 0 : 4);
    }

    // ---------------------------------------------------------------------------------------------------------
    // Rows of the legacy menu: a name on the left, its value on the right, the description by the mouse

    private boolean legacyRow(GuiGraphicsExtractor graphics, int x0, int y, int x1, Component title, String help,
            boolean enabled) {
        boolean hover = inside(x0, y, x1, y + LEGACY_HEIGHT, true);
        graphics.fill(x0, y, x1, y + LEGACY_HEIGHT, hover ? LEGACY_HOVER : LEGACY_ROW);
        graphics.text(font, title, x0 + 6, y + 5, enabled ? TEXT : DIM, false);
        if (hover && help != null) hoveredHelp = Component.literal(help);
        return hover;
    }

    private void checkbox(GuiGraphicsExtractor graphics, int x0, int y, int x1, boolean on, boolean enabled,
            Runnable flip) {
        int color = !enabled ? DIM : on ? ACCENT : TEXT;
        graphics.outline(x1 - 16, y + 4, 10, 10, color);
        if (on) graphics.fill(x1 - 14, y + 6, x1 - 8, y + 12, color);
        if (enabled) hit(x0, y, x1, y + LEGACY_HEIGHT, true, (mx, my) -> flip.run());
    }

    /** A value that a click on its row steps through; the arrow on its left, shown under the mouse, goes back. */
    private void legacyValue(GuiGraphicsExtractor graphics, int x0, int y, int x1, String value, boolean muted,
            boolean enabled, IntConsumer step) {
        String shown = font.plainSubstrByWidth(value, (x1 - x0) / 2);
        int right = x1 - 6, left = right - font.width(shown);
        boolean hover = enabled && inside(x0, y, x1, y + LEGACY_HEIGHT, true);
        if (hover) {
            boolean back = mouseX >= left - 14 && mouseX < left;
            graphics.text(font, "<", left - 10, y + 5, back ? TEXT : MUTED, false);
        }
        graphics.text(font, shown, left, y + 5, !enabled ? DIM : muted ? MUTED : hover ? ACCENT_LIGHT : TEXT, false);
        if (!enabled) return;
        hit(x0, y, x1, y + LEGACY_HEIGHT, true, new Control() {
            @Override
            public void press(double mx, double my) {
                step.accept(mx >= left - 14 && mx < left ? -1 : 1);
            }

            @Override
            public boolean scroll(int direction) {
                step.accept(direction);
                return true;
            }
        });
    }

    /** A value whose slider shows while its row is under the mouse, dragged or focused. */
    private int legacySlider(GuiGraphicsExtractor graphics, int rowRight, int y, String value, int index, int steps,
            boolean muted, boolean enabled, IntConsumer change) {
        int right = rowRight - 6;
        int length = Math.clamp((clipX1 - clipX0) / 4, 44, 100);
        int bar1 = right - 82, bar0 = bar1 - length;
        boolean row = inside(clipX0, y, rowRight, y + LEGACY_HEIGHT, true);
        boolean held = dragged != null && dragged == heldSlider && heldName.equals(controlName);
        if (enabled && (held || dragged == null && (row || focus == drawing.size()))) {
            int knob = bar0 + Math.round(length * (index / (float) steps));
            // Over the end of a long name, when the row is narrow.
            graphics.fill(bar0 - 6, y, bar1 + 4, y + LEGACY_HEIGHT, 0xFF1A1426);
            graphics.fill(bar0, y + 8, bar1, y + 10, CONTROL);
            graphics.fill(bar0, y + 8, knob, y + 10, ACCENT);
            graphics.fill(knob - 2, y + 4, knob + 2, y + 14, TEXT);
        }
        graphics.text(font, value, right - font.width(value), y + 5, !enabled ? DIM : muted ? MUTED : TEXT, false);
        if (enabled) {
            String name = controlName;
            controlName += " " + value;
            hit(bar0 - 5, y, bar1 + 5, y + LEGACY_HEIGHT, true, new Control() {
                public boolean isSlider() { return true; }

                @Override
                public void press(double mx, double my) {
                    heldName = name;
                    drag(mx, my);
                }

                @Override
                public void drag(double mx, double my) {
                    heldSlider = dragged;
                    change.accept(Math.clamp(Math.round((float) ((mx - bar0) / length * steps)), 0, steps));
                }

                @Override
                public boolean scroll(int direction) {
                    change.accept(Math.clamp(index + direction, 0, steps));
                    return true;
                }
            });
        }
        return LEGACY_HEIGHT;
    }

    /** The slider being dragged in the legacy menu, which stays visible when the mouse leaves its row. */
    private Control heldSlider;
    private String heldName = "";

    private static <T> String valueText(OptionInstanceAccessor<T> access, String title,
            T value) {
        String text = access.amethyst$valueText().apply(value).getString();
        return text.startsWith(title + ": ") ? text.substring(title.length() + 2) : text;
    }

    private <T> boolean fits(OptionInstanceAccessor<T> access, String title, List<T> list,
            int width) {
        int segment = (width - 4) / list.size();
        for (T entry : list) {
            if (font.width(valueText(access, title, entry)) > segment - 6) {
                return false;
            }
        }
        return true;
    }

    /** Anisotropy only matters with anisotropic filtering, so the game greys it out otherwise; so does Amethyst. */
    private boolean optionEnabled(OptionInstance<?> option) {
        var options = minecraft.options;
        return option != options.maxAnisotropyBit()
            || options.textureFiltering().get() == TextureFilteringMethod.ANISOTROPIC;
    }

    /** A switch like the one in {@link #toggleRow}, with its right edge at {@code right}. */
    private void drawSwitch(GuiGraphicsExtractor graphics, int right, int cy, String key, boolean on, boolean enabled,
            Runnable flip) {
        int w = 26;
        int h = 14;
        int left = right - w;
        boolean hover = enabled && inside(left - 4, cy - 2, right + 2, cy + h + 2, true);
        int track = !enabled ? 0xFF2A2236 : on ? (hover ? 0xFFB487FF : ACCENT) : hover ? CONTROL_HOVER : CONTROL;
        rounded(graphics, left, cy, right, cy + h, track);
        if (!on && enabled) {
            graphics.outline(left + 1, cy + 1, w - 2, h - 2, 0xFF54427A);
        }
        float target = on ? 1.0F : 0.0F;
        float shown = toggleMotion.getOrDefault(key, target);
        shown += (target - shown) * Math.min(1.0F, frameSeconds * 14.0F);
        if (Math.abs(target - shown) < 0.01F) {
            shown = target;
        }
        toggleMotion.put(key, shown);
        int knob = Math.round(left + 2 + (w - 14) * shown);
        rounded(graphics, knob, cy + 2, knob + 10, cy + h - 2, enabled ? TEXT : DIM);
        String state = on ? "On" : "Off";
        graphics.text(font, state, left - 6 - font.width(state), cy + 3, on && enabled ? ACCENT_LIGHT : MUTED, false);
        if (enabled) {
            hit(left - 4 - font.width(state) - 6, cy - 2, right + 2, cy + h + 2, true, (mx, my) -> flip.run());
        }
    }

    /** A value with arrows on both sides; clicking the left half goes back, the right half forward. */
    private void arrows(GuiGraphicsExtractor graphics, int x0, int y, int x1, String value, boolean enabled,
            IntConsumer step) {
        int middle = (x0 + x1) / 2;
        boolean hoverLeft = enabled && inside(x0, y, middle, y + 14, true);
        boolean hoverRight = enabled && inside(middle, y, x1, y + 14, true);
        rounded(graphics, x0, y, x1, y + 14, 0xFF120C1D);
        graphics.text(font, "<", x0 + 5, y + 3, !enabled ? DIM : hoverLeft ? TEXT : MUTED, false);
        graphics.text(font, ">", x1 - 5 - font.width(">"), y + 3, !enabled ? DIM : hoverRight ? TEXT : MUTED, false);
        String shown = font.plainSubstrByWidth(value, x1 - x0 - 28);
        graphics.centeredText(font, shown, middle, y + 3, enabled ? ACCENT_LIGHT : DIM);
        if (enabled) {
            hit(x0, y, middle, y + 14, true, new Control() {
                @Override
                public void press(double mx, double my) {
                    step.accept(-1);
                }

                @Override
                public boolean scroll(int direction) {
                    step.accept(direction);
                    return true;
                }
            });
            hit(middle, y, x1, y + 14, true, new Control() {
                @Override
                public void press(double mx, double my) {
                    step.accept(1);
                }

                @Override
                public boolean scroll(int direction) {
                    step.accept(direction);
                    return true;
                }
            });
        }
    }

    /** The fullscreen resolution, from the modes of the monitor the window is on, as in the game's screen. */
    private int resolutionRow(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        var window = minecraft.getWindow();
        var monitor = window.findBestMonitor();
        if (monitor == null || monitor.modeCount() == 0) {
            return y;
        }
        int count = monitor.modeCount();
        int current = window.getPreferredFullscreenVideoMode().map(monitor::indexOfMode).orElse(-1);
        String text = current < 0 ? Component.translatable("options.fullscreen.current").getString()
            : monitor.mode(current).toString();
        String title = Component.translatable("options.fullscreen.resolution").getString();
        controlName = title + " " + text;
        int controlWidth = Math.clamp((x1 - x0) * 9 / 20, 108, 208);
        boolean stacked = font.width(title) + controlWidth + 26 > x1 - x0;
        int rowHeight = legacy ? LEGACY_HEIGHT : stacked ? 47 : 32;
        boolean hover = inside(x0, y, x1, y + rowHeight, true);
        if (legacy) {
            controlName = title;
            legacyRow(graphics, x0, y, x1, Component.literal(title), null, true);
        } else {
            rounded(graphics, x0, y, x1, y + rowHeight, hover ? CARD_HOVER : CARD);
        }
        int cx1 = x1 - 9;
        int cx0 = stacked ? x0 + 9 : cx1 - controlWidth;
        if (!legacy) graphics.text(font, title, x0 + 9, y + (stacked ? 6 : 12), TEXT, false);
        if (hover) {
            hoveredHelp = Component.literal("Used when the game is in exclusive fullscreen. Applies when you close "
                + "this screen.");
        }
        slider(graphics, cx0, y + (legacy ? 0 : stacked ? 20 : 5), legacy ? x1 : cx1, text, current + 1, count, false, true,
            index -> window.setPreferredFullscreenVideoMode(index == 0 ? Optional.empty()
                : Optional.of(monitor.mode(index - 1))));
        return y + rowHeight + (legacy ? 0 : 4);
    }

    /** The hovered option's description in a box by the mouse. */
    private void drawHelp(GuiGraphicsExtractor graphics) {
        if (hoveredHelp == null || mouseX < clipX0 || mouseX >= clipX1 || mouseY < clipY0 || mouseY >= clipY1) {
            return;
        }
        var lines = font.split(hoveredHelp, 200);
        if (lines.isEmpty()) {
            return;
        }
        int boxWidth = 0;
        for (var line : lines) {
            boxWidth = Math.max(boxWidth, font.width(line));
        }
        int boxHeight = lines.size() * 10 + 8;
        int bx = Math.max(3, Math.min(mouseX + 12, layout.width() - boxWidth - 12));
        int by = mouseY + 14 + boxHeight > layout.height() - 4 ? Math.max(3, mouseY - boxHeight - 6) : mouseY + 14;
        graphics.nextStratum();
        rounded(graphics, bx - 1, by - 1, bx + boxWidth + 9, by + boxHeight + 1, PANEL_EDGE);
        rounded(graphics, bx, by, bx + boxWidth + 8, by + boxHeight, 0xF0120C1D);
        int ly = by + 4;
        for (var line : lines) {
            graphics.text(font, line, bx + 4, ly, TEXT, false);
            ly += 10;
        }
    }

    private int drawPerformance(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        y = vulkanNotice(graphics, x0, y, x1);
        boolean culling = GraphicsProfiles.hiddenFaceCulling();
        y = toggleRow(graphics, x0, y, x1, "Skip hidden faces",
            forcedCulling() ? "Set by a launch flag, so it cannot be changed here."
                : "Does not draw solid block faces that point away from you. Applies after a restart.",
            forcedCulling() ? DirectionalTerrain.ENABLED : culling, !forcedCulling(),
            () -> GraphicsProfiles.setHiddenFaceCulling(!culling));

        String[] modes = {"vanilla", "exact", "trilinear", "fast"};
        String current = TerrainSampling.mode();
        y = choice(graphics, x0, y, x1, "Texture sampling", TerrainSampling.forced() ? "Set by a launch flag."
            : switch (current) {
            case "fast" -> "Uses one filtered read on distant surfaces. Fine textures may look slightly different.";
            case "trilinear" -> "Blends mip levels on the GPU to reduce texture reads.";
            case "exact" -> "Skips texture reads that cannot change the image.";
            default -> "Uses Minecraft's original shader.";
        }, new String[] {"Vanilla", "Exact", "Trilinear", "Fast"}, Arrays.asList(modes).indexOf(current),
            !TerrainSampling.forced(), index -> GraphicsProfiles.setTextureSampling(modes[index]));

        boolean warning = GraphicsProfiles.openGlWarning();
        return toggleRow(graphics, x0, y, x1, "Warn when using OpenGL",
            "Asks before you join a world while OpenGL is active, because Amethyst only renders with Vulkan.",
            warning, true, () -> GraphicsProfiles.setOpenGlWarning(!warning));
    }

    private List<String> packs;

    private int drawShaders(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        if (optionsOnOpen) {
            optionsOnOpen = false;
            if (ShaderPacks.selected() != null) {
                openPackOptions(ShaderPacks.selected());
            }
        }
        if (optionsPack != null) {
            return drawPackOptions(graphics, x0, y, x1);
        }
        y = vulkanNotice(graphics, x0, y, x1);
        button(graphics, x0, y, x1, y + 22, "Quick switch & keybinds   " + ShaderShortcuts.menuKey(), false,
            (mx, my) -> minecraft.gui.setScreen(new ShaderSwitcher(this)));
        y += 22 + gap(5);
        if (legacy) y = heading(graphics, x0, y, "Packs");
        if (packs == null) {
            packs = ShaderPacks.available();
        }
        String selected = ShaderPacks.selected();
        var names = new ArrayList<String>();
        names.add(null);
        names.addAll(packs);
        for (String name : names) {
            boolean active = name == null ? selected == null : name.equals(selected);
            boolean hover = inside(x0, y, x1, y + 20, true);
            int fill = active ? 0xFF2A1D42 : hover ? 0xFF1C142B : 0xFF181222;
            if (legacy) graphics.fill(x0, y, x1, y + 20, active || hover ? LEGACY_HOVER : LEGACY_ROW);
            else rounded(graphics, x0, y, x1, y + 20, fill);
            if (active) {
                graphics.fill(x0, y + 4, x0 + 2, y + 16, ACCENT);
            }
            String label = ShaderShortcuts.label(name);
            String key = ShaderShortcuts.keyLabel(name);
            if (!key.isEmpty()) label += "  [" + key + "]";
            controlName = "Shader pack " + label;
            graphics.text(font, font.plainSubstrByWidth(label, x1 - x0 - (active ? 134 : 80)), x0 + 10, y + 6,
                active ? TEXT : hover ? ACCENT_LIGHT : MUTED, false);
            if (active) {
                graphics.text(font, "Selected", x1 - 70 - font.width("Selected"), y + 6, GOOD, false);
            }
            hit(x0, y, x1, y + 20, true, (mx, my) -> ShaderPacks.select(name));
            if (name != null && (active || hover)) {
                button(graphics, x1 - 62, y + 2, x1 - 4, y + 18, "Options", false, (mx, my) -> openPackOptions(name));
            }
            y += legacy ? 20 : 23;
        }
        y += gap(4);
        int color = ShaderPacks.status().startsWith("Failed") ? WARN : ShaderPacks.status().startsWith("Running")
            ? GOOD : MUTED;
        y = statusRow(graphics, x0, y, x1, "Status", ShaderPacks.status(), color);
        y += gap(6);
        int half = (x0 + x1) / 2;
        button(graphics, x0, y, half - 3, y + 16, "Open pack folder", false, (mx, my) -> {
            var folder = minecraft.gameDirectory.toPath().resolve("shaderpacks");
            try {
                Files.createDirectories(folder);
            } catch (IOException ignored) {
                // Opening the folder below reports nothing either way.
            }
            var command = switch (Util.getPlatform()) {
                case WINDOWS -> "explorer";
                case OSX -> "open";
                default -> "xdg-open";
            };
            try {
                new ProcessBuilder(command, folder.toAbsolutePath().toString()).start();
            } catch (IOException exception) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Could not open {}", folder, exception);
            }
        });
        button(graphics, half + 3, y, x1, y + 16, "Reload packs", false, (mx, my) -> {
            packs = null;
            ShaderPacks.reload();
        });
        return y + 22;
    }

    // ---------------------------------------------------------------------------------------------------------
    // A shader pack's own options, laid out by the screens in its shaders.properties

    /** Development screenshots: open the selected pack's options once the screen has a game to read. */
    private boolean optionsOnOpen;
    /** The pack whose options are open, or null for the list of packs. */
    private String optionsPack;
    private ShaderPack optionsData;
    private String optionsError;
    /** The option screens opened, innermost first; the main screen has the empty name. */
    private final ArrayDeque<String> optionsPath = new ArrayDeque<>();
    private boolean optionsChanged;

    private void openPackOptions(String name) {
        optionsPack = name;
        optionsPath.clear();
        optionsPath.push("");
        optionsChanged = false;
        optionsError = null;
        toTop();
        var level = minecraft.level;
        String dimension = level == null ? "minecraft:overworld" : level.dimension().identifier().toString();
        try {
            optionsData = ShaderPack.load(minecraft.gameDirectory.toPath(), name, dimension,
                ShaderPacks.standardDefines());
        } catch (IOException | RuntimeException exception) {
            optionsData = null;
            optionsError = String.valueOf(exception.getMessage());
        }
    }

    private String packLang(String key, String fallback) {
        String text = optionsData == null ? null : optionsData.lang.get(key);
        return text == null || text.isBlank() ? fallback : text.replaceAll("§.", "");
    }

    private int drawPackOptions(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        String screen = optionsPath.peek();
        String packName = optionsPack.substring(Math.max(optionsPack.lastIndexOf('/'), optionsPack.lastIndexOf('\\')) + 1)
            .replaceFirst("(?i)\\.zip$", "");
        String title = screen.isEmpty() ? packName : packLang("screen." + screen, screen);
        button(graphics, x0, y, x0 + 50, y + 16, "Back", false, (mx, my) -> {
            optionsPath.pop();
            toTop();
            if (optionsPath.isEmpty()) {
                optionsPack = null;
                optionsData = null;
            }
        });
        graphics.text(font, font.plainSubstrByWidth(title, x1 - x0 - 64), x0 + 58, y + 4, TEXT, false);
        y += 24;
        if (optionsData == null) {
            return notice(graphics, x0, y, x1, "Could not read the pack", optionsError == null ? "" : optionsError, WARN);
        }
        var options = optionsData.options;
        var directives = optionsData.directives;
        if (options.options().isEmpty()) {
            return notice(graphics, x0, y, x1, "No options", "This pack has no options to change.", MUTED);
        }
        var entries = new ArrayList<String>(directives.screens.getOrDefault(screen,
            screen.isEmpty() ? List.of("*") : List.of()));
        if (entries.contains("*")) {
            // Every option no screen lists.
            var listed = new HashSet<String>();
            directives.screens.values().forEach(listed::addAll);
            var rest = new ArrayList<String>();
            for (var name : options.options().keySet()) {
                if (!listed.contains(name)) {
                    rest.add(name);
                }
            }
            int at = entries.indexOf("*");
            entries.remove(at);
            entries.addAll(at, rest);
        }
        int columns = Math.clamp(directives.columns.getOrDefault(screen, 2), 1, 4);
        if (x1 - x0 < 150 * columns) {
            columns = Math.max(1, (x1 - x0) / 150);
        }
        int gap = 6;
        int width = (x1 - x0 - gap * (columns - 1)) / columns;
        int column = 0;
        for (String entry : entries) {
            int cx0 = x0 + column * (width + gap);
            int cx1 = cx0 + width;
            drawOptionEntry(graphics, entry, cx0, y, cx1);
            if (++column == columns) {
                column = 0;
                y += 22;
            }
        }
        if (column != 0) {
            y += 22;
        }
        y += 6;
        int third = (x1 - x0 - 2 * gap) / 3;
        button(graphics, x0, y, x0 + third, y + 16, "Reset all", false, (mx, my) -> {
            options.reset();
            optionsChanged = true;
        });
        button(graphics, x0 + third + gap, y, x0 + 2 * third + gap, y + 16, "Folder", false, (mx, my) -> {
            var folder = ShaderPack.settingsFile(minecraft.gameDirectory.toPath(), optionsPack).getParent();
            try {
                Files.createDirectories(folder);
                new ProcessBuilder(Util.getPlatform() == Util.OS.WINDOWS ? "explorer"
                    : Util.getPlatform() == Util.OS.OSX ? "open" : "xdg-open",
                    folder.toAbsolutePath().toString()).start();
            } catch (IOException ignored) {
                // Nothing to open.
            }
        });
        button(graphics, x0 + 2 * (third + gap), y, x1, y + 16, optionsChanged ? "Apply" : "Applied", optionsChanged,
            (mx, my) -> applyPackOptions());
        return y + 26;
    }

    private void applyPackOptions() {
        if (optionsData == null) {
            return;
        }
        try {
            optionsData.options.save(ShaderPack.settingsFile(minecraft.gameDirectory.toPath(), optionsPack));
        } catch (IOException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Could not save the options of {}", optionsPack,
                exception);
            return;
        }
        optionsChanged = false;
        ShaderPacks.optionsChanged(optionsPack);
    }

    private void drawOptionEntry(GuiGraphicsExtractor graphics, String entry, int x0, int y, int x1) {
        if (entry.equals("<empty>") || entry.isBlank()) {
            return;
        }
        var options = optionsData.options;
        var directives = optionsData.directives;
        boolean hover = inside(x0, y, x1, y + 18, true);
        if (entry.startsWith("[") && entry.endsWith("]")) {
            String screen = entry.substring(1, entry.length() - 1);
            rounded(graphics, x0, y, x1, y + 18, hover ? CONTROL_HOVER : CONTROL);
            String label = packLang("screen." + screen, screen) + "  >";
            graphics.centeredText(font, font.plainSubstrByWidth(label, x1 - x0 - 8), (x0 + x1) / 2, y + 5, TEXT);
            hit(x0, y, x1, y + 18, true, (mx, my) -> {
                optionsPath.push(screen);
                toTop();
            });
            String help = optionsData.lang.get("screen." + screen + ".comment");
            if (hover && help != null) {
                hoveredHelp = Component.literal(help.replaceAll("§.", ""));
            }
            return;
        }
        if (entry.equals("<profile>")) {
            var names = new ArrayList<>(directives.profiles.keySet());
            if (names.isEmpty()) {
                return;
            }
            String current = currentProfile();
            int index = names.indexOf(current);
            String shown = current == null ? "Custom" : packLang("profile." + current, current);
            drawCycler(graphics, x0, y, x1, "Profile", shown, false, hover,
                () -> applyProfile(names.get(Math.floorMod(index - 1, names.size())), 0),
                () -> applyProfile(names.get(Math.floorMod(index + 1, names.size())), 0));
            return;
        }
        var option = options.options().get(entry);
        if (option == null) {
            return;
        }
        String value = options.value(entry);
        String label = packLang("option." + entry, entry);
        boolean changed = !value.equals(option.value());
        List<String> values = option.isBoolean() ? List.of("false", "true") : option.values();
        String shown = option.isBoolean() ? (value.equals("true") ? "On" : "Off")
            : packLang("prefix." + entry, "") + packLang("value." + entry + "." + value, value)
                + packLang("suffix." + entry, "");
        int index = values.indexOf(value);
        if (hover) {
            String help = optionsData.lang.get("option." + entry + ".comment");
            if (help == null && !option.comment().isBlank()) {
                help = option.comment();
            }
            if (help != null && !help.isBlank()) {
                hoveredHelp = Component.literal(help.replaceAll("§.", ""));
            }
        }
        if (directives.sliders.contains(entry) && values.size() > 2) {
            rounded(graphics, x0, y, x1, y + 18, hover ? CARD_HOVER : CARD);
            int split = x0 + (x1 - x0) / 2;
            // The value sits at the end of the label's half; the label gives way to it.
            String text = font.plainSubstrByWidth(shown, (split - x0) / 2);
            int room = split - 4 - font.width(text) - 6 - (x0 + 6);
            String name = font.width(label) <= room ? label
                : font.plainSubstrByWidth(label, Math.max(room - font.width("..."), 0)) + "...";
            graphics.text(font, name, x0 + 6, y + 5, changed ? ACCENT_LIGHT : TEXT, false);
            int bar0 = split + 2;
            int bar1 = x1 - 6;
            graphics.fill(bar0, y + 8, bar1, y + 10, CONTROL);
            int knob = bar0 + (bar1 - bar0) * Math.max(index, 0) / (values.size() - 1);
            graphics.fill(bar0, y + 8, knob, y + 10, ACCENT);
            graphics.fill(knob - 2, y + 4, knob + 2, y + 14, TEXT);
            graphics.text(font, text, split - 4 - font.width(text), y + 5, MUTED, false);
            hit(bar0 - 3, y, x1, y + 18, true, new Control() {
                @Override
                public void press(double mx, double my) {
                    drag(mx, my);
                }

                @Override
                public void drag(double mx, double my) {
                    int chosen = (int) Math.round((mx - bar0) / Math.max(1.0, bar1 - bar0) * (values.size() - 1));
                    chosen = Math.clamp(chosen, 0, values.size() - 1);
                    if (!values.get(chosen).equals(options.value(entry))) {
                        options.set(entry, values.get(chosen));
                        optionsChanged = true;
                    }
                }
            });
            return;
        }
        Runnable previous = values.isEmpty() ? null : () -> {
            options.set(entry, values.get(Math.floorMod(index - 1, values.size())));
            optionsChanged = true;
        };
        Runnable next = values.isEmpty() ? null : () -> {
            options.set(entry, values.get(Math.floorMod(index + 1, values.size())));
            optionsChanged = true;
        };
        drawCycler(graphics, x0, y, x1, label, shown, changed, hover, previous, next);
    }

    /** One option row: its name on the left, its value between arrows on the right. */
    private void drawCycler(GuiGraphicsExtractor graphics, int x0, int y, int x1, String label, String shown,
            boolean changed, boolean hover, Runnable previous, Runnable next) {
        rounded(graphics, x0, y, x1, y + 18, hover ? CARD_HOVER : CARD);
        int split = x0 + (x1 - x0) * 11 / 20;
        graphics.text(font, font.plainSubstrByWidth(label, split - x0 - 8), x0 + 6, y + 5,
            changed ? ACCENT_LIGHT : TEXT, false);
        int arrow = 12;
        String text = font.plainSubstrByWidth(shown, x1 - split - 2 * arrow - 8);
        int color = shown.equals("On") ? GOOD : shown.equals("Off") ? DIM : MUTED;
        graphics.centeredText(font, text, (split + x1) / 2, y + 5, color);
        if (previous != null) {
            boolean left = inside(split, y, split + arrow, y + 18, true);
            graphics.text(font, "<", split + 3, y + 5, left ? TEXT : DIM, false);
            hit(split, y, split + arrow, y + 18, true, (mx, my) -> previous.run());
        }
        if (next != null) {
            boolean right = inside(x1 - arrow, y, x1, y + 18, true);
            graphics.text(font, ">", x1 - arrow + 3, y + 5, right ? TEXT : DIM, false);
            // Clicking the value itself also steps forward.
            hit(split + arrow, y, x1, y + 18, true, (mx, my) -> next.run());
        }
    }

    /** The profile whose settings match the chosen values, or null. */
    private String currentProfile() {
        for (var name : optionsData.directives.profiles.keySet()) {
            var wanted = new HashMap<String, String>();
            profileValues(name, wanted, 0);
            boolean matches = !wanted.isEmpty();
            for (var entry : wanted.entrySet()) {
                if (!entry.getValue().equals(optionsData.options.value(entry.getKey()))) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                return name;
            }
        }
        return null;
    }

    /** The values a profile sets: OPTION, !OPTION, OPTION=value or OPTION:value, and other profiles it names. */
    private void profileValues(String profile, Map<String, String> out, int depth) {
        var tokens = optionsData.directives.profiles.get(profile);
        if (tokens == null || depth > 8) {
            return;
        }
        for (String token : tokens) {
            if (token.startsWith("profile.")) {
                profileValues(token.substring("profile.".length()), out, depth + 1);
            } else if (token.startsWith("!")) {
                out.put(token.substring(1), "false");
            } else if (token.contains("=") || token.contains(":")) {
                int at = token.contains("=") ? token.indexOf('=') : token.indexOf(':');
                out.put(token.substring(0, at), token.substring(at + 1));
            } else {
                out.put(token, "true");
            }
        }
    }

    private void applyProfile(String profile, int depth) {
        var values = new HashMap<String, String>();
        profileValues(profile, values, depth);
        values.forEach(optionsData.options::set);
        optionsChanged = true;
    }

    private int drawProfiles(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        var worlds = GraphicsProfiles.worlds();
        y = paragraph(graphics, x0, y, x1, "Saves and servers with their own settings. Forgetting one makes it "
            + "follow All worlds again. Its remembered distant terrain is kept.");
        if (worlds.isEmpty()) {
            rounded(graphics, x0, y, x1, y + 34, CARD);
            graphics.centeredText(font, "No world has its own settings yet", (x0 + x1) / 2, y + 13, MUTED);
            return y + 40;
        }
        var active = GraphicsProfiles.active(minecraft);
        if (forgetting != null && System.nanoTime() - forgettingSince > 3_000_000_000L) {
            forgetting = null;
        }
        for (String world : worlds) {
            boolean server = world.startsWith("server:");
            String name = world.substring(world.indexOf(':') + 1);
            boolean current = active != null && active.world().equals(world);
            String summary = profileSummary(world);
            var summaryLines = font.split(Component.literal(summary), x1 - x0 - 110);
            int height = 26 + summaryLines.size() * 10;
            boolean hover = inside(x0, y, x1, y + height, true);
            rounded(graphics, x0, y, x1, y + height, hover ? CARD_HOVER : CARD);
            int tagRight = chipLeft(graphics, x0 + 10, y + 6, server ? "Server" : "Save", server ? 0xFF7FB3FF : GOOD);
            String title = font.plainSubstrByWidth(name, x1 - tagRight - 100);
            graphics.text(font, title, tagRight + 6, y + 9, TEXT, false);
            if (current) {
                graphics.text(font, "current", tagRight + 12 + font.width(title), y + 9, ACCENT_LIGHT, false);
            }
            int lineY = y + 22;
            for (var line : summaryLines) {
                graphics.text(font, line, x0 + 10, lineY, MUTED, false);
                lineY += 10;
            }
            boolean confirming = world.equals(forgetting);
            String label = confirming ? "Confirm" : "Forget";
            int bx1 = x1 - 8;
            int bx0 = bx1 - Math.max(56, font.width(label) + 16);
            int by = y + (height - 16) / 2;
            boolean buttonHover = inside(bx0, by, bx1, by + 16, true);
            rounded(graphics, bx0, by, bx1, by + 16, confirming ? (buttonHover ? 0xFFE0707A : 0xFFC4505C)
                : buttonHover ? CONTROL_HOVER : CONTROL);
            graphics.centeredText(font, label, (bx0 + bx1) / 2, by + 4, TEXT);
            controlName = label + " settings for " + name;
            hit(bx0, by, bx1, by + 16, true, (mx, my) -> {
                if (world.equals(forgetting)) {
                    forgetting = null;
                    GraphicsProfiles.forget(world);
                } else {
                    forgetting = world;
                    forgettingSince = System.nanoTime();
                }
            });
            y += height + 6;
        }
        return y;
    }

    /** Draws a small label starting at {@code left} and returns its right edge. */
    private int chipLeft(GuiGraphicsExtractor graphics, int left, int y, String text, int color) {
        int right = left + font.width(text) + 10;
        rounded(graphics, left, y, right, y + 13, 0xFF15101F);
        graphics.text(font, text, left + 5, y + 3, color, false);
        return right;
    }

    private static String profileSummary(String world) {
        var parts = new ArrayList<String>();
        for (var setting : Setting.values()) {
            for (var entry : GraphicsProfiles.chosen(setting, world).entrySet()) {
                String key = entry.getKey();
                String where = key.equals(world) ? "" : " in " + shortDimension(key.substring(world.length() + 1));
                String what = switch (setting) {
                    case RENDER_LIMIT -> "Limit " + format(setting, entry.getValue()).toLowerCase(Locale.ROOT);
                    case DISTANT_TERRAIN -> "Distant terrain " + format(setting, entry.getValue()).toLowerCase(Locale.ROOT);
                    case UPSCALING, UPSCALE_QUALITY -> format(setting, entry.getValue());
                    case FRAME_GENERATION -> "Frame gen " + format(setting, entry.getValue());
                    case REFLEX -> "Reflex " + format(setting, entry.getValue());
                };
                parts.add(what + where);
            }
        }
        if (GraphicsProfiles.backgroundGeneration(world)) {
            parts.add("Generates distant terrain");
        }
        return parts.isEmpty() ? "No settings" : String.join(" · ", parts);
    }

    private static String shortDimension(String id) {
        return switch (id) {
            case "minecraft:overworld" -> "Overworld";
            case "minecraft:the_nether" -> "Nether";
            case "minecraft:the_end" -> "End";
            default -> id.substring(id.indexOf(':') + 1).replace('_', ' ');
        };
    }

    private int drawAbout(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        rounded(graphics, x0, y, x1, y + 58, CARD);
        graphics.fillGradient(x0 + 1, y + 1, x1 - 1, y + 57, 0x30A36BFF, 0x006A35C9);
        CrystalIcon.draw(graphics, x0 + 10, y + 11, 36);
        var name = Component.literal("Amethyst Renderer").withStyle(ChatFormatting.BOLD);
        graphics.text(font, name, x0 + 52, y + 14, TEXT, false);
        graphics.text(font, font.plainSubstrByWidth("Version " + version(), x1 - x0 - 57), x0 + 52, y + 26, MUTED, false);
        graphics.text(font, "Minecraft " + SharedConstants.getCurrentVersion().name(), x0 + 52, y + 38, ACCENT_LIGHT, false);
        y += 58 + gap(8);

        y = heading(graphics, x0, y, "Made by Abyssal Echoes");
        y = statusRow(graphics, x0, y, x1, "Founder", "Armazi", ACCENT_LIGHT);
        y = statusRow(graphics, x0, y, x1, "Co-Founder", "Neverite", ACCENT_LIGHT);
        y = legacy ? heading(graphics, x0, y + LEGACY_GAP, "System") : y + 6;
        var profile = GraphicsProfiles.active(minecraft);
        y = statusRow(graphics, x0, y, x1, "Graphics API", TerrainBatches.isVulkan() ? "Vulkan" : "OpenGL",
            TerrainBatches.isVulkan() ? GOOD : WARN);
        y = statusRow(graphics, x0, y, x1, "Profile", profile == null ? "Not in a world" : worldName(profile),
            profile == null ? MUTED : TEXT);
        if (profile != null) {
            y = statusRow(graphics, x0, y, x1, "Render distance",
                minecraft.options.getEffectiveRenderDistance() + " chunks", TEXT);
            int far = GraphicsProfiles.farDistance();
            y = statusRow(graphics, x0, y, x1, "Distant terrain", format(Setting.DISTANT_TERRAIN, far),
                far == 0 ? MUTED : TEXT);
        }
        y = statusRow(graphics, x0, y, x1, "World resolution", DlssProfiles.running(), TEXT);
        y = statusRow(graphics, x0, y, x1, "Hidden face culling", DirectionalTerrain.ENABLED ? "On" : "Off",
            DirectionalTerrain.ENABLED ? TEXT : MUTED);
        y = statusRow(graphics, x0, y, x1, "Texture sampling", capitalize(TerrainSampling.mode()), TEXT);
        return y + 4;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Rows

    private interface Body {
        /** Draws the control between the two x positions, starting at y, and returns its height. */
        int draw(int x0, int y, int x1);
    }

    /** Whether search leaves this row out. */
    private boolean hides(Component title, String description) {
        if (!filtering) return false;
        if (!matches(title.getString() + " " + description)) return true;
        matched++;
        return false;
    }

    /** A card with a title and description on the left and a control on the right. */
    private int card(GuiGraphicsExtractor graphics, int x0, int y, int x1, Component title, String description,
            int controlHeight, int minControlWidth, Body body) {
        if (hides(title, description)) return y;
        int width = x1 - x0;
        controlName = title.getString();
        int controlWidth = Math.clamp(width * 2 / 5, minControlWidth, Math.max(minControlWidth, 192));
        boolean stack = width - controlWidth - 30 < Math.max(108, font.width(title));
        if (stack) controlWidth = width - 20;
        int textWidth = stack ? width - 20 : width - controlWidth - 32;
        var lines = font.split(Component.literal(description), textWidth);
        int textHeight = 14 + lines.size() * 11;
        int height = (stack ? textHeight + controlHeight + 5 : Math.max(textHeight, controlHeight)) + 15;
        int controlTop = stack ? y + 12 + textHeight : y + (height - controlHeight) / 2;
        boolean hover = inside(x0, y, x1, y + height, true);
        rounded(graphics, x0, y, x1, y + height, hover ? CARD_HOVER : CARD);
        graphics.text(font, title, x0 + 10, y + 8, TEXT, false);
        int lineY = y + 22;
        for (var line : lines) {
            graphics.text(font, line, x0 + 10, lineY, MUTED, false);
            lineY += 11;
        }
        body.draw(x1 - controlWidth - 10, controlTop, x1 - 10);
        return y + height + 6;
    }

    private int sliderRow(GuiGraphicsExtractor graphics, int x0, int y, int x1, String title, String description,
            Setting setting, int steps, IntUnaryOperator toIndex,
            IntUnaryOperator fromIndex) {
        String key = key();
        Integer own = key == null ? null : GraphicsProfiles.configured(setting, key);
        int shown = GraphicsProfiles.inherited(setting, key);
        boolean inheriting = own == null && scope != Scope.DEFAULTS;
        int reset = removable(key, own) ? 14 : 0;
        if (legacy) {
            var name = Component.literal(title);
            if (hides(name, description)) return y;
            legacyRow(graphics, x0, y, x1, name, inheriting ? description + INHERITED : description, key != null);
            controlName = title;
            legacySlider(graphics, x1, y, format(setting, shown), toIndex.applyAsInt(shown), steps, inheriting,
                key != null, index -> GraphicsProfiles.set(setting, key, fromIndex.applyAsInt(index)));
            legacyReset(graphics, x0, y, title, setting, key, own);
            return y + LEGACY_HEIGHT;
        }
        return card(graphics, x0, y, x1, titleWithState(title, inheriting), description, 22 + reset, 96, (cx0, cy, cx1) -> {
            int height = slider(graphics, cx0, cy, cx1, format(setting, shown), toIndex.applyAsInt(shown), steps,
                inheriting, key != null, index -> GraphicsProfiles.set(setting, key, fromIndex.applyAsInt(index)));
            return height + resetLink(graphics, cx1, cy + height + 4, setting, key, own);
        });
    }

    private int choiceRow(GuiGraphicsExtractor graphics, int x0, int y, int x1, String title, String description,
            Setting setting, String[] labels, boolean enabled) {
        String key = key();
        Integer own = key == null ? null : GraphicsProfiles.configured(setting, key);
        int shown = GraphicsProfiles.inherited(setting, key);
        boolean inheriting = own == null && scope != Scope.DEFAULTS;
        int bottom = labelsRow(graphics, x0, y, x1, legacy ? Component.literal(title) : titleWithState(title, inheriting),
            legacy && inheriting ? description + INHERITED : description, labels, shown, inheriting ? shown : -1,
            enabled && key != null, removable(key, own) ? 14 : 0, index -> GraphicsProfiles.set(setting, key, index),
            (cx1, cy) -> resetLink(graphics, cx1, cy, setting, key, own));
        if (legacy && bottom > y) legacyReset(graphics, x0, y, title, setting, key, own);
        return bottom;
    }

    private static final String INHERITED = " Follows the level above until you change it.";

    private interface Below {
        int draw(int right, int y);
    }

    /** A row with a few named choices; {@code below} draws under them and takes {@code extra} pixels. */
    private int labelsRow(GuiGraphicsExtractor graphics, int x0, int y, int x1, Component title, String description,
            String[] labels, int selected, int ghost, boolean enabled, int extra, IntConsumer change, Below below) {
        if (legacy) {
            if (hides(title, description)) return y;
            legacyRow(graphics, x0, y, x1, title, description, enabled);
            controlName = title.getString() + " " + labels[selected];
            legacyValue(graphics, x0, y, x1, labels[selected], ghost >= 0, enabled,
                direction -> change.accept(Math.floorMod(selected + direction, labels.length)));
            return y + LEGACY_HEIGHT;
        }
        int choiceWidth = 4;
        for (String label : labels) {
            choiceWidth += font.width(label) + 10;
        }
        return card(graphics, x0, y, x1, title, description, 18 + extra, Math.max(96, choiceWidth), (cx0, cy, cx1) -> {
            int height = segmented(graphics, cx0, cy, cx1, labels, selected, ghost, enabled, change);
            return height + (below == null ? 0 : below.draw(cx1, cy + height + 4));
        });
    }

    /** A choice across the whole width, with a heading above and what the chosen one does below. */
    private int choice(GuiGraphicsExtractor graphics, int x0, int y, int x1, String title, String help,
            String[] labels, int selected, boolean enabled, IntConsumer change) {
        if (legacy || filtering) {
            return labelsRow(graphics, x0, y, x1, Component.literal(title), help, labels, Math.max(0, selected), -1,
                enabled, 0, change, null);
        }
        y = heading(graphics, x0, y, title);
        controlName = title;
        y += segmented(graphics, x0, y, x1, labels, selected, -1, enabled, change) + 5;
        for (var line : font.split(Component.literal(help), x1 - x0 - 4)) {
            graphics.text(font, line, x0 + 2, y, MUTED, false);
            y += 11;
        }
        return y + 6;
    }

    /** In the legacy menu a setting changed at this level has its undo next to its name. */
    private void legacyReset(GuiGraphicsExtractor graphics, int x0, int y, String title, Setting setting, String key,
            Integer own) {
        if (!removable(key, own)) return;
        int left = x0 + 12 + font.width(title);
        int right = left + font.width("Reset");
        boolean hover = inside(left - 2, y, right + 2, y + LEGACY_HEIGHT, true);
        graphics.text(font, "Reset", left, y + 5, hover ? ACCENT_LIGHT : DIM, false);
        controlName = "Reset " + title;
        hit(left - 2, y, right + 2, y + LEGACY_HEIGHT, true,
            (mx, my) -> GraphicsProfiles.set(setting, key, scope == Scope.DEFAULTS ? Integer.valueOf(0) : null));
    }

    private int toggleRow(GuiGraphicsExtractor graphics, int x0, int y, int x1, String title, String description,
            boolean on, boolean enabled, Runnable flip) {
        var name = Component.literal(title);
        if (hides(name, description)) return y;
        if (legacy) {
            legacyRow(graphics, x0, y, x1, name, description, enabled);
            controlName = title + (on ? " on" : " off");
            checkbox(graphics, x0, y, x1, on, enabled, flip);
            return y + LEGACY_HEIGHT;
        }
        int bottom = card(graphics, x0, y, x1, Component.literal(title), description, 14, 54, (cx0, cy, cx1) -> {
            controlName = title + (on ? " on" : " off");
            drawSwitch(graphics, cx1, cy, title, on, enabled, flip);
            return 14;
        });
        if (enabled) expandLastHit(x0, y, x1, bottom - 6);
        return bottom;
    }

    private void expandLastHit(int x0, int y0, int x1, int y1) {
        int i = drawing.size() - 1;
        drawing.set(i, new Hit(x0, y0, x1, y1, true, drawing.get(i).control));
    }

    private int statusRow(GuiGraphicsExtractor graphics, int x0, int y, int x1, String label, String value,
            int color) {
        if (filtering) return y;
        if (legacy) {
            legacyRow(graphics, x0, y, x1, Component.literal(label), null, true);
            String text = font.plainSubstrByWidth(value, (x1 - x0) * 3 / 5);
            graphics.text(font, text, x1 - 6 - font.width(text), y + 5, color, false);
            return y + LEGACY_HEIGHT;
        }
        graphics.fill(x0, y + 14, x1, y + 15, 0xFF221933);
        graphics.text(font, label, x0 + 2, y + 3, MUTED, false);
        String shown = font.plainSubstrByWidth(value, (x1 - x0) / 2);
        graphics.text(font, shown, x1 - 2 - font.width(shown), y + 3, color, false);
        return y + 17;
    }

    private int notice(GuiGraphicsExtractor graphics, int x0, int y, int x1, String title, String text, int color) {
        if (filtering) return y;
        var lines = font.split(Component.literal(text), x1 - x0 - 20);
        int height = 22 + lines.size() * 10;
        rounded(graphics, x0, y, x1, y + height, 0xFF1A1426);
        graphics.fill(x0, y + 2, x0 + 2, y + height - 2, color);
        graphics.text(font, title, x0 + 10, y + 7, color, false);
        int lineY = y + 19;
        for (var line : lines) {
            graphics.text(font, line, x0 + 10, lineY, MUTED, false);
            lineY += 10;
        }
        return y + height + 6;
    }

    private int vulkanNotice(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        if (TerrainBatches.isVulkan()) {
            return y;
        }
        return notice(graphics, x0, y, x1, "OpenGL is active",
            "Amethyst only renders with Vulkan. Choose Vulkan as the graphics API in Video Settings and "
                + "restart. You can still edit these settings.", WARN);
    }

    /** The selector for which profile is being edited, and a line saying what it inherits from. */
    private int drawScope(GuiGraphicsExtractor graphics, int x0, int y, int x1) {
        if (filtering) return y;
        var profile = GraphicsProfiles.active(minecraft);
        if (profile == null && scope != Scope.DEFAULTS) {
            scope = Scope.DEFAULTS;
        }
        var scopes = Scope.values();
        String[] labels = new String[scopes.length];
        for (int i = 0; i < scopes.length; i++) {
            labels[i] = scopes[i].label;
        }
        int width = x1 - x0;
        int segment = width / scopes.length;
        rounded(graphics, x0, y, x1, y + 20, 0xFF120C1D);
        for (int i = 0; i < scopes.length; i++) {
            var option = scopes[i];
            int sx0 = x0 + 2 + i * segment;
            int sx1 = i == scopes.length - 1 ? x1 - 2 : sx0 + segment - 2;
            boolean available = option == Scope.DEFAULTS || profile != null;
            boolean active = option == scope;
            boolean hover = available && inside(sx0, y + 2, sx1, y + 18, true);
            if (active) {
                rounded(graphics, sx0, y + 2, sx1, y + 18, ACCENT_DEEP);
                graphics.fill(sx0 + 1, y + 2, sx1 - 1, y + 3, 0x60FFFFFF);
            } else if (hover) {
                rounded(graphics, sx0, y + 2, sx1, y + 18, 0xFF221838);
            }
            String label = font.plainSubstrByWidth(labels[i], sx1 - sx0 - 6);
            graphics.centeredText(font, label, (sx0 + sx1) / 2, y + 6, active ? TEXT : available ? MUTED : DIM);
            if (available) {
                controlName = "Edit " + option.label;
                hit(sx0, y + 2, sx1, y + 18, true, (mx, my) -> scope = option);
            }
        }
        y += legacy ? 20 : 25;
        String line = switch (scope) {
            case DEFAULTS -> profile == null ? "Every world starts with these. Join a world to give it its own."
                : ownSettings(profile) ? worldName(profile) + " has settings of its own, which come before these."
                : "Every world starts with these, unless it chooses its own.";
            case WORLD -> "Editing " + worldName(profile) + ". Unchanged settings follow All worlds.";
            case DIMENSION -> "Editing " + dimensionName(profile) + " in " + worldName(profile)
                + ". Unchanged settings follow This world.";
        };
        return paragraph(graphics, x0, y, x1, line);
    }

    /** Whether this world or the dimension chose any setting itself. */
    private static boolean ownSettings(GraphicsProfiles.Profile profile) {
        for (var setting : Setting.values()) {
            if (GraphicsProfiles.configured(setting, profile.world()) != null
                    || GraphicsProfiles.configured(setting, profile.dimension()) != null) return true;
        }
        return false;
    }

    /** Small print. The legacy menu puts it on a row's background, as the world shows behind it. */
    private int paragraph(GuiGraphicsExtractor graphics, int x0, int y, int x1, String text) {
        var lines = font.split(Component.literal(text), x1 - x0 - (legacy ? 12 : 0));
        if (legacy) {
            graphics.fill(x0, y, x1, y + lines.size() * 10 + 8, LEGACY_ROW);
            y += 5;
        }
        for (var line : lines) {
            graphics.text(font, line, x0 + (legacy ? 6 : 1), y, legacy ? MUTED : DIM, false);
            y += 10;
        }
        return y + (legacy ? 3 + LEGACY_GAP : 6);
    }

    /** The space before a new group: the legacy menu has one size for all of them. */
    private int gap(int modern) {
        return legacy ? LEGACY_GAP : modern;
    }

    /** Extra space inside a group, which the legacy menu's rows do without. */
    private int within(int modern) {
        return legacy ? 0 : modern;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Controls

    private int slider(GuiGraphicsExtractor graphics, int x0, int y, int x1, String value, int index, int steps,
            boolean inheriting, boolean enabled, IntConsumer change) {
        if (legacy) return legacySlider(graphics, x1, y, value, index, steps, inheriting, enabled, change);
        graphics.text(font, value, x1 - font.width(value), y, inheriting ? MUTED : ACCENT_LIGHT, false);
        int trackY = y + 15;
        int knobX = x0 + 3 + Math.round((x1 - x0 - 6) * (index / (float) steps));
        boolean hover = enabled && inside(x0 - 2, trackY - 6, x1 + 2, trackY + 8, true);
        rounded(graphics, x0, trackY, x1, trackY + 3, CONTROL);
        rounded(graphics, x0, trackY, Math.max(x0 + 2, knobX), trackY + 3,
            !enabled ? DIM : inheriting ? 0xFF5E4A85 : ACCENT);
        // Ticks at every quarter help with judging the position.
        for (int tick = 1; tick < 4; tick++) {
            int tickX = x0 + (x1 - x0) * tick / 4;
            graphics.fill(tickX, trackY + 5, tickX + 1, trackY + 7, 0xFF3A2D52);
        }
        int knobColor = !enabled ? DIM : inheriting ? MUTED : hover ? 0xFFFFFFFF : TEXT;
        rounded(graphics, knobX - 3, trackY - 4, knobX + 3, trackY + 7, knobColor);
        if (!inheriting && enabled) {
            graphics.fill(knobX - 1, trackY - 2, knobX + 1, trackY + 5, ACCENT);
        }
        if (enabled) {
            controlName += " " + value;
            hit(x0 - 2, trackY - 7, x1 + 2, trackY + 9, true, new Control() {
                public boolean isSlider() { return true; }

                @Override
                public void press(double mx, double my) {
                    drag(mx, my);
                }

                @Override
                public void drag(double mx, double my) {
                    change.accept(Math.clamp(Math.round((float) ((mx - x0 - 3) / (x1 - x0 - 6) * steps)), 0, steps));
                }

                @Override
                public boolean scroll(int direction) {
                    change.accept(Math.clamp(index + direction, 0, steps));
                    return true;
                }
            });
        }
        return 22;
    }

    /**
     * Draws buttons in a row. {@code ghost} marks an inherited choice, which is outlined instead of filled.
     */
    private int segmented(GuiGraphicsExtractor graphics, int x0, int y, int x1, String[] labels, int selected,
            int ghost, boolean enabled, IntConsumer change) {
        int count = labels.length;
        rounded(graphics, x0, y, x1, y + 18, 0xFF120C1D);
        int available = x1 - x0 - 4;
        int required = 0;
        for (String label : labels) required += font.width(label) + 6;
        int next = x0 + 2;
        for (int i = 0; i < count; i++) {
            int sx0 = next;
            int share = font.width(labels[i]) + 6;
            int width = available >= required ? share + (available - required) / (count - i)
                : available * share / required;
            available -= width;
            required -= share;
            next += width;
            int sx1 = i == count - 1 ? x1 - 2 : next - 1;
            boolean active = i == selected;
            boolean hover = enabled && inside(sx0, y + 2, sx1, y + 16, true);
            if (active && ghost == i) {
                rounded(graphics, sx0, y + 2, sx1, y + 16, 0xFF2E2345);
                graphics.outline(sx0, y + 2, sx1 - sx0, 14, 0xFF5B4682);
            } else if (active) {
                rounded(graphics, sx0, y + 2, sx1, y + 16, enabled ? ACCENT_DEEP : 0xFF3A3150);
            } else if (hover) {
                rounded(graphics, sx0, y + 2, sx1, y + 16, 0xFF221838);
            }
            String label = font.plainSubstrByWidth(labels[i], sx1 - sx0 - 4);
            int color = !enabled ? DIM : active && ghost != i ? TEXT : active || hover ? ACCENT_LIGHT : MUTED;
            graphics.centeredText(font, label, (sx0 + sx1) / 2, y + 5, color);
            int choice = i;
            if (enabled) {
                var name = controlName;
                controlName = name + " " + labels[choice] + (active ? " selected" : "");
                hit(sx0, y + 2, sx1, y + 16, true, (mx, my) -> change.accept(choice));
                controlName = name;
            }
        }
        return 18;
    }

    /** Offers to undo a choice made at this level. Returns the height used. */
    private int resetLink(GuiGraphicsExtractor graphics, int right, int y, Setting setting, String key, Integer own) {
        if (!removable(key, own)) {
            return 0;
        }
        String label = scope == Scope.DEFAULTS ? "Reset" : "Use " + (scope == Scope.WORLD ? "All worlds"
            : "This world");
        controlName = label;
        int left = right - font.width(label);
        boolean hover = inside(left - 2, y - 2, right + 2, y + 10, true);
        graphics.text(font, label, left, y, hover ? ACCENT_LIGHT : DIM, false);
        if (hover) {
            graphics.fill(left, y + 9, right, y + 10, ACCENT_LIGHT);
        }
        hit(left - 2, y - 2, right + 2, y + 10, true,
            (mx, my) -> GraphicsProfiles.set(setting, key, scope == Scope.DEFAULTS ? Integer.valueOf(0) : null));
        return 12;
    }

    private boolean removable(String key, Integer own) {
        return key != null && own != null && (scope != Scope.DEFAULTS || own != 0);
    }

    private void button(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, String label,
            boolean primary, Control action) {
        boolean clipped = inContent;
        controlName = label.equals("-") ? "Smaller menu" : label.equals("+") ? "Larger menu" : label;
        boolean hover = inside(x0, y0, x1, y1, clipped);
        int fill = primary ? hover ? 0xFFB487FF : ACCENT : hover ? CONTROL_HOVER : CONTROL;
        rounded(graphics, x0, y0, x1, y1, fill);
        graphics.fill(x0 + 1, y0, x1 - 1, y0 + 1, 0x50FFFFFF);
        graphics.text(font, label, (x0 + x1 - font.width(label)) / 2, (y0 + y1) / 2 - 4,
            primary ? 0xFF1A0E2E : TEXT, false);
        hit(x0, y0, x1, y1, clipped, action);
    }

    private Component titleWithState(String title, boolean inheriting) {
        var text = Component.literal(title);
        if (inheriting) {
            text.append(Component.literal("  inherited").withStyle(style -> style.withColor(DIM & 0xFFFFFF)));
        }
        return text;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Shapes

    static void rounded(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, int color) {
        if (x1 - x0 < 3 || y1 - y0 < 3) {
            graphics.fill(x0, y0, x1, y1, color);
            return;
        }
        graphics.fill(x0 + 1, y0, x1 - 1, y0 + 1, color);
        graphics.fill(x0, y0 + 1, x1, y1 - 1, color);
        graphics.fill(x0 + 1, y1 - 1, x1 - 1, y1, color);
    }

    static void drawLogo(GuiGraphicsExtractor graphics, int x, int y, int scale) {
        for (int row = 0; row < LOGO.length; row++) {
            String line = LOGO[row];
            for (int column = 0; column < line.length(); column++) {
                int color = switch (line.charAt(column)) {
                    case 'H' -> 0xFFEBDDFF;
                    case 'T' -> 0xFFC79DFF;
                    case 'S' -> 0xFFFFFFFF;
                    case 'E' -> 0xFFDCC4FF;
                    case 'L' -> 0xFF9457F0;
                    case 'l' -> 0xFFAD7CF5;
                    case 'R' -> 0xFF5A27AE;
                    case 'r' -> 0xFF7340C8;
                    default -> 0;
                };
                if (color != 0) {
                    int px = x + column * scale;
                    int py = y + row * scale;
                    graphics.fill(px, py, px + scale, py + scale, color);
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Input

    private void hit(int x0, int y0, int x1, int y1, boolean clipped, Control control) {
        descriptions.add(controlName);
        drawing.add(new Hit(x0, y0, x1, y1, clipped, control));
    }

    private boolean inside(int x0, int y0, int x1, int y1, boolean clipped) {
        return mouseX >= x0 && mouseY >= y0 && mouseX < x1 && mouseY < y1
            && (!clipped || mouseX >= clipX0 && mouseY >= clipY0 && mouseX < clipX1 && mouseY < clipY1);
    }

    private Hit find(double x, double y) {
        for (int i = hits.size() - 1; i >= 0; i--) {
            var hit = hits.get(i);
            boolean visible = !hit.clipped || x >= clipX0 && y >= clipY0 && x < clipX1 && y < clipY1;
            if (visible && hit.contains(x, y)) {
                return hit;
            }
        }
        return null;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && layout != null) {
            double x = event.x() / layout.zoom(), y = event.y() / layout.zoom();
            focus = -1;
            setSearchFocus(false);
            var target = find(x, y);
            if (target != null) {
                dragged = target.control;
                dragged.press(x, y);
                minecraft.getSoundManager().play(GameGui.click(1.0F, 0.35F));
                return true;
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (dragged != null && layout != null) {
            dragged.drag(event.x() / layout.zoom(), event.y() / layout.zoom());
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (dragged != null) {
            dragged.release();
            dragged = null;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        if (layout == null) return false;
        x /= layout.zoom();
        y /= layout.zoom();
        if (x >= clipX0 && x < clipX1 && y >= clipY0 && y < clipY1) {
            // Scrolling through a long list must not accidentally change settings.
            if (maxScroll() == 0) {
                var hit = find(x, y);
                if (hit != null && scrollY != 0 && hit.control.scroll(scrollY > 0 ? 1 : -1)) return true;
            }
            focus = -1;
            scroll = Math.clamp(scroll - (int) Math.round(scrollY * 26), 0, maxScroll());
            hoverStart = lastFrame;
            return true;
        }
        return false;
    }

    @Override
    public Component getNarrationMessage() {
        String name = searching ? "Search settings " + query
            : focus >= 0 && focus < descriptions.size() ? descriptions.get(focus) : page.label;
        return Component.literal("Amethyst Renderer. " + name);
    }

    private void focusControl(int index) {
        if (focusCount == 0 || hits.size() < focusCount) return;
        setSearchFocus(false);
        focus = Math.floorMod(index, focusCount);
        var target = hits.get(focus);
        if (target.clipped) {
            int delta = target.y0 < clipY0 + 5 ? target.y0 - clipY0 - 5
                : Math.max(0, target.y1 + 5 - clipY1);
            scroll = Math.clamp(view + delta, 0, maxScroll());
        }
        scheduleNarration();
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (!searching) return super.charTyped(event);
        if (event.isAllowedChatCharacter() && query.length() < 64) setQuery(query + event.codepointAsString());
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        boolean ctrl = event.hasControlDownWithQuirk();
        if (ctrl && (key == InputConstants.KEY_F || event.shortcutKey() == InputConstants.KEYCODE_F)) {
            beginSearch();
            return true;
        }
        if (ctrl && key == InputConstants.KEY_TAB) {
            var pages = Page.values();
            openPage(pages[Math.floorMod(page.ordinal() + (event.hasShiftDown() ? -1 : 1), pages.length)]);
            return true;
        }
        if (key == InputConstants.KEY_ESCAPE && (searching || !query.isEmpty())) {
            clearSearch();
            return true;
        }
        if (searching) {
            if (event.isPaste()) {
                String text = (query + minecraft.keyboardHandler.getClipboard()).replaceAll("[\\p{Cntrl}§]", "");
                setQuery(text.substring(0, text.offsetByCodePoints(0, Math.min(64, text.codePointCount(0, text.length())))));
            } else if (key == InputConstants.KEY_BACKSPACE && !query.isEmpty()) {
                setQuery(ctrl ? "" : query.substring(0, query.offsetByCodePoints(query.length(), -1)));
            } else if (key == InputConstants.KEY_TAB || event.isDown() || key == InputConstants.KEY_RETURN) {
                focusControl(firstContent);
            }
            return true;
        }
        if (key == InputConstants.KEY_TAB || event.isUp() || event.isDown()) {
            int d = event.isUp() || key == InputConstants.KEY_TAB && event.hasShiftDown() ? -1 : 1;
            focusControl(focus < 0 ? (d < 0 ? focusCount - 1 : firstContent) : focus + d);
            return true;
        }
        if (key == InputConstants.KEY_PAGEDOWN || key == InputConstants.KEY_PAGEUP ||
                key == InputConstants.KEY_HOME || key == InputConstants.KEY_END) {
            focus = -1;
            if (key == InputConstants.KEY_HOME || key == InputConstants.KEY_END) {
                scroll = key == InputConstants.KEY_HOME ? 0 : maxScroll();
            } else if (layout != null) {
                scroll = Math.clamp(scroll + (key == InputConstants.KEY_PAGEDOWN ? 1 : -1) * layout.pageStep(), 0, maxScroll());
            }
            return true;
        }
        if (focus >= 0 && focus < hits.size()) {
            var target = hits.get(focus);
            if (event.isLeft() || event.isRight()) {
                int d = event.isRight() ? 1 : -1;
                if (!target.control.scroll(d)) focusControl(focus + d);
                return true;
            }
            if (event.isSelection() || event.isConfirmation() || key == InputConstants.KEY_SPACE) {
                // Sliders respond to arrows. Enter should never reset them to their midpoint.
                if (!target.control.isSlider()) {
                    target.control.press((target.x0 + target.x1) / 2.0, (target.y0 + target.y1) / 2.0);
                    target.control.release();
                }
                return true;
            }
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean isPauseScreen() {
        return parent == null || parent.isPauseScreen();
    }

    // ---------------------------------------------------------------------------------------------------------
    // Text

    private String key() {
        var profile = GraphicsProfiles.active(minecraft);
        return switch (scope) {
            case DEFAULTS -> GraphicsProfiles.DEFAULTS;
            case WORLD -> profile == null ? null : profile.world();
            case DIMENSION -> profile == null ? null : profile.dimension();
        };
    }

    private static String format(Setting setting, int value) {
        return switch (setting) {
            case RENDER_LIMIT -> value == 0 ? "No limit" : value + " chunks";
            case DISTANT_TERRAIN -> value == 0 ? "Off" : value >= GraphicsProfiles.WHOLE_WORLD ? "Whole world"
                : value + " chunks";
            case UPSCALING -> DlssProfiles.METHODS[value];
            case UPSCALE_QUALITY -> DlssProfiles.QUALITIES[value];
            case FRAME_GENERATION -> DlssProfiles.GENERATORS[value];
            case REFLEX -> DlssProfiles.LATENCY[value];
        };
    }

    private String worldName(GraphicsProfiles.Profile profile) {
        if (profile.singleplayer()) {
            var server = minecraft.getSingleplayerServer();
            if (server != null) {
                return server.getWorldData().getLevelName();
            }
            return profile.world().substring("save:".length());
        }
        var server = minecraft.getCurrentServer();
        return server != null && !server.name.isBlank() ? server.name : profile.world().substring("server:".length());
    }

    private String dimensionName(GraphicsProfiles.Profile profile) {
        if (minecraft.level == null) {
            return "this dimension";
        }
        var id = minecraft.level.dimension().identifier();
        return switch (id.toString()) {
            case "minecraft:overworld" -> "the Overworld";
            case "minecraft:the_nether" -> "the Nether";
            case "minecraft:the_end" -> "the End";
            default -> capitalize(id.getPath().replace('_', ' '));
        };
    }

    private static String capitalize(String text) {
        return text.isEmpty() ? text : text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
    }

    private static boolean forcedCulling() {
        return System.getProperty("amethyst.disableDirectionalTerrain") != null;
    }

    static String version() {
        return FabricLoader.getInstance().getModContainer("amethyst_renderer")
            .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("dev");
    }
}
