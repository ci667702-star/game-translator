"""게임 화면 번역기: 지정한 영역을 OCR로 읽어 한국어 자막으로 띄운다."""
import asyncio
import ctypes
import difflib
import json
import os
import queue
import threading
import time
import tkinter as tk
import urllib.error
import urllib.parse
import urllib.request
from ctypes import wintypes
from pathlib import Path

import mss
from PIL import Image
from winrt.windows.globalization import Language
from winrt.windows.graphics.imaging import BitmapPixelFormat, SoftwareBitmap
from winrt.windows.media.ocr import OcrEngine
from winrt.windows.storage.streams import DataWriter

CONFIG = Path(__file__).with_name("config.json")
AUTO_INTERVAL = 0.6
user32 = ctypes.WinDLL("user32", use_last_error=True)
user32.GetAncestor.restype = wintypes.HWND
user32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
user32.GetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int]
user32.SetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_long]
user32.SetWindowDisplayAffinity.argtypes = [wintypes.HWND, wintypes.DWORD]

HOTKEYS = {
    1: ("Q", ord("Q"), "select"),
    2: ("W", ord("W"), "once"),
    3: ("E", ord("E"), "auto"),
    4: ("X", ord("X"), "quit"),
    5: ("-", 0xBD, "smaller"),
    6: ("=", 0xBB, "bigger"),
}


def ocr_languages():
    tags = [x.language_tag for x in OcrEngine.available_recognizer_languages]
    return [t for t in tags if not t.lower().startswith("ko")]


def capture(region):
    left, top, width, height = region
    with mss.mss() as sct:
        shot = sct.grab({"left": left, "top": top, "width": width, "height": height})
    return Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")


def ocr(image, tag):
    # 작은 게임 글씨는 키워야 잘 읽힌다. OCR 최대 크기는 넘지 않게 한다.
    scale = min(2.0, OcrEngine.max_image_dimension / max(image.size))
    image = image.resize(
        (max(1, int(image.width * scale)), max(1, int(image.height * scale))),
        Image.LANCZOS,
    ).convert("RGBA")
    writer = DataWriter()
    writer.write_bytes(image.tobytes("raw", "BGRA"))
    bitmap = SoftwareBitmap.create_copy_from_buffer(
        writer.detach_buffer(), BitmapPixelFormat.BGRA8, image.width, image.height
    )
    engine = OcrEngine.try_create_from_language(Language(tag))
    if engine is None:
        raise RuntimeError(f"{tag} 글자 인식이 윈도우에 설치되어 있지 않아요")

    async def run():
        return await engine.recognize_async(bitmap)

    cjk = tag.lower().startswith(("ja", "zh"))
    lines = []
    for line in asyncio.run(run()).lines:
        boxes = [word.bounding_rect for word in line.words]
        lines.append((
            line.text.replace(" ", "") if cjk else line.text.strip(),
            min(b.x for b in boxes), min(b.y for b in boxes),
            max(b.x + b.width for b in boxes), max(b.y + b.height for b in boxes),
        ))
    return join_lines(lines, image.width, cjk)


def join_lines(lines, width, cjk):
    """화면 폭 때문에 꺾인 줄은 잇고, 선택지처럼 따로인 줄은 줄바꿈으로 나눈다.

    lines는 (글자, 왼쪽, 위, 오른쪽, 아래) 목록이고 width는 읽은 이미지의 폭이다.
    """
    rows = []
    for line in sorted((x for x in lines if x[0]), key=lambda x: x[2] + x[4]):
        middle = (line[2] + line[4]) / 2
        if rows and rows[-1][0][2] < middle < rows[-1][0][4]:
            rows[-1].append(line)
        else:
            rows.append([line])
    if not rows:
        return ""
    glue = "" if cjk else " "
    # 같은 높이에서 가까이 붙은 조각은 한 줄로 합친다.
    for i, row in enumerate(rows):
        row.sort(key=lambda x: x[1])
        merged = [row[0]]
        for part in row[1:]:
            last = merged[-1]
            if part[1] - last[3] < 1.5 * (last[4] - last[2]):
                merged[-1] = (last[0] + glue + part[0], last[1], min(last[2], part[2]),
                              max(last[3], part[3]), max(last[4], part[4]))
            else:
                merged.append(part)
        rows[i] = merged
    flat = [x for row in rows for x in row]
    limit = max(x[3] for x in flat)
    # 줄이 모두 영역의 절반도 못 채우거나, 영어 줄이 전부 대문자로 시작하면 목록으로 본다.
    listed = limit - min(x[1] for x in flat) < width * 0.5 or (
        not cjk and len(flat) >= 3 and all(x[0][0].isupper() for x in flat)
    )
    text = "\n".join(x[0] for x in rows[0])
    for above, row in zip(rows, rows[1:]):
        last, line = above[-1], row[0]
        letter = (line[3] - line[1]) / len(line[0])
        # 다음 줄 첫 단어가 들어갈 자리가 남았는데도 꺾였으면 일부러 나눈 줄이다.
        need = letter * (2.5 if cjk else len(line[0].split()[0]) + 2)
        split = (
            listed or len(above) > 1 or len(row) > 1 or limit - last[3] > need
            or line[2] - last[4] > 1.1 * max(last[4] - last[2], line[4] - line[2])
        )
        text += ("\n" if split else glue) + "\n".join(x[0] for x in row)
    return text


