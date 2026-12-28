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

    lines = [line.text.strip() for line in asyncio.run(run()).lines]
    joiner = "" if tag.lower().startswith(("ja", "zh")) else " "
    if not joiner:
        lines = [line.replace(" ", "") for line in lines]
    return joiner.join(line for line in lines if line)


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

    def show_caption(self, text):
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
        if not self.auto.is_set():
            # 한 번 번역은 읽을 시간이 지나면 스스로 사라진다.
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
        previous, shown = "", ""
        while True:
            try:
                self.jobs.get(timeout=AUTO_INTERVAL)
                once = True
            except queue.Empty:
                once = False
            if not once and not self.auto.is_set():
                previous = shown = ""
                continue
            region, language = self.region, self.language
            try:
                text = ocr(capture(region), language)
                if once:
                    if text:
                        self.events.put(("caption", self.translated(text, language)))
                    else:
                        self.events.put(("hide", None))
                        self.events.put(("status", "글자를 못 찾았어요. 영역을 다시 잡아보세요."))
                    continue
                # 한 글자씩 나오는 대사는 멈출 때까지 기다렸다가 번역한다.
                settled = text == previous or (text and similar(text, previous)
                                              and len(text) == len(previous))
                previous = text
                if not settled:
                    continue
                if not text:
                    shown = ""
                    self.events.put(("hide", None))
                # 중국어·일본어는 한 글자만 달라도 뜻이 바뀌므로 정확히 비교한다.
                elif text != shown and (
                    language.lower().startswith(("zh", "ja"))
                    or not (similar(text, shown) and len(text) == len(shown))
                ):
                    self.events.put(("auto_caption", self.translated(text, language)))
                    shown = text
            except Exception as error:  # 네트워크가 끊겨도 프로그램은 살아 있어야 한다.
                self.events.put(("status", f"오류: {error}"))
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
