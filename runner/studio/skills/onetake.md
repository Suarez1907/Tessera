---
name: onetake
description: Short product films in one unbroken take: every beat grows out of the one before.
about: Tek plan ürün filmi (ticari olmayan filmler için)
source: feitangyuan/onetake, PolyForm Noncommercial 1.0.0
from: onetake
named: yes
---
How to make a film whose beats grow out of each other instead of replacing each other. Read references/rhythm.md, references/composition.md and references/motion-library.md.

assets/motion.js has the moves as functions of time (window.OM). Copy it into assets/ and drive it from the timeline: `window.addEventListener("hf-seek", e => seek(e.detail.time))`, and once for time 0. The scripts for recording, rendering and checking are not here: film check, film shots and finish take their place.

It may be used for films that earn no money (PolyForm Noncommercial). If the user says that the film is for a business, say so and take another way.
