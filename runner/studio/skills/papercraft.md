---
name: papercraft
description: Worlds of cut and folded paper, like a pop-up book: printed cards that rise on hinges, soft shadows, layers.
about: Kâğıt maket: katlanıp açılan karton dünyalar
source: xikhar/papercraft, MIT
from: papercraft
body: yes
---
There is no graphics card here, so the 3D kit, its harness and its lens are too slow for a film. Make the paper this way instead:

- Copy assets/lib/paperkit-2d.js and assets/lib/paper-motion.js of this skill into assets/papercraft/. The first prints a card (fibre, ink, cut edge) onto a canvas: do that once for each piece when the page loads.
- Stand the canvases up as elements in a CSS 3D room: the ground is a large printed sheet turned by rotateX, each card has transform-origin at its bottom edge and rises from rotateX(-90deg) to 0 on the timeline, back.out(1.4), one after the other. A second, blurred and dark copy of its shape lies on the ground as its shadow.
- Take the colours and the light from references/palettes.md and look.md, the shapes from references/structures.md, the movement from references/motion.md, and references/web-2d.md sections 2, 5 and 6 for the rest.

Everything about WebGL, playing, walking, capture scripts and generated pictures does not apply.
