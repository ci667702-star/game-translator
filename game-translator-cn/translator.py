"""중국어 게임 화면 번역기: 내장 인식기(RapidOCR)로 읽어 한국어 자막으로 띄운다."""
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
from tkinter import ttk

import mss
import numpy as np
from rapidocr_onnxruntime import RapidOCR

CONFIG = Path(__file__).with_name("config.json")
AUTO_INTERVAL = 0.6
user32 = ctypes.WinDLL("user32", use_last_error=True)
user32.GetAncestor.restype = wintypes.HWND
user32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
user32.GetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int]
user32.SetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_long]
user32.SetWindowDisplayAffinity.argtypes = [wintypes.HWND, wintypes.DWORD]

HOTKEYS = {1: ("Q", "select"), 2: ("W", "once"), 3: ("E", "auto"), 4: ("X", "quit")}


LANGUAGES = {"중국어 간체": "zh-CN", "중국어 번체": "zh-TW", "영어": "en"}
engine = None


def load_engine():
    global engine
    if engine is None:
        # 게임이 버벅이지 않게 CPU 코어를 4개까지만 쓴다.
        engine = RapidOCR(intra_op_num_threads=4, inter_op_num_threads=1)


def capture(region):
    left, top, width, height = region
    with mss.mss() as sct:
        shot = sct.grab({"left": left, "top": top, "width": width, "height": height})
    pixels = np.frombuffer(shot.bgra, np.uint8).reshape(shot.height, shot.width, 4)
    return pixels[:, :, :3].copy()


def ocr(image, tag):
    load_engine()
    # 대사는 똑바로 서 있으므로 글자 방향 판별은 건너뛴다.
    result, _times = engine(image, use_cls=False)
    lines = [text.strip() for _box, text, _score in result or []]
    return ("" if tag.startswith("zh") else " ").join(x for x in lines if x)