def explain(error):
    if isinstance(error, urllib.error.HTTPError):
        if error.code == 429:
            return "번역 요청이 많아 잠시 막혔어요. 조금 뒤에 다시 해보세요."
        return f"번역 서버가 요청을 받지 않아요. (응답 {error.code})"
    if isinstance(error, (urllib.error.URLError, TimeoutError, ConnectionError)):
        return "번역 서버에 연결하지 못했어요. 인터넷을 확인해주세요."
    return f"오류: {error}"


def translate(text, tag):
    source = tag.split("-")[0]
    if source.lower() == "zh":  # 윈도우는 zh-Hans-CN, 구글은 zh-CN 으로 부른다.
        traditional = any(x in tag.lower() for x in ("hant", "tw", "hk", "mo"))
        source = "zh-TW" if traditional else "zh-CN"
    query = urllib.parse.urlencode(
        {"client": "gtx", "sl": source, "tl": "ko", "dt": "t"}
    )
    request = urllib.request.Request(
        f"https://translate.googleapis.com/translate_a/single?{query}",
        data=urllib.parse.urlencode({"q": text}).encode(),
        headers={"User-Agent": "Mozilla/5.0"},
    )
    with urllib.request.urlopen(request, timeout=8) as response:
        data = json.load(response)
    return "".join(part[0] for part in data[0] if part[0])


def similar(a, b):
    return difflib.SequenceMatcher(None, a, b, autojunk=False).ratio() > 0.93


TITLE = "게임 번역기"
FONT = "Malgun Gothic"
BACK, BUTTON, HOVER = "#ffffff", "#f1f3f5", "#e3e7eb"
TEXT, MUTED = "#191f28", "#6b7684"
ACCENT, ACCENT_HOVER = "#2f6fed", "#1f5fdd"
SIZE_MIN, SIZE_MAX = 10, 40


def window_attribute(window, attribute, value):
    """윈도우 11 창 꾸미기. 지원하지 않는 버전에서는 아무 일도 없다."""
    hwnd = user32.GetAncestor(window.winfo_id(), 2)
    number = ctypes.c_int(value)
    ctypes.windll.dwmapi.DwmSetWindowAttribute(
        wintypes.HWND(hwnd), attribute, ctypes.byref(number), 4
    )


