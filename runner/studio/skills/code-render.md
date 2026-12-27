---
name: code-render
description: Pictures that are computed pixel by pixel: fractals, simulations, particles, ray marching, drawn by Python or C++ into a clip.
about: Python ya da C++ ile piksel piksel çizilen sahneler
source: NVlabs/nanolize (nano-code2video), Apache-2.0
from: nano
---
For a scene that a web page cannot draw well. Read the one reference that fits: references/python2d.md (numpy, Pillow, cairo), references/cpp.md (C++17, the fastest here), references/threejs.md. moderngl and Blender are not there, and there is no graphics card.

- `film python FILE.py` runs a script with numpy, scipy, Pillow and cairo. g++ and ffmpeg are there as well.
- Write raw frames into a pipe to ffmpeg, in the size and with the 30 frames per second of the film: `ffmpeg -y -f rawvideo -pix_fmt rgb24 -s 1920x1080 -r 30 -i - -c:v libx264 -crf 16 -pix_fmt yuv420p assets/scene.mp4`. Use a process for each core.
- Test one frame first and count: a film of 20 seconds has 600 frames. A command may take ten minutes.
- Show the clip with `<video class="clip" muted ...>` in index.html; titles, narrator and music belong there, and finish makes the film.
