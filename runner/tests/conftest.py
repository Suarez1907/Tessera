"""pytest setup for runner sandbox server tests.

Imports ``hot_sandbox_server`` with sandboxed environment variables so the
module-level directory creation never touches ``/opt`` and no real token is
required. Must run before any test module imports the server.
"""

import os
import sys
import tempfile

_RUNNER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

if "hot_sandbox_server" not in sys.modules:
    _TMP = tempfile.mkdtemp(prefix="sandbox-tests-")
    os.environ["SANDBOX_WORK"] = os.path.join(_TMP, "work")
    os.environ["GRADLE_USER_HOME"] = os.path.join(_TMP, "gradle-home")
    os.environ["SANDBOX_TOKEN"] = ""
    if _RUNNER_DIR not in sys.path:
        sys.path.insert(0, _RUNNER_DIR)
