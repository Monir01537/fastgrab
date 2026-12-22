"""Keeps yt-dlp loaded, so a lookup does not have to wait for Python to start.

Reads one JSON request per line: {"id": 1, "url": "https://...", "headers": {"Referer": "https://..."}}
Writes one JSON reply per line:  {"id": 1, "info": {...}} or {"id": 1, "error": "..."}
Arguments: yt-dlp archive, folder to unpack it in, cache folder, path of QuickJS.
"""
import io
import json
import os
import queue
import shutil
import sys
import threading
import time
import zipfile

ARCHIVE, SOURCES, CACHE, QUICKJS = sys.argv[1:5]

# Replies get a channel of their own. Anything else that prints ends up in the log.
replies = os.fdopen(os.dup(1), "w", encoding="utf-8")
os.dup2(2, 1)
reply_lock = threading.Lock()


def reply(message):
    with reply_lock:
        replies.write(json.dumps(message) + "\n")
        replies.flush()


def unpack():
    """Python only keeps compiled code for files in folders. That makes later starts much faster."""
    details = os.stat(ARCHIVE)
    target = os.path.join(SOURCES, "%d-%d" % (details.st_size, int(details.st_mtime)))
    marker = os.path.join(target, "complete")
    if not os.path.exists(marker):
        shutil.rmtree(SOURCES, ignore_errors=True)
        with zipfile.ZipFile(ARCHIVE) as archive:
            archive.extractall(target)
        open(marker, "w").close()
    return target


sys.path.insert(0, unpack())
import yt_dlp  # noqa: E402

COMMON = [
    "--ignore-config", "--quiet", "--no-warnings", "--no-playlist", "--playlist-items", "1",
    "--socket-timeout", "15", "--cache-dir", CACHE,
]
# Skips everything that is not needed to list the qualities. When that is not enough, FULL follows.
QUICK = COMMON + [
    "--extractor-args", "youtube:player_skip=webpage,configs,initial_data,js;skip=hls,dash,translated_subs",
]
FULL = COMMON + ["--js-runtimes", "quickjs:" + QUICKJS]


class Log:
    def debug(self, message):
        pass

    info = debug

    def warning(self, message):
        print("warning:", message, file=sys.stderr)

    def error(self, message):
        print("error:", message, file=sys.stderr)


def with_headers(headers):
    """Turns what a web page sent into options of yt-dlp."""
    arguments = []
    for name, value in headers.items():
        kind = name.lower()
        if kind == "user-agent":
            arguments += ["--user-agent", value]
        elif kind == "referer":
            arguments += ["--referer", value]
        elif kind != "cookie":
            arguments += ["--add-headers", name + ":" + value]
    return arguments


def cookie_file(headers, url):
    """The cookies only go to the site that set them."""
    header = next((value for name, value in headers.items() if name.lower() == "cookie"), "")
    host = url.split("://", 1)[-1].split("/", 1)[0].split("@")[-1].split(":")[0].lower()
    # A sign-in at m.example.com is also good for www.example.com.
    for start in ("www.", "m.", "web."):
        if host.startswith(start) and host.count(".") > 1:
            host = host[len(start):]
            break
    numeric = host.replace(".", "").isdigit()
    domain, wide = (host, "FALSE") if numeric else ("." + host, "TRUE")
    lines = ["# Netscape HTTP Cookie File"]
    for part in header.split(";"):
        name, found, value = part.strip().partition("=")
        if found:
            lines.append("\t".join([domain, wide, "/", "FALSE", "0", name, value]))
    return io.StringIO("\n".join(lines) + "\n") if len(lines) > 1 else None


def read(arguments, url, headers=None):
    headers = headers or {}
    options = dict(yt_dlp.parse_options(arguments + with_headers(headers)).ydl_opts)
    cookies = cookie_file(headers, url)
    if cookies:
        options["cookiefile"] = cookies
    options["logger"] = Log()
    # On the command line yt-dlp carries on after errors. Here they have to reach the app.
    options["ignoreerrors"] = False
    with yt_dlp.YoutubeDL(options) as downloader:
        info = downloader.extract_info(url, download=False)
        if not info:
            raise ValueError("ERROR: Unsupported URL: " + url)
        while info and info.get("entries") is not None:
            entries = [entry for entry in info["entries"] if entry]
            if not entries:
                raise ValueError("ERROR: Unsupported URL: " + url)
            title = info.get("title")
            info = entries[0]
            info.setdefault("title", title)
        return compact(downloader, info)


