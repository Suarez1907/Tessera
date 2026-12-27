---
name: anidoodle
description: Films that look drawn by hand (ink, woodcut, watercolour, chalk, toy brick and 27 more), with a drawing engine of their own.
about: Elle çizilmiş gibi filmler: 32 çizim tarzı, kendi çizim motoru
source: alexgreensh/anidoodle, Apache-2.0
from: anidoodle
body: yes
---
The engine of this skill stands ready here. It draws a clip, and the film shows the clip:

1. `film doodle scaffold intro --format 16x9 --duration 12` makes the folder doodle/ with doodle/src/films/ (9x16 and 1x1 as well). The scene is a TypeScript file there: one pure function of the frame.
2. `film doodle still intro --frame 40 --out out/look.png` draws one frame; look at doodle/out/look.png with read_file.
3. `film doodle render intro` writes assets/doodle/intro.mp4. Put it into index.html as `<video id="intro" class="clip" src="assets/doodle/intro.mp4" muted data-start="0" data-duration="12" data-track-index="0">`, with narrator, music and titles as in every other film, and call finish.

Decide yourself what the text below would ask the user. Its approvals, its sound pack, its narration, its launch and ship tools and its critics are not needed: say, music and sfx of the film command make the sound. Start with references/styles/INDEX.md, the file of the style you choose, and the plate of that style in the engine, which shows how its marks are made.
