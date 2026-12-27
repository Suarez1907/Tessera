---
name: scene-3d
description: Films with three.js, simulations, particles or shaders: camera, light, materials, everything drawn from the time.
about: 3B sahne, simülasyon ve üretken görüntüler (three.js)
source: heygen-com/hyperframes, Apache-2.0
from: hyperframes types/3d.md
---
There is no graphics card here: WebGL is computed by the processor. Keep a 3D scene to one hero object, a few thousand triangles, one shadow light and no post-processing passes, and draw the rest in SVG or CSS. If film shots takes longer than half a minute, the scene is too heavy.