class App:
    def __init__(self):
        self.root = tk.Tk()
        self.events = queue.Queue()
        self.jobs = queue.Queue()
        self.auto = threading.Event()
        self.languages = ocr_languages()
        self.region = None
        self.language = self.languages[0] if self.languages else "en-US"
        self.font_size = 15
        self.hide_job = None
        self.cache = {}
        self.selector = None
        self.load_config()
        self.build_panel()
        self.build_overlay()
        threading.Thread(target=self.hotkey_loop, daemon=True).start()
        threading.Thread(target=self.work_loop, daemon=True).start()
        self.root.after(50, self.pump)

    # ---------- 설정 ----------
    def load_config(self):
        try:
            data = json.loads(CONFIG.read_text("utf-8"))
            size = data.get("font_size")
            if isinstance(size, int) and SIZE_MIN <= size <= SIZE_MAX:
                self.font_size = size
            region = data.get("region")
            if region and len(region) == 4:
                self.region = tuple(int(v) for v in region)
            if data.get("language") in self.languages:
                self.language = data["language"]
        except (OSError, ValueError, TypeError, AttributeError):
            pass

    def save_config(self):
        CONFIG.write_text(
            json.dumps({
                "region": self.region,
                "language": self.language,
                "font_size": self.font_size,
            }), "utf-8"
        )

    # ---------- 화면 ----------
    def build_panel(self):
        root = self.root
        root.title(TITLE)
        root.configure(bg=BACK)
        root.resizable(False, False)
        root.protocol("WM_DELETE_WINDOW", root.destroy)
        root.update_idletasks()
        px = self.px = lambda v: round(v * root.winfo_fpixels("1i") / 96)
        body = tk.Frame(root, bg=BACK, padx=px(10), pady=px(10))
        body.pack()
        bar = tk.Frame(body, bg=BACK)
        bar.pack()
        self.buttons = {}
        for action, label, key in (
            ("select", "영역", "Alt+Q"),
            ("once", "번역", "Alt+W"),
            ("auto", "자동", "Alt+E"),
            ("smaller", "글자 −", "Alt+-"),
            ("bigger", "글자 +", "Alt+="),
            ("language", "", "언어"),
            ("quit", "종료", "Alt+X"),
        ):
            self.build_button(bar, action, label, key)
        self.status = tk.StringVar(
            value="번역을 누르세요." if self.region else "영역을 누르고 대사 부분을 드래그하세요."
        )
        tk.Label(
            body, textvariable=self.status, bg=BACK, fg=MUTED, font=(FONT, 10), anchor="w",
            wraplength=px(620), justify="left",
        ).pack(fill="x", pady=(px(8), 0))
        self.refresh_rows()

    def build_button(self, bar, action, label, key):
        px = self.px
        box = tk.Frame(bar, bg=BUTTON, cursor="hand2", width=px(86), height=px(64))
        box.pack(side="left", padx=px(3))
        box.pack_propagate(False)
        name = tk.Label(box, text=label, fg=TEXT, font=(FONT, 13, "bold"))
        name.pack(pady=(px(9), 0))
        hint = tk.Label(box, text=key, fg=MUTED, font=(FONT, 9))
        hint.pack()
        self.buttons[action] = (box, name, hint)
        for widget in (box, name, hint):
            widget.bind("<Button-1>", lambda _e: self.act(action))
            widget.bind("<Enter>", lambda _e: self.paint(action, True))
            widget.bind("<Leave>", lambda _e: self.paint(action, False))

    def paint(self, action, hover=False):
        # 지금 눌러야 할 것이나 켜져 있는 것만 색을 준다.
        hot = (action == "auto" and self.auto.is_set()) or (action == "select" and not self.region)
        color = (ACCENT_HOVER if hover else ACCENT) if hot else (HOVER if hover else BUTTON)
        for widget in self.buttons[action]:
            widget.configure(bg=color)
        self.buttons[action][1].configure(fg="white" if hot else TEXT)
        self.buttons[action][2].configure(fg="white" if hot else MUTED)

    def refresh_rows(self):
        names = {tag: name for name, tag in self.language_names().items()}
        self.buttons["language"][1].configure(
            text=names.get(self.language, self.language).replace("중국어 ", "")
        )
        for action in self.buttons:
            self.paint(action)

    def next_language(self):
        tags = list(self.language_names().values())
        if len(tags) < 2:
            self.status.set("이 PC에는 읽을 수 있는 언어가 하나뿐이에요.")
            return
        self.set_language(tags[(tags.index(self.language) + 1) % len(tags)])
        self.refresh_rows()

    def resize_caption(self, step):
        self.font_size = max(SIZE_MIN, min(SIZE_MAX, self.font_size + step))
        self.caption.configure(font=(FONT, self.font_size, "bold"))
        self.save_config()
        self.status.set(f"글자 크기 {self.font_size}")
        # 바뀐 크기를 바로 보여준다.
        if self.overlay.state() == "normal":
            self.show_caption(self.caption.cget("text"))
        elif self.region:
            self.show_caption("자막은 이 크기로 보여요")

    def language_names(self):
        known = {"en": "영어", "ja": "일본어", "zh-hans": "중국어 간체", "zh-hant": "중국어 번체"}
        names = {}
        for tag in self.languages:
            name = next((v for k, v in known.items() if tag.lower().startswith(k)), tag)
            names[tag if name in names else name] = tag
        return names

    def set_language(self, tag):
        self.language = tag
        self.save_config()

    def build_overlay(self):
        self.overlay = tk.Toplevel(self.root)
        self.overlay.withdraw()
        self.overlay.overrideredirect(True)
        self.overlay.attributes("-topmost", True, "-alpha", 0.88)
        self.overlay.configure(bg="#111111")
        self.caption = tk.Label(
            self.overlay, bg="#111111", fg="white", justify="left",
            font=(FONT, self.font_size, "bold"), padx=self.px(14), pady=self.px(8),
        )
        self.caption.pack()
        self.overlay.update_idletasks()
        hwnd = user32.GetAncestor(self.overlay.winfo_id(), 2)
        # 클릭은 게임으로 통과시키고, 포커스도 뺏지 않는다.
        style = user32.GetWindowLongW(hwnd, -20)
        user32.SetWindowLongW(hwnd, -20, style | 0x20 | 0x80000 | 0x08000000 | 0x80)
        window_attribute(self.overlay, 33, 2)  # 둥근 모서리
        # 자막을 캡처에서 제외해서 자기 자막을 다시 번역하지 않게 한다.
        if not os.environ.get("TRANSLATOR_SHOW_IN_CAPTURE"):
            user32.SetWindowDisplayAffinity(hwnd, 0x11)

    def hide_caption(self):
        if self.hide_job:
            self.root.after_cancel(self.hide_job)
            self.hide_job = None
        self.overlay.withdraw()

    def show_caption(self, text, brief=False):
        if not self.region:
            return
        left, top, width, height = self.region
        self.caption.configure(text=text, wraplength=max(width - 32, 360))
        self.overlay.update_idletasks()
        w, h = self.caption.winfo_reqwidth(), self.caption.winfo_reqheight()
        vx, vy = user32.GetSystemMetrics(76), user32.GetSystemMetrics(77)
        vw, vh = user32.GetSystemMetrics(78), user32.GetSystemMetrics(79)
        y = top - h - 8
        if y < vy:
            y = min(top + height + 8, vy + vh - h)
        x = max(vx, min(left, vx + vw - w))
        self.overlay.geometry(f"{w}x{h}{x:+d}{y:+d}")
        self.overlay.deiconify()
        if self.hide_job:
            self.root.after_cancel(self.hide_job)
            self.hide_job = None
        if brief or not self.auto.is_set():
            # 안내와 한 번 번역은 읽을 시간이 지나면 스스로 사라진다.
            self.hide_job = self.root.after(max(6000, len(text) * 180), self.hide_caption)
        self.overlay.attributes("-topmost", True)

    def select_region(self):
        if self.selector:
            return
        self.auto.clear()
        self.refresh_rows()
        self.hide_caption()
        vx, vy = user32.GetSystemMetrics(76), user32.GetSystemMetrics(77)
        vw, vh = user32.GetSystemMetrics(78), user32.GetSystemMetrics(79)
        win = self.selector = tk.Toplevel(self.root)
        win.overrideredirect(True)
        win.geometry(f"{vw}x{vh}{vx:+d}{vy:+d}")
        win.attributes("-topmost", True, "-alpha", 0.35)
        canvas = tk.Canvas(win, bg="black", highlightthickness=0, cursor="crosshair")
        canvas.pack(fill="both", expand=True)
        box = canvas.create_rectangle(0, 0, 0, 0, outline="white", width=4, fill="#8a90a5")
        guide = canvas.create_text(
            user32.GetSystemMetrics(0) // 2 - vx, self.px(90) - vy, fill="white",
            text="대사가 나오는 부분을 드래그하세요  (취소: Esc)", font=(FONT, 20, "bold"),
        )
        start = [0, 0]

        def close():
            self.selector = None
            win.destroy()

        def press(e):
            start[:] = [e.x, e.y]
            canvas.delete(guide)

        def release(e):
            x1, x2 = sorted((start[0], e.x))
            y1, y2 = sorted((start[1], e.y))
            close()
            if x2 - x1 < 20 or y2 - y1 < 12:
                self.status.set("영역이 너무 작아요. 다시 잡아주세요.")
                return
            self.region = (x1 + vx, y1 + vy, x2 - x1, y2 - y1)
            self.save_config()
            self.refresh_rows()
            self.root.after(150, lambda: self.act("once"))

        canvas.bind("<ButtonPress-1>", press)
        canvas.bind("<B1-Motion>", lambda e: canvas.coords(box, *start, e.x, e.y))
        canvas.bind("<ButtonRelease-1>", release)
        win.bind("<Escape>", lambda _e: close())
        win.focus_force()

    # ---------- 동작 ----------
    def act(self, action):
        if action == "quit":
            self.root.destroy()
        elif action == "select":
            self.select_region()
        elif action == "language":
            self.next_language()
        elif action in ("smaller", "bigger"):
            self.resize_caption(2 if action == "bigger" else -2)
        elif not self.region:
            self.select_region()  # 영역이 없으면 바로 잡게 한다.
        elif action == "once":
            self.status.set("번역하고 있어요.")
            self.jobs.put("once")
        elif self.auto.is_set():
            self.auto.clear()
            self.refresh_rows()
            self.hide_caption()
            self.status.set("자동 번역을 껐어요.")
        else:
            self.auto.set()
            self.refresh_rows()
            self.status.set("대사가 바뀌면 번역해요.")

    def pump(self):
        try:
            while True:
                kind, value = self.events.get_nowait()
                if kind == "action":
                    self.act(value)
                    if value == "quit":
                        return
                elif kind == "caption":
                    self.show_caption(value)
                    self.status.set("대사가 바뀌면 번역해요." if self.auto.is_set() else "번역했어요.")
                elif kind == "auto_caption":
                    if self.auto.is_set():
                        self.show_caption(value)
                        self.status.set("대사가 바뀌면 번역해요.")
                elif kind == "hide":
                    self.hide_caption()
                elif kind == "status":
                    self.status.set(value)
                elif kind == "notice":  # 창이 게임에 가려져 있어도 보이게 자막으로도 알린다.
                    self.status.set(value)
                    self.show_caption(value, brief=True)
        except queue.Empty:
            pass
        self.root.after(50, self.pump)

    def translated(self, text, language):
        key = (language, text)
        if key not in self.cache:
            if len(self.cache) > 500:
                self.cache.clear()
            self.cache[key] = translate(text, language)
        return self.cache[key]

    def work_loop(self):
        previous, shown, failure = "", "", ""
        while True:
            try:
                self.jobs.get(timeout=AUTO_INTERVAL)
                once = True
            except queue.Empty:
                once = False
            if not once and not self.auto.is_set():
                previous = shown = failure = ""
                continue
            region, language = self.region, self.language
            try:
                text = ocr(capture(region), language)
                if once:
                    if text:
                        self.events.put(("caption", self.translated(text, language)))
                        shown, failure = "".join(text.split()), ""
                    else:
                        self.events.put(("notice", "글자를 못 찾았어요. 영역을 다시 잡아보세요."))
                        shown = ""
                    continue
                # 한 글자씩 나오는 대사는 멈출 때까지 기다렸다가 번역한다.
                # 줄 나눔은 읽을 때마다 조금 달라질 수 있어 빼고 비교한다.
                plain = "".join(text.split())
                settled = plain == previous or (plain and similar(plain, previous)
                                              and len(plain) == len(previous))
                previous = plain
                if not settled:
                    continue
                if not text:
                    if shown:  # 이미 숨겼으면 안내 문구까지 지우지 않는다.
                        self.events.put(("hide", None))
                    shown = ""
                # 중국어·일본어는 한 글자만 달라도 뜻이 바뀌므로 정확히 비교한다.
                elif plain != shown and (
                    language.lower().startswith(("zh", "ja"))
                    or not (similar(plain, shown) and len(plain) == len(shown))
                ):
                    self.events.put(("auto_caption", self.translated(text, language)))
                    shown, failure = plain, ""
            except Exception as error:  # 네트워크가 끊겨도 프로그램은 살아 있어야 한다.
                message = explain(error)
                if once or message != failure:  # 자동 번역 중에는 같은 오류를 한 번만 알린다.
                    self.events.put(("notice", message))
                    failure = message
                    shown = ""  # 안내가 자막을 덮었으므로 다음에 다시 띄운다.
                time.sleep(2)

    def hotkey_loop(self):
        failed = []
        for number, (key, code, _action) in HOTKEYS.items():
            if not user32.RegisterHotKey(None, number, 0x0001 | 0x4000, code):
                failed.append(f"Alt+{key}")
        if failed:
            self.events.put(
                ("status", f"{', '.join(failed)} 는 다른 프로그램이 쓰고 있어요. 버튼을 눌러주세요.")
            )
        message = wintypes.MSG()
        while user32.GetMessageW(ctypes.byref(message), None, 0, 0) > 0:
            if message.message == 0x0312:
                self.events.put(("action", HOTKEYS[message.wParam][2]))


def main():
    # 배율 150% 화면에서도 좌표가 어긋나지 않게 한다.
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
    App().root.mainloop()


if __name__ == "__main__":
    main()
