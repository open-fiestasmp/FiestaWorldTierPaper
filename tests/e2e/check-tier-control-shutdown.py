#!/usr/bin/env python3
"""Exercise graceful shutdown and restart with the optional tier socket enabled."""

import os
from pathlib import Path
import signal
import socket
import subprocess
import tempfile
import time


def main():
    jar = Path(os.environ["SERVER_JAR"])
    if not jar.is_absolute() or not jar.is_file():
        raise ValueError("SERVER_JAR must be an absolute path to a Paper bundler")

    with tempfile.TemporaryDirectory(prefix="fiesta-tier-shutdown-") as temporary:
        root = Path(temporary)
        server = root / "server"
        control = root / "control"
        server.mkdir()
        control.mkdir(mode=0o700)
        (control / "control.lock").touch(mode=0o600)
        (server / "eula.txt").write_text("eula=true\n")
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        (server / "server.properties").write_text(
            f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\n"
            "level-name=world\nview-distance=3\nsimulation-distance=3\n"
            "enable-query=false\nenable-rcon=false\n"
        )

        for cycle in range(2):
            log = root / f"paper-{cycle}.log"
            with log.open("w") as output:
                process = subprocess.Popen(
                    ["java", "-XX:ActiveProcessorCount=2", "-Xms512M", "-Xmx1G",
                     f"-Dfiesta.worldTier.controlDirectory={control}", "-jar", str(jar), "nogui"],
                    cwd=server, stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT,
                    text=True, start_new_session=True,
                )
                try:
                    deadline = time.monotonic() + 120
                    while time.monotonic() < deadline:
                        if process.poll() is not None:
                            raise RuntimeError(f"Paper exited before ready\n{log.read_text()[-4000:]}")
                        if (control / "control.sock").exists() and "Done (" in log.read_text():
                            break
                        time.sleep(0.2)
                    else:
                        raise TimeoutError(f"Paper did not start\n{log.read_text()[-4000:]}")
                    process.stdin.write("stop\n")
                    process.stdin.flush()
                    if process.wait(timeout=90) != 0:
                        raise RuntimeError(f"Paper failed to stop\n{log.read_text()[-4000:]}")
                    if (control / "control.sock").is_symlink() or (control / "control.sock").exists():
                        raise RuntimeError("Tier control socket survived graceful shutdown")
                finally:
                    if process.poll() is None:
                        os.killpg(process.pid, signal.SIGKILL)
                        process.wait()
                    process.stdin.close()
        print("Tier control socket removed on shutdown and reused after restart")


if __name__ == "__main__":
    main()
