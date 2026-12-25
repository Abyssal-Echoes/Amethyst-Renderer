# Changelog

## 0.1.0-alpha.33

- Minecraft 26.4 is supported. There is a jar for each game version; its name ends in the version.
- In 26.4 the game fills and paints new chunks its own way. Amethyst still lights and decorates them on several cores.


## 0.1.0-alpha.32

### Distant terrain
- The radius can now be set up to the whole world. Past 2,048 chunks it shows the shape and colors of the land, without
  shader packs.
- Around the player it shows the real chunks before they are generated: villages, ravines and every tree where it will
  stand. They are made in memory and never saved.
- Land that is still estimated looks much more like the real one: grass, soil and rock on slopes, thin snow, kelp, and
  the trees a data pack plants.
- Clear weather no longer covers everything past a few hundred blocks in haze.

### Fixed
- The ground below the player disappeared from high up.
- Pale dashes on the sea floor where explored land ends.
