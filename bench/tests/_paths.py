"""Puts bench/ on sys.path so the tests can import the scripts (works with `python3 -I`)."""
import os, sys

BENCH = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if BENCH not in sys.path:
    sys.path.insert(0, BENCH)
FIXTURES = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'fixtures')
