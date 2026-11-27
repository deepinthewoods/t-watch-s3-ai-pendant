"""Run PlatformIO with a parallel (ranged) package downloader; the stock one is limited to ~130 KB/s here."""
import sys
import threading
from concurrent.futures import ThreadPoolExecutor

import click
import requests

from platformio.package import download as dl

WORKERS = 12
PART = 8 * 1024 * 1024


def fast_start(self, with_progress=True, silent=False):
    size = self.get_size()
    url = self._http_response.url
    self._http_response.close()
    if size < 32 * 1024 * 1024:
        s = requests.get(url, stream=True)
        with open(self._destination, "wb") as fp:
            for chunk in s.iter_content(1 << 20):
                fp.write(chunk)
        return True
    with open(self._destination, "wb") as fp:
        fp.truncate(size)
    done = [0]
    lock = threading.Lock()
    last = [0]

    def fetch(start):
        end = min(start + PART, size) - 1
        for attempt in range(6):
            try:
                r = requests.get(url, headers={"Range": "bytes=%d-%d" % (start, end)}, stream=True, timeout=60)
                if r.status_code != 206:
                    raise IOError("status %d" % r.status_code)
                with open(self._destination, "r+b") as fp:
                    fp.seek(start)
                    for chunk in r.iter_content(1 << 18):
                        fp.write(chunk)
                        with lock:
                            done[0] += len(chunk)
                            pct = done[0] * 100 // size
                            if pct >= last[0] + 10:
                                last[0] = pct
                                click.echo(" %d%%" % pct, nl=False)
                return
            except Exception:
                if attempt == 5:
                    raise
    click.echo("Downloading (parallel) 0%", nl=False)
    with ThreadPoolExecutor(WORKERS) as ex:
        list(ex.map(fetch, range(0, size, PART)))
    click.echo("")
    return True


dl.FileDownloader.start = fast_start

from platformio.__main__ import main  # noqa: E402

sys.argv = ["pio"] + sys.argv[1:]
sys.exit(main())