KEYS = (
    "format_id", "url", "ext", "protocol", "vcodec", "acodec", "width", "height", "tbr",
    "filesize", "filesize_approx", "has_drm", "language_preference",
)


def compact(downloader, info):
    """Leaves out everything the app does not use. The full answer can be several megabytes."""
    formats = []
    for source in info.get("formats") or [info]:
        entry = {key: source[key] for key in KEYS if source.get(key) is not None}
        entry["in_parts"] = bool(source.get("fragments"))
        headers = dict(source.get("http_headers") or {})
        try:
            cookies = downloader.cookiejar.get_cookie_header(source["url"])
        except Exception:
            cookies = None
        if cookies:
            headers["Cookie"] = cookies
        entry["http_headers"] = headers
        formats.append(entry)
    return {
        "title": info.get("title"),
        "extractor_key": info.get("extractor_key"),
        "duration": info.get("duration"),
        "thumbnail": info.get("thumbnail"),
        "formats": formats,
    }


def good_enough(info):
    """Quick answers sometimes lack the better qualities. Those are worth the longer lookup."""
    usable = [f for f in info["formats"] if not f["in_parts"] and str(f.get("protocol", "")).startswith("http")]
    pictures = [f for f in usable if f.get("vcodec", "none") != "none"]
    sound = [f for f in usable if f.get("acodec", "none") != "none"]
    return bool(sound) and max((min(f.get("width") or 0, f.get("height") or 0) for f in pictures), default=0) >= 360


def processor_seconds():
    """Time the processor spent here and in helper programs, such as the one that runs JavaScript."""
    try:
        import resource
        helpers = resource.getrusage(resource.RUSAGE_CHILDREN)
        return time.process_time(), helpers.ru_utime + helpers.ru_stime
    except Exception:
        return time.process_time(), 0.0


quick_failures = 0


def look_up(url, headers=None):
    """Tries the quick way first and the full way soon after. The first good answer wins."""
    global quick_failures
    host = url.split("://", 1)[-1].split("/", 1)[0].lower()
    if not (host.endswith("youtube.com") or host.endswith("youtu.be")):
        return read(FULL, url, headers), "full"

    results = queue.Queue()

    def attempt(way, arguments):
        try:
            results.put((way, read(arguments, url), None))
        except Exception as error:
            results.put((way, None, error))

    def start(way, arguments):
        threading.Thread(target=attempt, args=(way, arguments), daemon=True).start()

    start("quick", QUICK)
    full_started = False
    spare = failure = None
    running = 1
    while running:
        try:
            # After a few failures the quick way gets no head start any more.
            patience = None if full_started else (0.01 if quick_failures >= 3 else 1.2)
            way, info, error = results.get(timeout=patience)
        except queue.Empty:
            start("full", FULL)
            full_started = True
            running += 1
            continue
        running -= 1
        if info and (way == "full" or good_enough(info)):
            if way == "quick":
                quick_failures = 0
            return info, way
        if way == "quick":
            quick_failures += 1
        if info:
            spare = info
        elif failure is None or way == "full":
            failure = error
        if not full_started:
            start("full", FULL)
            full_started = True
            running += 1
    if spare:
        return spare, "quick"
    raise failure


def answer(request):
    started = time.monotonic()
    own, helpers = processor_seconds()
    try:
        info, way = look_up(request["url"], request.get("headers"))
        own_after, helpers_after = processor_seconds()
        reply({
            "id": request["id"], "info": info, "way": way, "seconds": round(time.monotonic() - started, 2),
            "python": round(own_after - own, 2), "javascript": round(helpers_after - helpers, 2),
        })
    except BaseException as error:
        reply({"id": request["id"], "error": str(error) or type(error).__name__})


reply({"ready": yt_dlp.version.__version__})


def warm_up():
    """Loads the code for the most used sites while the person is still choosing."""
    for site in ("youtube", "facebook", "instagram", "tiktok"):
        try:
            __import__("yt_dlp.extractor." + site)
        except Exception as error:
            print("warm-up:", site, error, file=sys.stderr)


threading.Thread(target=warm_up, daemon=True).start()
for line in sys.stdin:
    if line.strip():
        threading.Thread(target=answer, args=(json.loads(line),), daemon=True).start()
