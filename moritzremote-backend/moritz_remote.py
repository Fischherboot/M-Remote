#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
MoritzRemote - Windows Remote Input Backend
============================================
WebSocket-Server fuer Remote-Maus/Tastatur-Steuerung mit API-Key-Auth.
Direktverbindung Frontend <-> Geraet, kein Zwischenserver.

Modi (ueber argv gesteuert):
    (keine args) / --gui   -> Installer-GUI (Tkinter)
    --run                  -> Backend-Server starten (das startet der Autostart)
    --uninstall            -> still deinstallieren

Build (Anaconda Prompt):
    pip install websockets pynput pystray pillow pyinstaller
    pyinstaller --noconfirm --onefile --windowed --name MoritzRemote ^
        --hidden-import pynput.keyboard._win32 ^
        --hidden-import pynput.mouse._win32 ^
        --hidden-import pystray._win32 ^
        moritz_remote.py
"""

import sys
import os
import json
import time
import ctypes
import socket
import secrets
import logging
import threading
import subprocess

# ---------------------------------------------------------------------------
# Konstanten / Pfade
# ---------------------------------------------------------------------------
APP_NAME    = "MoritzRemote"
APP_VENDOR  = "MoritzSoft"
EXE_NAME    = "MoritzRemote.exe"
FW_RULE     = "MoritzRemote WS"
DEFAULT_PORT = 8765

LOCALAPPDATA = os.environ.get("LOCALAPPDATA", os.path.expanduser("~"))
APPDATA      = os.environ.get("APPDATA", os.path.expanduser("~"))

INSTALL_DIR = os.path.join(LOCALAPPDATA, APP_VENDOR, APP_NAME)
CONFIG_DIR  = os.path.join(APPDATA, APP_VENDOR, APP_NAME)
CONFIG_PATH = os.path.join(CONFIG_DIR, "config.json")
LOG_PATH    = os.path.join(CONFIG_DIR, "moritzremote.log")
PID_PATH    = os.path.join(CONFIG_DIR, "run.pid")

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"

FROZEN   = getattr(sys, "frozen", False)
SELF_EXE = sys.executable if FROZEN else os.path.abspath(__file__)

# ---------------------------------------------------------------------------
# Logging (in Datei, da --windowed keine Konsole hat)
# ---------------------------------------------------------------------------
def setup_logging():
    os.makedirs(CONFIG_DIR, exist_ok=True)
    logging.basicConfig(
        filename=LOG_PATH,
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(message)s",
    )

log = logging.getLogger(APP_NAME)

# ---------------------------------------------------------------------------
# Config
# ---------------------------------------------------------------------------
DEFAULT_CONFIG = {
    "api_key": "",
    "port": DEFAULT_PORT,
    "sensitivity": 1.6,     # Maus-Beschleunigungsfaktor fuer Bewegung
    "scroll_speed": 1.0,    # Scroll-Multiplikator
    "bind": "0.0.0.0",
}

def load_config():
    cfg = dict(DEFAULT_CONFIG)
    try:
        with open(CONFIG_PATH, "r", encoding="utf-8") as f:
            cfg.update(json.load(f))
    except Exception:
        pass
    return cfg

def save_config(cfg):
    os.makedirs(CONFIG_DIR, exist_ok=True)
    with open(CONFIG_PATH, "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)

# ---------------------------------------------------------------------------
# Windows-Helfer (Admin / Firewall / Autostart / IPs)
# ---------------------------------------------------------------------------
def is_admin():
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False

def relaunch_as_admin(extra_args):
    """Sich selbst mit UAC-Elevation neu starten."""
    params = " ".join('"%s"' % a for a in extra_args)
    rc = ctypes.windll.shell32.ShellExecuteW(
        None, "runas", SELF_EXE, params, None, 1
    )
    return rc > 32  # >32 = Erfolg

def _silent_run(args):
    si = subprocess.STARTUPINFO()
    si.dwFlags |= subprocess.STARTF_USESHOWWINDOW
    return subprocess.run(
        args, startupinfo=si, capture_output=True, text=True
    )

def add_firewall_rule(port):
    # alte Regel erst weg, dann sauber neu (TCP inbound, nur Private+Domain)
    remove_firewall_rule()
    _silent_run([
        "netsh", "advfirewall", "firewall", "add", "rule",
        "name=%s" % FW_RULE, "dir=in", "action=allow",
        "protocol=TCP", "localport=%d" % port,
        "profile=private,domain", "enable=yes",
    ])

def remove_firewall_rule():
    _silent_run([
        "netsh", "advfirewall", "firewall", "delete", "rule",
        "name=%s" % FW_RULE,
    ])

def register_startup(exe_path):
    import winreg
    key = winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE)
    winreg.SetValueEx(key, APP_NAME, 0, winreg.REG_SZ, '"%s" --run' % exe_path)
    winreg.CloseKey(key)

def unregister_startup():
    import winreg
    try:
        key = winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE)
        winreg.DeleteValue(key, APP_NAME)
        winreg.CloseKey(key)
    except FileNotFoundError:
        pass
    except Exception as e:
        log.warning("unregister_startup: %s", e)

def local_ips():
    ips = set()
    try:
        # primaere ausgehende IP
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            if not ip.startswith("127."):
                ips.add(ip)
    except Exception:
        pass
    return sorted(ips) or ["127.0.0.1"]

# ---------------------------------------------------------------------------
# Install / Uninstall
# ---------------------------------------------------------------------------
def do_install(api_key, port):
    """Braucht Admin (Firewall). Kopiert exe, schreibt config, Firewall, Autostart."""
    os.makedirs(INSTALL_DIR, exist_ok=True)
    os.makedirs(CONFIG_DIR, exist_ok=True)

    target_exe = os.path.join(INSTALL_DIR, EXE_NAME)

    # nur kopieren wenn als gebaute exe und nicht schon am Ziel
    if FROZEN and os.path.abspath(SELF_EXE).lower() != target_exe.lower():
        import shutil
        shutil.copy2(SELF_EXE, target_exe)
    elif not FROZEN:
        # Script-Modus: target ist der python-Aufruf des Scripts
        target_exe = SELF_EXE

    cfg = load_config()
    cfg["api_key"] = api_key
    cfg["port"] = int(port)
    save_config(cfg)

    add_firewall_rule(int(port))
    register_startup(target_exe if FROZEN else sys.executable)

    # Falls Script-Modus: Autostart-Eintrag muss python + script sein
    if not FROZEN:
        import winreg
        key = winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE)
        winreg.SetValueEx(key, APP_NAME, 0, winreg.REG_SZ,
                          '"%s" "%s" --run' % (sys.executable, SELF_EXE))
        winreg.CloseKey(key)

    # laufenden Server (falls vorhanden) neu starten
    kill_running_server()
    launch_server_detached(target_exe if FROZEN else None)
    return target_exe

def launch_server_detached(exe_path):
    """Startet den --run Server losgeloest (kein Konsolenfenster)."""
    DETACHED = 0x00000008 | 0x00000200  # DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP
    if exe_path:
        cmd = [exe_path, "--run"]
    else:
        cmd = [sys.executable, SELF_EXE, "--run"]
    subprocess.Popen(cmd, creationflags=DETACHED, close_fds=True)

def read_pid():
    try:
        with open(PID_PATH, "r") as f:
            return int(f.read().strip())
    except Exception:
        return None

def kill_running_server():
    pid = read_pid()
    me = os.getpid()
    if pid and pid != me:
        _silent_run(["taskkill", "/PID", str(pid), "/F", "/T"])
    try:
        os.remove(PID_PATH)
    except Exception:
        pass

def do_uninstall():
    kill_running_server()
    unregister_startup()
    remove_firewall_rule()
    # Config weg
    try:
        if os.path.isdir(CONFIG_DIR):
            import shutil
            shutil.rmtree(CONFIG_DIR, ignore_errors=True)
    except Exception:
        pass
    # Install-Dir loeschen. Falls die laufende exe drinliegt -> Self-Delete-Trick.
    target_exe = os.path.join(INSTALL_DIR, EXE_NAME)
    running_self = FROZEN and os.path.abspath(SELF_EXE).lower() == target_exe.lower()
    if running_self:
        # cmd wartet, loescht exe + ordner nachdem wir beendet sind
        cmd = 'cmd /c timeout /t 2 /nobreak >nul & del /f /q "%s" & rmdir /s /q "%s"' % (
            target_exe, INSTALL_DIR)
        subprocess.Popen(cmd, shell=True,
                         creationflags=0x00000008)  # DETACHED_PROCESS
    else:
        try:
            import shutil
            shutil.rmtree(INSTALL_DIR, ignore_errors=True)
        except Exception:
            pass

# ---------------------------------------------------------------------------
# Input-Injection (pynput)
# ---------------------------------------------------------------------------
def build_input():
    from pynput.mouse import Controller as MouseCtl, Button
    from pynput.keyboard import Controller as KbCtl, Key, KeyCode

    mouse = MouseCtl()
    kb = KbCtl()

    BUTTONS = {"left": Button.left, "right": Button.right, "middle": Button.middle}

    SPECIAL = {
        "enter": Key.enter, "return": Key.enter, "esc": Key.esc, "escape": Key.esc,
        "tab": Key.tab, "space": Key.space, "backspace": Key.backspace,
        "delete": Key.delete, "del": Key.delete, "insert": Key.insert,
        "home": Key.home, "end": Key.end, "pageup": Key.page_up,
        "pagedown": Key.page_down, "up": Key.up, "down": Key.down,
        "left": Key.left, "right": Key.right, "ctrl": Key.ctrl,
        "control": Key.ctrl, "alt": Key.alt, "altgr": Key.alt_gr,
        "shift": Key.shift, "win": Key.cmd, "cmd": Key.cmd, "super": Key.cmd,
        "capslock": Key.caps_lock, "numlock": Key.num_lock,
        "scrolllock": Key.scroll_lock, "printscreen": Key.print_screen,
        "menu": Key.menu, "f1": Key.f1, "f2": Key.f2, "f3": Key.f3,
        "f4": Key.f4, "f5": Key.f5, "f6": Key.f6, "f7": Key.f7, "f8": Key.f8,
        "f9": Key.f9, "f10": Key.f10, "f11": Key.f11, "f12": Key.f12,
    }
    # optionale Media-Keys (nicht in allen pynput-Versionen)
    for name, attr in [("volup", "media_volume_up"), ("voldown", "media_volume_down"),
                       ("mute", "media_volume_mute"), ("playpause", "media_play_pause"),
                       ("next", "media_next"), ("prev", "media_previous")]:
        if hasattr(Key, attr):
            SPECIAL[name] = getattr(Key, attr)

    def resolve_key(token):
        t = str(token).lower()
        if t in SPECIAL:
            return SPECIAL[t]
        if len(token) == 1:
            return KeyCode.from_char(token)
        return None

    return mouse, kb, Button, BUTTONS, SPECIAL, resolve_key


# ---------------------------------------------------------------------------
# WebSocket-Server
# ---------------------------------------------------------------------------
async def ws_handler(websocket, cfg, inp):
    import websockets
    mouse, kb, Button, BUTTONS, SPECIAL, resolve_key = inp

    peer = getattr(websocket, "remote_address", ("?", 0))
    authed = False
    sens = float(cfg.get("sensitivity", 1.6))
    scroll_speed = float(cfg.get("scroll_speed", 1.0))
    api_key = cfg.get("api_key", "")

    log.info("Verbindung von %s", peer)
    try:
        async for raw in websocket:
            try:
                msg = json.loads(raw)
            except Exception:
                continue
            mtype = msg.get("type")

            # ---- Auth zuerst ----
            if not authed:
                if mtype == "auth":
                    given = str(msg.get("key", ""))
                    if api_key and secrets.compare_digest(given, api_key):
                        authed = True
                        await websocket.send(json.dumps({"type": "auth", "ok": True}))
                        log.info("Auth ok: %s", peer)
                    else:
                        await websocket.send(json.dumps({"type": "auth", "ok": False}))
                        log.warning("Auth fehlgeschlagen: %s", peer)
                        await websocket.close(code=4001, reason="unauthorized")
                        return
                else:
                    await websocket.close(code=4001, reason="auth required")
                    return
                continue

            # ---- ab hier authentifiziert ----
            try:
                if mtype == "move":
                    dx = float(msg.get("dx", 0)) * sens
                    dy = float(msg.get("dy", 0)) * sens
                    mouse.move(int(round(dx)), int(round(dy)))

                elif mtype == "move_to":  # absolute Position (optional)
                    mouse.position = (int(msg["x"]), int(msg["y"]))

                elif mtype == "click":
                    btn = BUTTONS.get(msg.get("button", "left"), Button.left)
                    action = msg.get("action", "click")
                    if action == "down":
                        mouse.press(btn)
                    elif action == "up":
                        mouse.release(btn)
                    elif action == "double":
                        mouse.click(btn, 2)
                    else:
                        mouse.click(btn, 1)

                elif mtype == "scroll":
                    dx = float(msg.get("dx", 0)) * scroll_speed
                    dy = float(msg.get("dy", 0)) * scroll_speed
                    mouse.scroll(int(round(dx)), int(round(dy)))

                elif mtype == "arrow":
                    key_map = {"up": SPECIAL["up"], "down": SPECIAL["down"],
                               "left": SPECIAL["left"], "right": SPECIAL["right"]}
                    k = key_map.get(msg.get("key"))
                    if k is not None:
                        action = msg.get("action", "press")
                        if action == "down":
                            kb.press(k)
                        elif action == "up":
                            kb.release(k)
                        else:
                            kb.press(k); kb.release(k)

                elif mtype == "type":
                    kb.type(str(msg.get("text", "")))

                elif mtype == "key":
                    # Kombi: ["ctrl","c"] -> Modifier halten, letzte Taste druecken
                    keys = msg.get("keys", [])
                    action = msg.get("action", "press")
                    resolved = [resolve_key(t) for t in keys]
                    resolved = [k for k in resolved if k is not None]
                    if not resolved:
                        pass
                    elif action == "down":
                        for k in resolved:
                            kb.press(k)
                    elif action == "up":
                        for k in reversed(resolved):
                            kb.release(k)
                    else:
                        for k in resolved[:-1]:
                            kb.press(k)
                        kb.press(resolved[-1]); kb.release(resolved[-1])
                        for k in reversed(resolved[:-1]):
                            kb.release(k)

                elif mtype == "ping":
                    await websocket.send(json.dumps({"type": "pong", "t": msg.get("t")}))

            except Exception as e:
                log.exception("Befehl fehlgeschlagen: %s", e)

    except Exception as e:
        log.info("Verbindung zu %s beendet (%s)", peer, e)


def run_server():
    import asyncio
    import websockets

    setup_logging()
    os.makedirs(CONFIG_DIR, exist_ok=True)
    with open(PID_PATH, "w") as f:
        f.write(str(os.getpid()))

    cfg = load_config()
    if not cfg.get("api_key"):
        log.warning("Kein API-Key gesetzt - alle Verbindungen werden abgewiesen.")

    inp = build_input()

    # Tray (optional, faellt sauber zurueck wenn nicht verfuegbar)
    stop_event = threading.Event()
    start_tray(stop_event, cfg)

    async def handler(ws):
        await ws_handler(ws, cfg, inp)

    async def main():
        bind = cfg.get("bind", "0.0.0.0")
        port = int(cfg.get("port", DEFAULT_PORT))
        log.info("MoritzRemote startet auf %s:%d", bind, port)
        async with websockets.serve(handler, bind, port, ping_interval=20):
            # laufen bis Tray-Quit
            while not stop_event.is_set():
                await asyncio.sleep(0.4)
        log.info("Server gestoppt.")

    try:
        asyncio.run(main())
    finally:
        try:
            os.remove(PID_PATH)
        except Exception:
            pass


# ---------------------------------------------------------------------------
# Tray-Icon
# ---------------------------------------------------------------------------
def start_tray(stop_event, cfg):
    try:
        import pystray
        from PIL import Image, ImageDraw
    except Exception:
        log.info("pystray/PIL nicht verfuegbar - laeuft ohne Tray.")
        return

    def make_icon():
        img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
        d = ImageDraw.Draw(img)
        d.rounded_rectangle([6, 6, 58, 58], radius=14, fill=(140, 82, 255, 255))
        d.rectangle([22, 20, 42, 44], outline=(255, 145, 77, 255), width=3)
        return img

    def on_quit(icon, item):
        stop_event.set()
        icon.stop()

    def on_info(icon, item):
        pass

    port = cfg.get("port", DEFAULT_PORT)
    ips = ", ".join(local_ips())
    menu = pystray.Menu(
        pystray.MenuItem("MoritzRemote aktiv  (Port %s)" % port, on_info, enabled=False),
        pystray.MenuItem("IP: %s" % ips, on_info, enabled=False),
        pystray.MenuItem("Beenden", on_quit),
    )
    icon = pystray.Icon(APP_NAME, make_icon(), "MoritzRemote", menu)
    threading.Thread(target=icon.run, daemon=True).start()


# ---------------------------------------------------------------------------
# Installer-GUI (Tkinter, dunkel)
# ---------------------------------------------------------------------------
def run_gui():
    import tkinter as tk
    from tkinter import messagebox

    # Admin sicherstellen (Firewall braucht es)
    if not is_admin():
        if relaunch_as_admin(["--gui"]):
            sys.exit(0)
        else:
            # ohne Admin weiter, Firewall schlaegt evtl fehl
            pass

    setup_logging()
    cfg = load_config()

    BG    = "#15131c"
    CARD  = "#1d1a28"
    PURP  = "#8c52ff"
    ORNG  = "#ff914d"
    TXT   = "#e8e6f0"
    SUB   = "#9a93b3"

    root = tk.Tk()
    root.title("MoritzRemote - Setup")
    root.configure(bg=BG)
    root.geometry("440x460")
    root.resizable(False, False)

    def lbl(parent, text, color=TXT, size=10, bold=False):
        return tk.Label(parent, text=text, bg=parent["bg"], fg=color,
                        font=("Segoe UI", size, "bold" if bold else "normal"))

    lbl(root, "MoritzRemote", PURP, 20, True).pack(pady=(22, 0))
    lbl(root, "Remote Input Backend", SUB, 9).pack(pady=(0, 14))

    card = tk.Frame(root, bg=CARD)
    card.pack(fill="both", expand=True, padx=18, pady=4)

    lbl(card, "API-Key", SUB, 9).pack(anchor="w", padx=18, pady=(16, 2))
    key_var = tk.StringVar(value=cfg.get("api_key", ""))
    key_row = tk.Frame(card, bg=CARD)
    key_row.pack(fill="x", padx=18)
    key_entry = tk.Entry(key_row, textvariable=key_var, bg="#272335", fg=TXT,
                         insertbackground=TXT, relief="flat", font=("Consolas", 10))
    key_entry.pack(side="left", fill="x", expand=True, ipady=6)

    def gen_key():
        key_var.set(secrets.token_urlsafe(24))
    tk.Button(key_row, text="Generieren", command=gen_key, bg=PURP, fg="white",
              relief="flat", font=("Segoe UI", 9, "bold"), cursor="hand2"
              ).pack(side="left", padx=(8, 0), ipady=4, ipadx=6)

    lbl(card, "Port", SUB, 9).pack(anchor="w", padx=18, pady=(14, 2))
    port_var = tk.StringVar(value=str(cfg.get("port", DEFAULT_PORT)))
    tk.Entry(card, textvariable=port_var, bg="#272335", fg=TXT,
             insertbackground=TXT, relief="flat", font=("Consolas", 10)
             ).pack(fill="x", padx=18, ipady=6)

    ip_lbl = lbl(card, "Erreichbar unter: " + ", ".join(
        "%s:%s" % (ip, port_var.get()) for ip in local_ips()), ORNG, 9)
    ip_lbl.pack(anchor="w", padx=18, pady=(14, 0))

    status = lbl(card, "", SUB, 9)
    status.pack(anchor="w", padx=18, pady=(8, 0))

    def refresh_ip(*_):
        ip_lbl.config(text="Erreichbar unter: " + ", ".join(
            "%s:%s" % (ip, port_var.get()) for ip in local_ips()))
    port_var.trace_add("write", refresh_ip)

    def do_install_click():
        key = key_var.get().strip()
        try:
            port = int(port_var.get())
        except ValueError:
            messagebox.showerror("Fehler", "Port muss eine Zahl sein.")
            return
        if len(key) < 8:
            messagebox.showerror("Fehler", "API-Key zu kurz (min. 8 Zeichen).")
            return
        try:
            target = do_install(key, port)
            status.config(text="Installiert + Server laeuft.", fg="#5be584")
            messagebox.showinfo(
                "Fertig",
                "MoritzRemote installiert.\n\nPort: %d\nAutostart: aktiv\n"
                "Exe: %s\n\nServer laeuft bereits." % (port, target))
        except Exception as e:
            log.exception("Install fehlgeschlagen")
            status.config(text="Fehler: %s" % e, fg="#ff6b6b")
            messagebox.showerror("Fehler", str(e))

    def do_uninstall_click():
        if not messagebox.askyesno("Deinstallieren",
                                   "MoritzRemote komplett entfernen?"):
            return
        try:
            do_uninstall()
            status.config(text="Deinstalliert.", fg="#5be584")
            messagebox.showinfo("Fertig", "MoritzRemote wurde entfernt.")
        except Exception as e:
            log.exception("Uninstall fehlgeschlagen")
            messagebox.showerror("Fehler", str(e))

    btn_row = tk.Frame(root, bg=BG)
    btn_row.pack(fill="x", padx=18, pady=14)
    tk.Button(btn_row, text="Installieren", command=do_install_click,
              bg=PURP, fg="white", relief="flat", font=("Segoe UI", 11, "bold"),
              cursor="hand2").pack(side="left", fill="x", expand=True, ipady=8, padx=(0, 6))
    tk.Button(btn_row, text="Deinstallieren", command=do_uninstall_click,
              bg="#2a2638", fg=SUB, relief="flat", font=("Segoe UI", 11),
              cursor="hand2").pack(side="left", fill="x", expand=True, ipady=8, padx=(6, 0))

    if not key_var.get():
        gen_key()

    root.mainloop()


# ---------------------------------------------------------------------------
# Entry
# ---------------------------------------------------------------------------
def main():
    args = sys.argv[1:]
    if "--run" in args:
        run_server()
    elif "--uninstall" in args:
        setup_logging()
        do_uninstall()
    else:  # --gui oder keine args
        run_gui()


if __name__ == "__main__":
    main()
