"""Speaks one text for `film say`. It runs in the environment of the voices, reads an order from stdin and prints when each word is heard."""

import json
import re
import sys

import numpy
import soundfile

PAUSE = 0.32


def sentences_of(text):
    parts = re.split(r"(?<=[.!?…])\s+|\n+", text.strip())
    return [re.sub(r"\s+", " ", p).strip() for p in parts if re.search(r"\w", p)]


def spread(text, start, end):
    """Word times by their length, for a voice that does not tell them. Punctuation takes time too."""
    words = text.split()
    sizes = [len(w) + (2.5 if w[-1] in ",;:" else 0) + 1 for w in words]
    total, at, found = sum(sizes), start, []
    for word, size in zip(words, sizes):
        until = at + (end - start) * size / total
        found.append({"text": word, "start": round(at, 3), "end": round(until, 3)})
        at = until
    return found


def trimmed(wave, rate):
    """Without the silence around it, so that the times are those of the voice."""
    loud = numpy.flatnonzero(numpy.abs(wave) > 0.004)
    if loud.size == 0:
        return wave
    return wave[max(0, loud[0] - int(rate * 0.02)):loud[-1] + int(rate * 0.06)]


def speaker(order):
    """A function from a sentence to its wave, its rate and its word times where the voice knows them."""
    voice, speed = order["voice"], order["speed"]
    if voice["engine"] == "ema":
        from ema_lightning import EMA

        model = EMA(device="cpu")

        def speak(text):
            made = model.say(text, speed=speed, seed=0)
            known = [{"text": w.text, "start": float(w.start), "end": float(w.end)} for w in getattr(made, "words", None) or []]
            return numpy.asarray(made.audio, dtype="float32").squeeze(), made.sample_rate, known

        return speak
    if voice["engine"] == "seslen":
        from seslen_tts import ORAN, Seslen

        model = Seslen()
        return lambda text: (numpy.asarray(model.tum(text, ses=voice["name"], hiz=speed), dtype="float32").squeeze(), ORAN, [])
    from supertonic import TTS

    model = TTS()
    style = model.get_voice_style(voice_name=voice["name"])
    return lambda text: (numpy.asarray(model.synthesize(text, voice_style=style, lang=order["lang"], speed=1.05 * speed)[0], dtype="float32").squeeze(), model.sample_rate, [])


def main():
    order = json.loads(sys.stdin.read())
    speak = speaker(order)
    waves, sentences, words, at, rate = [], [], [], 0.0, 0
    for text in sentences_of(order["text"]):
        wave, rate, known = speak(text)
        if not known:
            wave = trimmed(wave, rate)
        length = len(wave) / rate
        sentences.append({"text": text, "start": round(at, 3), "end": round(at + length, 3)})
        if known:
            words += [dict(w, start=round(w["start"] + at, 3), end=round(w["end"] + at, 3)) for w in known]
        else:
            words += spread(text, at, at + length)
        waves += [wave, numpy.zeros(int(rate * PAUSE), "float32")]
        at += length + int(rate * PAUSE) / rate
    if not waves:
        sys.exit("There is nothing to say.")
    whole = numpy.concatenate(waves[:-1])
    soundfile.write(order["wav"], whole, rate)
    print(json.dumps({"seconds": round(len(whole) / rate, 3), "sentences": sentences, "words": words}, ensure_ascii=False))


if __name__ == "__main__":
    main()
