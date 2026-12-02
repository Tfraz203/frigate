"""Copy Frigate recording segments to a second directory."""

from __future__ import annotations

import shutil
import time
from dataclasses import dataclass, field
from pathlib import Path


@dataclass
class MirrorState:
    ok: bool = True
    target: str = ""
    pending: int = 0
    last_error: str | None = None
    last_success_epoch_ms: int | None = None
    copied_files: int = 0
    copied_names: list[str] = field(default_factory=list)

    def as_dict(self) -> dict:
        return {
            "ok": self.ok,
            "target": self.target,
            "pending": self.pending,
            "last_error": self.last_error,
            "last_success_epoch_ms": self.last_success_epoch_ms,
            "copied_files": self.copied_files,
        }


class RecordingMirror:
    def __init__(self, source: Path, dest: Path) -> None:
        self.source = source
        self.dest = dest
        self.state = MirrorState(target=str(dest))

    def scan(self) -> MirrorState:
        try:
            self.dest.mkdir(parents=True, exist_ok=True)
            if not self.source.exists():
                self.state.ok = False
                self.state.last_error = f"recordings directory missing: {self.source}"
                return self.state
            pending = 0
            for path in sorted(self.source.rglob("*")):
                if not path.is_file():
                    continue
                relative = path.relative_to(self.source)
                target = self.dest / relative
                if target.exists() and target.stat().st_size == path.stat().st_size:
                    continue
                pending += 1
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(path, target)
                self.state.copied_files += 1
                self.state.copied_names.append(str(relative))
                self.state.last_success_epoch_ms = int(time.time() * 1000)
            self.state.pending = 0
            self.state.ok = True
            self.state.last_error = None
            return self.state
        except OSError as err:
            self.state.ok = False
            self.state.last_error = str(err)
            self.state.pending = pending if "pending" in locals() else self.state.pending
            return self.state
