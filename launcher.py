# Copyright (C) 2026 XM
# SPDX-License-Identifier: AGPL-3.0-or-later
# Commercial licensing: see COMMERCIAL.md

import os
import sys

if getattr(sys, "frozen", False):
    default_home = os.path.dirname(os.path.abspath(sys.executable))
    os.environ.setdefault(
        "VOICE_DEMO_HOME",
        os.environ.get("VOICE_DEMO_HOME", default_home),
    )
    if len(sys.argv) == 1:
        sys.argv += [
            "--provider", "minimax",
            "--input-name", "WO Mic",
            "--output-name", "CABLE Input",
            "--cue-name", "Monitor",
        ]

import demo

raise SystemExit(demo.main())