def translate(text, tag):
    query = urllib.parse.urlencode(
        {"client": "gtx", "sl": tag, "tl": "ko", "dt": "t"}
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


class App:
    def __init__(self):
        self.root = tk.Tk()
        self.events = queue.Queue()
        self.jobs = queue.Queue()
        self.auto = threading.Event()
        self.region = None
        self.language = "zh-CN"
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
            region = data.get("region")
            if region and len(region) == 4:
                self.region = tuple(int(v) for v in region)
            if data.get("language") in LANGUAGES.values():
                self.language = data["language"]
        except (OSError, ValueError, TypeError, AttributeError):
            pass

    def save_config(self):
        CONFIG.write_text(
            json.dumps({"region": self.region, "language": self.language}), "utf-8"
        )

    # ---------- 화면 ----------
    def build_panel(self):
        self.root.title("중국어 게임 번역기")
        self.root.resizable(False, False)
        self.root.protocol("WM_DELETE_WINDOW", self.root.destroy)
        frame = ttk.Frame(self.root, padding=16)
        frame.pack()
        rows = [
            ("번역할 영역 잡기  (Alt+Q)", "select"),
            ("한 번 번역  (Alt+W)", "once"),
            ("자동 번역 켜기/끄기  (Alt+E)", "auto"),
            ("종료  (Alt+X)", "quit"),
        ]
        for label, action in rows:
            ttk.Button(
                frame, text=label, width=32, command=lambda a=action: self.act(a)
            ).pack(pady=3, ipady=4)
        ttk.Label(frame, text="게임 언어").pack(anchor="w", pady=(10, 2))
        box = ttk.Combobox(frame, values=list(LANGUAGES), state="readonly")
        box.set(next(k for k, v in LANGUAGES.items() if v == self.language))
        box.pack(fill="x")
        box.bind("<<ComboboxSelected>>", lambda _e: self.set_language(LANGUAGES[box.get()]))
        self.status = tk.StringVar(
            value="준비됨. Alt+W 를 눌러봐" if self.region else "Alt+Q 로 영역부터 잡아줘"
        )
        ttk.Label(frame, textvariable=self.status, wraplength=320).pack(
            anchor="w", pady=(12, 0)
        )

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
            font=("Malgun Gothic", 15, "bold"), padx=16, pady=10,
        )
        self.caption.pack()
        self.overlay.update_idletasks()
        hwnd = user32.GetAncestor(self.overlay.winfo_id(), 2)
        # 클릭은 게임으로 통과시키고, 포커스도 뺏지 않는다.
        style = user32.GetWindowLongW(hwnd, -20)
        user32.SetWindowLongW(hwnd, -20, style | 0x20 | 0x80000 | 0x08000000 | 0x80)
        # 자막을 캡처에서 제외해서 자기 자막을 다시 번역하지 않게 한다.
        if not os.environ.get("TRANSLATOR_SHOW_IN_CAPTURE"):
            user32.SetWindowDisplayAffinity(hwnd, 0x11)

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
        self.overlay.attributes("-topmost", True)

    def select_region(self):
        if self.selector:
            return
        self.auto.clear()
        self.overlay.withdraw()
        vx, vy = user32.GetSystemMetrics(76), user32.GetSystemMetrics(77)
        vw, vh = user32.GetSystemMetrics(78), user32.GetSystemMetrics(79)
        win = self.selector = tk.Toplevel(self.root)
        win.overrideredirect(True)
        win.geometry(f"{vw}x{vh}{vx:+d}{vy:+d}")
        win.attributes("-topmost", True, "-alpha", 0.35)
        canvas = tk.Canvas(win, bg="black", highlightthickness=0, cursor="crosshair")
        canvas.pack(fill="both", expand=True)
        box = canvas.create_rectangle(0, 0, 0, 0, outline="#ff3355", width=4, fill="white")
        start = [0, 0]

        def close():
            self.selector = None
            win.destroy()

        def press(e):
            start[:] = [e.x, e.y]

        def release(e):
            x1, x2 = sorted((start[0], e.x))
            y1, y2 = sorted((start[1], e.y))
            close()
            if x2 - x1 < 20 or y2 - y1 < 12:
                self.status.set("영역이 너무 작아. Alt+Q 로 다시 잡아줘")
                return
            self.region = (x1 + vx, y1 + vy, x2 - x1, y2 - y1)
            self.save_config()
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
        elif not self.region:
            self.status.set("Alt+Q 로 영역부터 잡아줘")
        elif action == "once":
            self.status.set("번역 중...")
            self.jobs.put("once")
        elif self.auto.is_set():
            self.auto.clear()
            self.overlay.withdraw()
            self.status.set("자동 번역 꺼짐")
        else:
            self.auto.set()
            self.status.set("자동 번역 켜짐")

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
                    self.status.set("자동 번역 켜짐" if self.auto.is_set() else "완료")
                elif kind == "auto_caption":
                    if self.auto.is_set():
                        self.show_caption(value)
                        self.status.set("자동 번역 켜짐")
                elif kind == "hide":
                    self.overlay.withdraw()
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
        last_image, last_key, last_text = None, None, ""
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
                image = capture(region)
                # 화면이 그대로면 다시 읽지 않아 CPU를 아낀다.
                if (region, language) != last_key or not np.array_equal(image, last_image):
                    last_text = ocr(image, language)
                    last_image, last_key = image, (region, language)
                text = last_text
                if once:
                    if text:
                        self.events.put(("caption", self.translated(text, language)))
                    else:
                        self.events.put(("hide", None))
                        self.events.put(("status", "글자를 못 찾았어. 영역을 다시 잡아봐"))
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
                # 중국어는 한 글자만 달라도 뜻이 바뀌므로 정확히 비교한다.
                elif text != shown and (
                    language.startswith("zh")
                    or not (similar(text, shown) and len(text) == len(shown))
                ):
                    self.events.put(("auto_caption", self.translated(text, language)))
                    shown = text
            except Exception as error:  # 네트워크가 끊겨도 프로그램은 살아 있어야 한다.
                self.events.put(("status", f"오류: {error}"))
                time.sleep(2)

    def hotkey_loop(self):
        failed = []
        for number, (key, _action) in HOTKEYS.items():
            if not user32.RegisterHotKey(None, number, 0x0001 | 0x4000, ord(key)):
                failed.append(f"Alt+{key}")
        if failed:
            self.events.put(
                ("status", f"{', '.join(failed)} 는 다른 프로그램이 쓰는 중. 버튼으로 눌러줘")
            )
        message = wintypes.MSG()
        while user32.GetMessageW(ctypes.byref(message), None, 0, 0) > 0:
            if message.message == 0x0312:
                self.events.put(("action", HOTKEYS[message.wParam][1]))


def main():
    # 배율 150% 화면에서도 좌표가 어긋나지 않게 한다.
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
    App().root.mainloop()


if __name__ == "__main__":
    main()
