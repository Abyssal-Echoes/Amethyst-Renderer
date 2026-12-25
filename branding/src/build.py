"""Builds the Amethyst Renderer branding images.

Run from anywhere: python branding/src/build.py
Needs a Chromium build. Set CHROME to its path, or install Playwright's headless shell.
"""
import os
import random
import subprocess
import sys
from pathlib import Path

SRC = Path(__file__).resolve().parent
OUT = SRC.parent
HTML = OUT / "html"
LOGOS = SRC / "logos"
# The artwork: a white crystal on purple for listings, and a transparent purple crystal for the game.
LISTING_LOGO = LOGOS / "logo-modrinth.webp"
UI_LOGO = LOGOS / "logo-ui.webp"
PURPLE = (167, 89, 218)

CHROME = os.environ.get("CHROME") or str(Path.home() / "AppData/Local/ms-playwright/chromium_headless_shell-1228"
                                          "/chrome-headless-shell-win64/chrome-headless-shell.exe")

BASE_CSS = """
* { margin: 0; padding: 0; box-sizing: border-box; }
html, body { background: transparent; overflow: hidden; }
body { font-family: 'Inter', 'Segoe UI', sans-serif; color: #F3EEFF; -webkit-font-smoothing: antialiased; }
"""


def prepare_logos(images):
    """Cuts the white crystal out of the listing logo and crops both logos to their artwork."""
    from PIL import Image
    images.mkdir(parents=True, exist_ok=True)
    listing = Image.open(LISTING_LOGO).convert("RGB")
    # How far each pixel is from the purple background towards white becomes the white crystal's alpha.
    r, g, b = listing.split()
    alpha = Image.eval(g, lambda v: max(0, min(255, round((v - PURPLE[1]) * 255 / (255 - PURPLE[1])))))
    white = Image.new("RGBA", listing.size, (255, 255, 255, 0))
    white.putalpha(alpha)
    white = white.crop(white.getbbox())
    white.save(LOGOS / "crystal-white.png")
    ui = Image.open(UI_LOGO).convert("RGBA")
    ui = ui.crop(ui.getchannel("A").point(lambda v: 255 if v > 8 else 0).getbbox())
    ui.save(LOGOS / "crystal-purple.png")
    for size in (512, 256, 128):
        listing.resize((size, size), Image.LANCZOS).save(images / f"icon-{size}.png", optimize=True)
    side = max(ui.size) + 80
    square = Image.new("RGBA", (side, side), (0, 0, 0, 0))
    square.paste(ui, ((side - ui.width) // 2, (side - ui.height) // 2))
    square.resize((1024, 1024), Image.LANCZOS).save(images / "logo-1024.png", optimize=True)
    return white.size


def crystal(width, color="white"):
    name = "crystal-white.png" if color == "white" else "crystal-purple.png"
    return f'<img class="crystal" src="{(LOGOS / name).as_uri()}" style="width:{width}px">'


def banner_frame(css, body):
    w, h = 1920, 640
    purple = "#{:02X}{:02X}{:02X}".format(*PURPLE)
    return f"""<!DOCTYPE html><html><head><meta charset="utf-8"><style>{BASE_CSS}
.banner {{ width: {w}px; height: {h}px; position: relative; overflow: hidden; background: {purple}; }}
h1 {{ font-weight: 800; color: #FFFFFF; line-height: 1; }}
{css}</style></head><body><div class="banner">{body}</div></body></html>"""


def banner_page():
    """The name on the left, the logo large and cropped by the right edge."""
    return banner_frame("""
.crystal { position: absolute; right: -150px; top: -70px; display: block; }
.text { position: absolute; left: 130px; top: 0; bottom: 0; display: flex; flex-direction: column;
  justify-content: center; }
h1 { font-size: 140px; letter-spacing: -5px; line-height: 0.92; }
p { margin-top: 28px; font-size: 38px; font-weight: 600; color: rgba(255,255,255,0.85); }""",
        f'{crystal(840)}<div class="text"><h1>Amethyst<br>Renderer</h1><p>See farther.</p></div>')


def banner_centered_page():
    """The logo above the name, centred."""
    return banner_frame("""
.text { position: absolute; inset: 0; display: flex; flex-direction: column; align-items: center;
  justify-content: center; padding-bottom: 10px; }
.crystal { display: block; margin-bottom: -6px; }
h1 { font-size: 120px; letter-spacing: -3px; }""",
        f'<div class="text">{crystal(350)}<h1>Amethyst Renderer</h1></div>')


# Small line icons for the section headers, drawn on a 48 px grid.
GLYPHS = {
    "features": '<path d="M24 6 L28 19 L42 20 L31 28 L35 42 L24 34 L13 42 L17 28 L6 20 L20 19 Z"/>',
    "settings": '<line x1="8" y1="14" x2="40" y2="14"/><circle cx="18" cy="14" r="4.5" fill="#8E45C7"/>'
                '<line x1="8" y1="24" x2="40" y2="24"/><circle cx="31" cy="24" r="4.5" fill="#8E45C7"/>'
                '<line x1="8" y1="34" x2="40" y2="34"/><circle cx="22" cy="34" r="4.5" fill="#8E45C7"/>',
    "terrain": '<path d="M4 38 L4 30 L12 30 L12 22 L20 22 L20 14 L28 14 L28 24 L36 24 L36 30 L44 30 L44 38 Z"/>',
    "shaders": '<circle cx="24" cy="24" r="8"/><path d="M24 4 L24 10 M24 38 L24 44 M4 24 L10 24 M38 24 L44 24'
               ' M10 10 L14 14 M34 34 L38 38 M38 10 L34 14 M14 34 L10 38"/>',
    "upscaling": '<rect x="6" y="10" width="16" height="12" rx="2"/><rect x="18" y="18" width="24" height="20" rx="2"/>'
                 '<path d="M10 30 L10 38 L14 38 M34 6 L42 6 L42 12"/>',
    "install": '<path d="M24 6 L24 30"/><path d="M14 21 L24 31 L34 21"/><path d="M8 34 L8 42 L40 42 L40 34"/>',
    "performance": '<path d="M8 36 A18 18 0 1 1 40 36"/><path d="M24 32 L33 19"/><circle cx="24" cy="32" r="3" fill="#FFFFFF"/>',
    "compatibility": '<path d="M18 6 L18 16 M30 6 L30 16"/><path d="M12 16 L36 16 L36 24 A12 12 0 0 1 12 24 Z"/>'
                     '<path d="M24 36 L24 44"/>',
    "faq": '<circle cx="24" cy="24" r="18"/><path d="M18 19 A6 6 0 1 1 26 25 Q24 26 24 29"/>'
           '<circle cx="24" cy="35" r="1.6" fill="#FFFFFF"/>',
}


def header_page(key, title, subtitle):
    glyph = GLYPHS[key]
    return f"""<!DOCTYPE html><html><head><meta charset="utf-8"><style>{BASE_CSS}
.h {{ width: 1600px; height: 220px; border-radius: 28px; position: relative; overflow: hidden; display: flex;
  align-items: center; padding: 0 64px; gap: 44px;
  background: radial-gradient(ellipse 700px 260px at 140px 110px, #C27CF0 0%, rgba(194,124,240,0) 70%),
              linear-gradient(90deg, #A759DA 0%, #8A40C4 100%); }}
.badge {{ width: 112px; height: 112px; border-radius: 26px; display: grid; place-items: center; flex: none;
  background: rgba(255,255,255,0.14); box-shadow: inset 0 0 0 2px rgba(255,255,255,0.4); }}
.badge svg {{ stroke: #FFFFFF; stroke-width: 3.4; fill: none; stroke-linecap: round; stroke-linejoin: round; }}
h2 {{ font-size: 72px; font-weight: 800; letter-spacing: -2px; line-height: 1.05; color: #FFFFFF; }}
p {{ margin-top: 10px; font-size: 32px; font-weight: 500; color: #F1E4FF; }}
.crystal {{ position: absolute; right: 30px; top: -40px; opacity: 0.22; }}
</style></head><body><div class="h"><div class="badge"><svg viewBox="0 0 48 48" width="64" height="64">{glyph}</svg></div>
<div><h2>{title}</h2><p>{subtitle}</p></div>{crystal(380)}</div></body></html>"""


HEADERS = [
    ("features", "Features", "What Amethyst adds to Minecraft"),
    ("settings", "Settings", "One screen for every world, server and dimension"),
    ("terrain", "Distant terrain", "Up to 2048 chunks, generated in seconds"),
    ("shaders", "Shader packs", "Iris and OptiFine packs, loaded in the background"),
    ("upscaling", "Upscaling", "DLSS 4, FSR 3.1, XeSS, frame generation and Reflex"),
    ("install", "Installation", "One JAR, Fabric Loader and Vulkan"),
    ("performance", "Performance", "Measured results on real hardware"),
    ("compatibility", "Compatibility", "Mods and features that work with Amethyst"),
    ("faq", "FAQ", "Common questions"),
]


def render(html_name, page, png, width, height):
    HTML.mkdir(parents=True, exist_ok=True)
    path = HTML / html_name
    path.write_text(page, encoding="utf-8")
    png.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run([CHROME, "--headless", "--disable-gpu", "--hide-scrollbars", "--force-device-scale-factor=1",
                    "--default-background-color=00000000", f"--window-size={width},{height}",
                    f"--screenshot={png}", path.as_uri()], check=True, capture_output=True)
    print("wrote", png.relative_to(OUT.parent))


def main():
    images = OUT / "images"
    prepare_logos(images)
    render("banner.html", banner_page(), images / "banner.png", 1920, 640)
    render("banner-centered.html", banner_centered_page(), images / "banner-centered.png", 1920, 640)
    for key, title, subtitle in HEADERS:
        render(f"header-{key}.html", header_page(key, title, subtitle), images / "headers" / f"{key}.png", 1600, 220)


if __name__ == "__main__":
    sys.exit(main())
