"""Fire Engine modules.

Split out of the single-file engine (0.4.3) following the inside
agent's own analysis. Each module is pure or explicitly parameterized:
none reads engine globals, so paths/config/token that tests and the
Android app control stay in engine.py, which re-exports the public
names for compatibility. The Android app installs this whole package
next to engine.py in /root/sandalwood/fire_engine/.
"""
