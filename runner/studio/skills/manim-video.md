---
name: manim-video
description: Mathematics, algorithms, formulas and graphs of functions that are derived step by step, with Manim.
about: Matematik ve teknik animasyonlar (3Blue1Brown tarzı)
source: browser-use/video-use, MIT
from: manim
body: yes
---
In this studio Manim draws the clips and the film puts them together:

- Write the scenes into scenes.py and render them with `film manim scenes.py SCENE`: that makes assets/manim/SCENE.mp4. Show it with `<video id="v1" class="clip" src="assets/manim/SCENE.mp4" muted data-start="0" data-duration="8" data-track-index="0">`, set the narrator to it and call finish.
- config.background_color has to be the background of the film. For an upright film set config.frame_width and config.frame_height, and the pixels to match.
- LaTeX is there for MathTex and Tex. Text() takes any font of the machine.
- Narrator, music and effects come from the film command, not from the services named below. There is no plan.md to write and no setup to run.
